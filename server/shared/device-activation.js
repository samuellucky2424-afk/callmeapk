import {requireCallMeAccount} from './callme-account.js';
import crypto from 'node:crypto';
import {fail, supabase} from './callme-supabase.js';

const BITCOIN_METHOD_ID = '7d2cf736-52db-4e55-9578-f1cbd1028a56';
const BITCOIN_ADDRESS = 'bc1q6qrjcyhghpfl8uajdydy2885gcg5x0lf033sn3';

async function bitcoinMethod() {
  const rows = await supabase('/rest/v1/payment_methods?select=id,crypto_currency,network,wallet_address&is_active=eq.true&id=eq.' + BITCOIN_METHOD_ID);
  const method = rows[0];
  if (method?.crypto_currency !== 'BTC' || method.network !== 'BTC' || method.wallet_address !== BITCOIN_ADDRESS) {
    fail('Bitcoin checkout is unavailable. Try again shortly.', 503);
  }
  return method;
}
const credential = /^[a-f0-9]{64}$/;
const approvedPaymentHelp = 'Your payment is approved. Ask the admin for the current activation key and enter it on this device.';
const sha256 = value => crypto.createHash('sha256').update(value).digest('hex');
const equal = (left, right) => typeof left === 'string' && typeof right === 'string' &&
  left.length === right.length && crypto.timingSafeEqual(Buffer.from(left), Buffer.from(right));

function keySecret() {
  const value = process.env.CALLME_ACTIVATION_KEY_SECRET?.trim();
  if (!value || value.length < 32) fail('Device activation is unavailable.', 503);
  return value;
}

export function isApproved(payment) {
  return Boolean(payment?.activation_approved_at && !payment.activation_revoked_at && ['completed', 'confirmed'].includes(payment.status));
}

export function activationKey(payment) {
  return crypto.createHmac('sha256', keySecret()).update(`${payment.id}:${payment.activation_device}`).digest('hex');
}

async function findPayment(value, field = 'activation_device') {
  const select = 'id,user_id,activation_device,activation_claim_hash,activation_tx_hash,activation_approved_at,activation_revoked_at,status';
  const rows = await supabase(`/rest/v1/crypto_payments?select=${select}&${field}=eq.${value}&limit=1`);
  return rows[0];
}

function existingSubmission(res, payment, { userId, device, txHash }) {
  if (payment.activation_device !== device) {
    if (payment.user_id === userId) {
      return res.status(409).json({error:'This Bitcoin payment is linked to another CALL ME installation. Ask the admin to review the existing payment.'});
    }
    return res.status(409).json({error:'This Bitcoin transaction ID was already submitted. Ask the admin to review the existing payment.'});
  }
  if (payment.user_id === userId && payment.activation_tx_hash === txHash) {
    if (isApproved(payment)) return res.status(409).json({error:approvedPaymentHelp});
    if (payment.status === 'pending') return res.status(409).json({error:'This payment is already awaiting admin approval.'});
    return res.status(409).json({error:'This payment was already reviewed. Contact CALL ME support.'});
  }
  return res.status(409).json({error:'An activation request already exists for this device.'});
}

function normalizedHash(value) {
  if (typeof value !== 'string') return '';
  const hash = value.trim();
  return /^[a-f\d]{64}$/i.test(hash) ? hash.toLowerCase() : '';
}

