import assert from 'node:assert/strict';
import test from 'node:test';
import { handleCallMeAccount } from '../server/shared/callme-account.js';
import { handleDeviceActivation } from '../server/shared/device-activation.js';
import { handleActivationAdmin } from '../server/admin/activation-admin.js';

const device = 'a'.repeat(64);
const claim = 'b'.repeat(64);
const method = '7d2cf736-52db-4e55-9578-f1cbd1028a56';
const user = '40000000-0000-4000-8000-000000000002';
const admin = '40000000-0000-4000-8000-000000000003';
const payment = '40000000-0000-4000-8000-000000000004';
const token = 'mock-admin-token.with-three-parts.signature';
const buyerToken = 'mock-buyer-token.with-three-parts.signature';
const otherBuyerToken = 'mock-other-buyer-token.with-three-parts.signature';
const response = () => ({ code:200, status(code) { this.code = code; return this; }, json(body) { return body; } });

async function testActivation(t, buyerIncludesHash) {
  const previous = {service:process.env.SUPABASE_SERVICE_ROLE_KEY, hmac:process.env.CALLME_ACTIVATION_KEY_SECRET};
  process.env.SUPABASE_SERVICE_ROLE_KEY = 'mock-service-key';
  process.env.CALLME_ACTIVATION_KEY_SECRET = 'a'.repeat(48);
  t.after(() => {
    for (const [name, value] of [['SUPABASE_SERVICE_ROLE_KEY', previous.service], ['CALLME_ACTIVATION_KEY_SECRET', previous.hmac]]) {
      if (value === undefined) delete process.env[name]; else process.env[name] = value;
    }
  });
  let record;
  const transactionHash = 'c'.repeat(64);
  const checkoutDetails = {paymentMethod:method, ...(buyerIncludesHash ? {transactionHash} : {})};
  let savePayment = true;
  let authorized = false;
  t.mock.method(globalThis, 'fetch', async (url, {method, headers, body}) => {
    const path = new URL(url);
    let value;
    if (path.pathname === '/rest/v1/payment_methods') value = [{id:method,crypto_currency:'BTC',network:'BTC',wallet_address:'bc1q6qrjcyhghpfl8uajdydy2885gcg5x0lf033sn3'}];
    else if (path.pathname === '/rest/v1/users' && method === 'GET') value = [{id:user}];
    else if (path.pathname === '/rest/v1/crypto_payments') {
      if (method === 'PATCH') {
        assert.equal(path.searchParams.get('activation_revoked_at'),'is.null');
        record = {...record,...JSON.parse(body)};
        return new Response(null,{status:204});
      }
      const matches = path.searchParams.get('activation_device') === 'eq.' + record?.activation_device ||
        path.searchParams.get('activation_tx_hash') === 'eq.' + record?.activation_tx_hash || path.searchParams.get('id') === 'eq.' + payment;
      value = record && matches ? [record] : [];
    }
    else if (path.pathname === '/rest/v1/rpc/submit_callme_activation_payment') {
      const fields = JSON.parse(body);
      if (record && (record.activation_device === fields.p_device || (fields.p_tx_hash && record.activation_tx_hash === fields.p_tx_hash))) {
        return Response.json({code:'23505'}, {status:409});
      }
      assert.equal(fields.p_user, user);
      if (savePayment) record = {id:payment, user_id:fields.p_user, status:'pending', activation_device:fields.p_device, activation_claim_hash:fields.p_claim_hash, activation_tx_hash:fields.p_tx_hash};
      value = payment;
    } else if (path.pathname === '/auth/v1/user') {
      if (headers.Authorization === 'Bearer ' + token) {
        value = {id:admin, email:'admin@example.test', email_confirmed_at:'2026-11-30'};
      } else if (headers.Authorization === 'Bearer ' + otherBuyerToken) {
        value = {id:'40000000-0000-4000-8000-000000000005',email:'other-buyer@example.test',email_confirmed_at:'2026-11-30'};
      } else {
        assert.equal(headers.Authorization, 'Bearer ' + buyerToken);
        value = {id:user,email:'buyer@example.test',email_confirmed_at:'2026-11-30'};
      }
    } else if (path.pathname === '/rest/v1/admin_users') value = authorized ? [{user_id:admin,email:'admin@example.test'}] : [];
    else if (path.pathname === '/rest/v1/rpc/approve_callme_bitcoin_receipt') {
      const params = JSON.parse(body);
      assert.equal(params.p_payment, payment);
      assert.equal(params.p_admin, admin);
      const hash = record.activation_tx_hash || params.p_tx_hash;
      if (!hash) return Response.json({code:'22004'}, {status:400});
      if (hash === 'e'.repeat(64)) return Response.json({code:'23505'}, {status:409});
      assert.equal(hash, transactionHash);
      record = {...record, status:'completed', activation_tx_hash:hash, activation_approved_at:'2026-11-30'};
      value = payment;
    } else assert.fail('Unexpected Supabase request: ' + path.pathname);
    return Response.json(value);
  });
  const activate = async (action, fields = {}, authToken = buyerToken) => {
    const res = response();
    const body = await handleDeviceActivation({headers:{authorization:'Bearer ' + authToken},body:{action,device,claim,...fields}},res);
    return {code:res.code,...body};
  };
  const adminAction = (path, fields = {}) => handleActivationAdmin({
    method:'POST', headers:{'x-morphly-admin':'1',cookie:'__Host-callme_admin=' + token}, body:{id:payment,...fields},
  }, response(), '/activations/' + path);
  const approve = () => adminAction('approve', buyerIncludesHash ? {} : {transactionHash:transactionHash.toUpperCase()});

  const anonymous = response();
  await handleDeviceActivation({body:{action:'status',device,claim}},anonymous);
  assert.equal(anonymous.code,401);
  const checkout = await activate('methods');
  assert.equal(checkout.method.crypto_currency,'BTC');
  assert.equal(checkout.amount,30);
  assert.equal((await activate('submit', {paymentMethod:admin,transactionHash:'c'.repeat(64)})).code,400);
  assert.equal((await activate('submit', {paymentMethod:method,transactionHash:'bad'})).code,400);
  savePayment = false;
  assert.equal((await activate('submit', checkoutDetails)).code,503);
  savePayment = true;
  assert.equal((await activate('submit', checkoutDetails)).status,'submitted');
  assert.equal(record.activation_tx_hash, buyerIncludesHash ? transactionHash : null);
  assert.match((await activate('submit', checkoutDetails)).error,/already awaiting admin approval/i);
  assert.equal((await activate('status')).status,'pending');
  assert.equal((await activate('status', {claim:'1'.repeat(64)})).status,'pending');
  await assert.rejects(approve(), {status:403});
  await assert.rejects(adminAction('key'), {status:403});
  await assert.rejects(adminAction('deactivate'), {status:403});
  assert.equal((await activate('status')).key,undefined);
  authorized = true;
  if (!buyerIncludesHash) {
    await assert.rejects(adminAction('approve'), {status:400});
    await assert.rejects(adminAction('approve', {transactionHash:'e'.repeat(64)}), {status:409});
  }
  assert.deepEqual(await approve(), {ok:true});
  assert.match((await activate('submit', checkoutDetails)).error,/payment is approved/i);
  const retryFromDifferentBuild = {device:'d'.repeat(64),paymentMethod:method,transactionHash};
  assert.deepEqual(await activate('submit', retryFromDifferentBuild), {
    code:409,error:'This Bitcoin payment is linked to another CALL ME installation. Ask the admin to review the existing payment.',
  });
  assert.deepEqual(await activate('submit', retryFromDifferentBuild, otherBuyerToken), {
    code:409,error:'This Bitcoin transaction ID was already submitted. Ask the admin to review the existing payment.',
  });
  const missingClaim = await activate('status', {claim:'1'.repeat(64)});
  assert.equal(missingClaim.code,409);
  assert.match(missingClaim.error,/payment is approved/i);
  assert.equal(missingClaim.key,undefined);
  assert.match((await activate('methods')).error,/payment is approved/i);
  const {key} = await activate('status');
  assert.match(key,/^[a-f0-9]{64}$/);
  assert.equal((await activate('verify', {key})).active,true);
  assert.equal((await activate('verify', {key:'  ' + key.toUpperCase() + '\n'})).active,true);
  assert.equal((await activate('verify', {key,device:'d'.repeat(64)})).active,false);
  assert.deepEqual(await adminAction('key'), {key});
  assert.deepEqual(await adminAction('deactivate'), {ok:true});
  assert.deepEqual(await adminAction('deactivate'), {ok:true});
  assert.equal(record.status,'completed');
  assert.equal(record.activation_revoked_by,admin);
  await assert.rejects(adminAction('key'), {status:409});
  assert.equal((await activate('status')).status,'revoked');
  assert.deepEqual(await activate('verify', {key}), {code:200,active:false,revoked:true});
}

