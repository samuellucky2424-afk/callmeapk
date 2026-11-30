import assert from 'node:assert/strict';
import test from 'node:test';
import { handleDeviceActivation } from '../server/shared/device-activation.js';

test('activation requires a matching paid invoice and the key works on one device', async () => {
  const records = new Map();
  const snapshot = id => ({ data: () => records.get(id) });
  const db = {
    collection: () => ({ doc: id => ({ id, get: async () => snapshot(id) }) }),
    runTransaction: task => task({
      get: async ref => snapshot(ref.id),
      set: (ref, data) => records.set(ref.id, data),
      update: (ref, data) => records.set(ref.id, { ...records.get(ref.id), ...data }),
    }),
  };
  let orderId;
  let verifiedOrder;
  let paid = 0;
  const requestPayment = async (path, body) => {
    if (!path) {
      assert.equal(body.price_amount, 30);
      assert.equal(body.price_currency, 'usd');
      orderId = body.order_id;
    } else {
      assert.equal(path, '/123');
    }
    return {
      payment_id: 123, pay_amount: 31, pay_address: 'test-address', pay_currency: 'usdttrc20',
      price_amount: 30, price_currency: 'usd', order_id: verifiedOrder || orderId,
      payment_status: 'finished', actually_paid: paid,
    };
  };
  const device = 'a'.repeat(64);
  const claim = 'b'.repeat(64);
  async function request(action, fields = {}) {
    const response = { code: 200, status(code) { this.code = code; return this; }, json(body) { return body; } };
    const body = await handleDeviceActivation({ body: { action, device, claim, ...fields } }, response, {
      runtime: () => ({ db }), requestPayment,
    });
    return { code: response.code, ...body };
  }
  assert.equal((await request('create')).invoice.amount, '31');
  assert.equal((await request('status', { claim: 'c'.repeat(64) })).status, 'none');
  assert.equal((await request('status')).status, 'partially_paid');
  paid = 31;
  verifiedOrder = 'wrong-order';
  assert.equal((await request('status')).code, 503);
  verifiedOrder = orderId;
  const { key } = await request('status');
  assert.match(key, /^[a-f0-9]{64}$/);
  assert.equal((await request('status')).key, key);
  assert.equal((await request('verify', { key })).active, true);
  assert.equal((await request('verify', { key, device: 'd'.repeat(64) })).active, false);
});
