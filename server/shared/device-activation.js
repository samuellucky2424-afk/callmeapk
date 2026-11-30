import crypto from 'node:crypto';
import { firebaseRuntime } from './firebase-runtime.js';

const PRICE = 30;
const TERMINAL = new Set(['expired', 'failed', 'refunded']);
const digest = value => crypto.createHash('sha256').update(value).digest('hex');

async function provider(path, body) {
  const apiKey = process.env.NOWPAYMENTS_API_KEY?.trim();
  if (!apiKey) throw new Error('Crypto activation is unavailable.');
  const response = await fetch(`https://api.nowpayments.io/v1/payment${path}`, {
    method: body ? 'POST' : 'GET',
    headers: { 'x-api-key': apiKey, 'Content-Type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
    signal: AbortSignal.timeout(15000),
  });
  if (!response.ok) throw new Error('Crypto provider is unavailable. Try again shortly.');
  return response.json();
}

export async function handleDeviceActivation(req, res, { runtime = firebaseRuntime, requestPayment = provider } = {}) {
  const { action, device, claim, key } = req.body || {};
  if (typeof device !== 'string' || !/^[a-f0-9]{64}$/.test(device)) {
    return res.status(400).json({ error: 'Invalid device ID.' });
  }
  if (action !== 'verify' && (typeof claim !== 'string' || !/^[a-f0-9]{64}$/.test(claim))) {
    return res.status(400).json({ error: 'Invalid checkout credentials.' });
  }

  try {
    const { db } = runtime();
    const license = db.collection('device_activation_sm').doc(device);
    if (action === 'verify') {
      const current = (await license.get()).data();
      const valid = typeof key === 'string' && /^[a-f0-9]{64}$/.test(key) &&
        current?.status === 'finished' && current.keyHash === digest(key);
      return res.json({ active: valid });
    }

    const claimHash = digest(claim);
    if (action === 'create') {
      const order = await db.runTransaction(async tx => {
        const current = (await tx.get(license)).data();
        if (current?.status === 'finished') return { blocked: true };
        if (current && !TERMINAL.has(current.status)) {
          if (current.claimHash !== claimHash && current.paymentId) return { blocked: true };
          if (current.paymentId) return { invoice: current.invoice };
          if (Date.now() - current.createdAt < 30_000) return { busy: true };
        }
        const orderId = `callme_activation_${crypto.randomUUID()}`;
        tx.set(license, { orderId, claimHash, status: 'creating', createdAt: Date.now() });
        return { orderId };
      });
      if (order.blocked) return res.status(409).json({ error: 'A purchase already exists for this device. Use its activation key or original checkout.' });
      if (order.busy) return res.status(409).json({ error: 'Checkout is being prepared. Try again shortly.' });
      if (order.invoice) return res.json({ invoice: order.invoice });
      const payment = await requestPayment('', {
        price_amount: PRICE, price_currency: 'usd', is_fixed_rate: true,
        pay_currency: process.env.NOWPAYMENTS_PAY_CURRENCY?.trim().toLowerCase() || 'usdttrc20',
        order_id: order.orderId, order_description: 'CALL ME device activation',
      });
      const invoice = {
        address: payment.pay_address, amount: String(payment.pay_amount || ''),
        currency: payment.pay_currency, expiresAt: payment.expiration_estimate_date || null,
      };
      const paymentId = String(payment.payment_id || '');
      if (!/^\d+$/.test(paymentId) || !invoice.address || !(Number(invoice.amount) > 0) || !invoice.currency) {
        throw new Error('Crypto provider returned an incomplete checkout.');
      }
      await db.runTransaction(async tx => {
        const current = (await tx.get(license)).data();
        if (current?.orderId !== order.orderId) throw new Error('Checkout changed. Please retry.');
        tx.update(license, { paymentId, invoice, status: 'waiting' });
      });
      return res.json({ invoice });
    }

    if (action !== 'status') return res.status(400).json({ error: 'Invalid activation action.' });
    const order = (await license.get()).data();
    if (!order || order.claimHash !== claimHash) return res.json({ status: 'none' });
    if (order.status === 'finished') return res.json({ status: order.status, key: order.key });
    if (!order.paymentId || TERMINAL.has(order.status)) return res.json({ status: order.status });

    const payment = await requestPayment(`/${order.paymentId}`);
    if (String(payment.payment_id) !== order.paymentId || payment.order_id !== order.orderId ||
        Number(payment.price_amount) !== PRICE || String(payment.price_currency).toLowerCase() !== 'usd' ||
        String(payment.pay_currency).toLowerCase() !== order.invoice.currency.toLowerCase() ||
        payment.pay_address !== order.invoice.address) {
      throw new Error('Crypto payment details did not match this activation.');
    }
    const status = String(payment.payment_status || '');
    if (status === 'finished' && !(Number(payment.actually_paid) >= Number(order.invoice.amount))) {
      return res.json({ status: 'partially_paid', invoice: order.invoice });
    }
    if (status !== 'finished' && !TERMINAL.has(status)) return res.json({ status, invoice: order.invoice });
    const result = await db.runTransaction(async tx => {
      const current = (await tx.get(license)).data();
      if (current?.orderId !== order.orderId) return { status: 'none' };
      if (current.status === 'finished') return { status: 'finished', key: current.key };
      if (status !== 'finished') {
        tx.update(license, { status });
        return { status };
      }
      const activationKey = crypto.randomBytes(32).toString('hex');
      tx.update(license, { status, key: activationKey, keyHash: digest(activationKey), activatedAt: Date.now() });
      return { status, key: activationKey };
    });
    return res.json(result);
  } catch (error) {
    console.error('Device activation failed:', error.message);
    return res.status(503).json({ error: 'Activation service unavailable. Try again shortly.' });
  }
}