test('activation requires admin approval when the buyer submits a transaction ID', t => testActivation(t, true));
test('the admin records the transaction ID when the buyer submits without one', t => testActivation(t, false));

test('sign-up waits for email confirmation and refresh keeps the same Supabase account', async t => {
  const names = ['SUPABASE_SERVICE_ROLE_KEY', 'SUPABASE_SECRET_KEY', 'SUPABASE_PUBLISHABLE_KEY'];
  const previous = names.map(name => process.env[name]);
  delete process.env.SUPABASE_SERVICE_ROLE_KEY;
  delete process.env.SUPABASE_SECRET_KEY;
  process.env.SUPABASE_PUBLISHABLE_KEY = 'mock-public-key';
  t.after(() => names.forEach((name, i) => {
    if (previous[i] === undefined) delete process.env[name]; else process.env[name] = previous[i];
  }));
  t.mock.method(globalThis, 'fetch', async (url, {headers, body}) => {
    assert.equal(headers.apikey,'mock-public-key');
    if (url.endsWith('/signup')) return Response.json({user:{id:user}});
    const fields = JSON.parse(body);
    assert.ok(fields.email === 'buyer@example.test' || fields.refresh_token === 'refresh');
    return Response.json({
      access_token:buyerToken, refresh_token:'refresh', expires_in:3600,
      user:{id:user,email:'buyer@example.test',email_confirmed_at:'2026-11-30'},
    });
  });
  const credentials = {email:'buyer@example.test',password:'test-password'};
  assert.deepEqual(await handleCallMeAccount({body:{action:'signup',...credentials}},response()),{confirmationRequired:true});
  const login = await handleCallMeAccount({body:{action:'login',...credentials}},response());
  const refresh = await handleCallMeAccount({body:{action:'refresh',refreshToken:'refresh'}},response());
  assert.equal(login.userId,user);
  assert.deepEqual(refresh,login);
});