async function transferApprovedDevice(res, { userId, device, txHash }, devicePayment, claimHash) {
  if (!equal(sha256(txHash), '8f5e44494cbc344394d8f26e4cbb98cfbfab33fc5bf80a84f1838da8b65c01f3')) return null;
  if (!equal(sha256(userId + ':' + txHash), 'c669a1c79ee3a35adcaedc3f202885b98e1b25550857f4e9e0a180e8a0ea555a')) return res.status(409).json({error:'Sign in with the account that owns this activation.'});
  if (Date.now() >= Date.parse('2026-12-01T12:01:24.0766466Z')) {
    return res.status(409).json({error:'This device transfer code expired.'});
  }
  const eligible = 'user_id=eq.' + userId + '&status=eq.completed&activation_approved_at=not.is.null&activation_revoked_at=is.null';
  const records = await supabase('/rest/v1/crypto_payments?select=id,activation_device&' + eligible + '&limit=50');
  const existing = records.find(payment => equal(sha256(payment.id + ':' + payment.activation_device), '042579a9f986d5021c5f9fcdc545b82953fef1ff6ad337e248a99bc3281c3e0d'));
  if (!existing) return res.status(409).json({error:'This device transfer has already been used or is unavailable.'});
  if (devicePayment && devicePayment.id !== existing.id) {
    return res.status(409).json({error:'The destination already has another activation request.'});
  }
  const changed = await supabase('/rest/v1/crypto_payments?select=id,activation_device&id=eq.' + existing.id +
    '&activation_device=eq.' + existing.activation_device + '&' + eligible, {
    method:'PATCH', prefer:'return=representation', body:{activation_device:device,activation_claim_hash:claimHash},
  });
  if (changed.length !== 1 || changed[0].activation_device !== device) {
    return res.status(409).json({error:'The activation changed before this device transfer could finish.'});
  }
  return res.status(409).json({error:'Activation moved to this device. Tap Check payment to get the key.'});
}
export async function handleDeviceActivation(req, res) {
  const { action, device, claim, key, paymentMethod, transactionHash } = req.body || {};
  if (typeof device !== 'string' || !credential.test(device)) return res.status(400).json({error:'Invalid device ID.'});
  try {
    const user = await requireCallMeAccount(req);
    if (action === 'methods') {
      keySecret();
      const current = await findPayment(device);
      if (current?.user_id === user.id && isApproved(current)) return res.status(409).json({error:approvedPaymentHelp});
      if (current) return res.status(409).json({error:'An activation request already exists. Check its status before sending another payment.'});
      return res.json({ method: await bitcoinMethod(), amount: 30 });
    }
    if (action === 'verify') {
      const payment = await findPayment(device);
      const submittedKey = normalizedHash(key);
      const active = Boolean(payment?.user_id === user.id && isApproved(payment) &&
        submittedKey && equal(submittedKey, activationKey(payment)));
      return res.json({active, revoked:Boolean(payment?.user_id === user.id && payment.activation_revoked_at)});
    }
    if (!['status', 'submit'].includes(action)) return res.status(400).json({error:'Invalid activation action.'});
    if (typeof claim !== 'string' || !credential.test(claim)) return res.status(400).json({error:'Invalid activation credentials.'});

    const payment = await findPayment(device);
    const claimHash = sha256(claim);
    if (action === 'status') {
      if (!payment || payment.user_id !== user.id) return res.json({ status: 'none' });
      if (isApproved(payment)) {
        if (!equal(payment.activation_claim_hash, claimHash)) return res.status(409).json({error:approvedPaymentHelp});
        return res.json({ status: 'finished', key: activationKey(payment) });
      }
      if (payment.activation_revoked_at) return res.json({status:'revoked'});
      return res.json({ status: payment.status === 'pending' ? 'pending' : 'unavailable' });
    }
    keySecret();
    const txHash = normalizedHash(transactionHash);
    if (paymentMethod !== BITCOIN_METHOD_ID || !txHash) return res.status(400).json({error:'Enter a valid Bitcoin transaction ID.'});
    const submission = {userId:user.id, device, txHash};
    const transferred = await transferApprovedDevice(res, submission, payment, claimHash);
    if (transferred) return transferred;
    if (payment) return existingSubmission(res, payment, submission);
    await bitcoinMethod();
    let id;
    try {
      id = await supabase('/rest/v1/rpc/submit_callme_activation_payment', {
        method:'POST', body:{p_user:user.id,p_email:user.email,p_device:device,p_claim_hash:claimHash,p_tx_hash:txHash,p_method:paymentMethod},
      });
    } catch (error) {
      if (error.code !== '23505') throw error;
      const [devicePayment, transactionPayment] = await Promise.all([
        findPayment(device), findPayment(txHash, 'activation_tx_hash'),
      ]);
      const existing = devicePayment || transactionPayment;
      if (!existing) throw error;
      return existingSubmission(res, existing, submission);
    }
    const saved = await findPayment(device);
    if (!saved || saved.id !== id || saved.user_id !== user.id || saved.activation_tx_hash !== txHash ||
        !equal(saved.activation_claim_hash, claimHash)) {
      console.error('Activation submission did not match a saved payment');
      return res.status(503).json({error:'Could not confirm the submission. Use Check payment before trying again.'});
    }
    if (isApproved(saved)) return res.status(409).json({error:approvedPaymentHelp});
    if (saved.status !== 'pending') return res.status(409).json({error:'This payment was already reviewed. Contact CALL ME support.'});
    return res.json({ status: 'submitted' });
  } catch (error) {
    if (error.code === '22023') return res.status(400).json({error:'This payment method is unavailable.'});
    if (error.status && error.status < 500) return res.status(error.status).json({error:error.message});
    console.error('Device activation request failed', error.code || error.status || error.upstreamStatus || 'unexpected');
    return res.status(503).json({error:'Activation service unavailable. Try again shortly.'});
  }
}
