import {activationKey, isApproved, normalizedHash} from '../shared/device-activation.js';
import {checkCsrf} from './firestore-admin.js';
import {findCallMeAdmin} from '../shared/callme-account.js';
import {fail, supabase} from '../shared/callme-supabase.js';

const COOKIE = '__Host-callme_admin';
const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i;
const sessionToken = /^[\w.-]{20,3800}$/;

const cookie = (res, token, age) => res.setHeader('Set-Cookie',
  `${COOKIE}=${token}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=${age}`);

async function adminAccount(user) {
  const admin = await findCallMeAdmin(user);
  if (!admin) fail('Administrator access required', 403);
  return admin;
}

export async function requireActivationAdmin(req) {
  const session = String(req.headers?.cookie || '').split(';').map(value => value.trim())
    .find(value => value.startsWith(COOKIE + '='))?.slice(COOKIE.length + 1);
  return verifyAdminSession(session);
}

async function verifyAdminSession(session) {
  if (!session || !sessionToken.test(session)) fail('Authentication required', 401);
  let user;
  try {
    user = await supabase('/auth/v1/user', { token:session });
  } catch (error) {
    if ([400,401,403].includes(error.upstreamStatus)) fail('Authentication required', 401);
    throw error;
  }
  return adminAccount(user);
}

export async function handleActivationAdmin(req, res, path) {
  checkCsrf(req);
  if (req.method === 'POST' && path === '/login') {
    const email = typeof req.body?.email === 'string' ? req.body.email.trim().toLowerCase() : '';
    const password = req.body?.password;
    if (!email || typeof password !== 'string' || !password || password.length > 1024) fail('Invalid email or password', 401);
    let session;
    try {
      session = await supabase('/auth/v1/token?grant_type=password', {method:'POST',body:{email,password}});
    } catch (error) {
      if ([400,401,403].includes(error.upstreamStatus)) fail('Invalid email or password', 401);
      if (error.upstreamStatus === 429) fail('Too many sign-in attempts', 429);
      throw error;
    }
    const admin = await adminAccount(session.user);
    if (!sessionToken.test(session.access_token || '')) fail('Unable to start admin session', 503);
    cookie(res, session.access_token, Math.min(3600, Number(session.expires_in) || 3600));
    return admin;
  }

  if (req.method === 'POST' && path === '/app-session') {
    const token = /^Bearer ([\w.-]+)$/i.exec(req.headers?.authorization || '')?.[1];
    const admin = await verifyAdminSession(token);
    cookie(res, token, 3600);
    return admin;
  }

  if (req.method === 'POST' && path === '/logout') {
    cookie(res, '', 0);
    return { ok:true };
  }

  const admin = await requireActivationAdmin(req);
  if (req.method === 'GET' && path === '/me') return admin;
  if (req.method === 'GET' && path === '/activations') {
    const select = 'id,user_id,users!user_id(email),amount,currency,crypto_currency,status,activation_tx_hash,activation_network,activation_destination,activation_revoked_at,created_at,confirmed_at';
    const page = Number(req.query?.page || 1);
    if (!Number.isSafeInteger(page) || page < 1 || page > 10000) fail('Invalid activation page', 400);
    const base = '/rest/v1/crypto_payments?select=' + select + '&activation_device=not.is.null';
    const [pending, approved] = await Promise.all([
      supabase(base + '&activation_approved_at=is.null&status=eq.pending&order=created_at.asc,id.asc&limit=100'),
      supabase(base + '&activation_approved_at=not.is.null&order=confirmed_at.desc,id.desc&limit=51&offset=' + (page - 1) * 50),
    ]);
    return {pending, approved:approved.slice(0,50), hasMore:approved.length > 50};
  }
  if (req.method === 'POST' && ['/activations/key','/activations/deactivate'].includes(path)) {
    const id = req.body?.id;
    if (typeof id !== 'string' || !uuid.test(id)) fail('Invalid activation ID', 400);
    const recordUrl = '/rest/v1/crypto_payments?id=eq.' + id + '&activation_device=not.is.null';
    const [payment] = await supabase(recordUrl + '&select=id,status,activation_device,activation_approved_at,activation_revoked_at&limit=1');
    if (!payment) fail('Activation payment not found', 404);
    if (path === '/activations/deactivate' && payment.activation_revoked_at) return {ok:true};
    if (!isApproved(payment)) fail('This device activation is inactive', 409);
    if (path === '/activations/key') return {key:activationKey(payment)};
    await supabase(recordUrl + '&activation_approved_at=not.is.null&activation_revoked_at=is.null&status=in.(completed,confirmed)', {
      method:'PATCH', prefer:'return=minimal',
      body:{activation_revoked_at:new Date().toISOString(), activation_revoked_by:admin.uid},
    });
    return {ok:true};
  }
  if (req.method === 'POST' && path === '/activations/approve') {
    const id = req.body?.id;
    if (typeof id !== 'string' || !uuid.test(id)) fail('Invalid activation ID', 400);
    const transactionHash = req.body?.transactionHash;
    const txHash = transactionHash == null ? null : normalizedHash(transactionHash);
    if (txHash === '') fail('Enter the 64-character Bitcoin transaction ID', 400);
    try {
      await supabase('/rest/v1/rpc/approve_callme_bitcoin_receipt', {
        method:'POST', body:{p_payment:id,p_admin:admin.uid,p_tx_hash:txHash},
      });
    } catch (error) {
      if (error.code === 'P0002') fail('Activation payment not found', 404);
      if (error.code === '22004') fail('Enter the verified Bitcoin transaction ID', 400);
      if (error.code === '22023') fail('Activation payment is no longer pending', 409);
      if (error.code === 'P0001') fail('This request already has a different transaction ID', 409);
      if (error.code === '23505') fail('This Bitcoin transaction ID is already assigned to another request', 409);
      if (error.code === '42501') fail('Administrator access required', 403);
      throw error;
    }
    return { ok:true };
  }
  fail('Not found', 404);
}
