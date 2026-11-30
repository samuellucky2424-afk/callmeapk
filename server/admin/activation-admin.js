import {checkCsrf} from './firestore-admin.js';
import {fail, supabase} from '../shared/callme-supabase.js';

const COOKIE = '__Host-callme_admin';
const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i;

const cookie = (res, token, age) => res.setHeader('Set-Cookie',
  `${COOKIE}=${token}; Path=/; HttpOnly; Secure; SameSite=Strict; Max-Age=${age}`);

async function adminAccount(user) {
  if (!uuid.test(user?.id || '') || !user.email || !user.email_confirmed_at) fail('Administrator access required', 403);
  const records = await supabase('/rest/v1/admin_users?select=user_id,email&user_id=eq.' + user.id + '&limit=1');
  const email = user.email.toLowerCase();
  if (records[0]?.email?.toLowerCase() !== email) fail('Administrator access required', 403);
  return { uid:user.id, email, mode:'activation' };
}

export async function requireActivationAdmin(req) {
  const session = String(req.headers?.cookie || '').split(';').map(value => value.trim())
    .find(value => value.startsWith(COOKIE + '='))?.slice(COOKIE.length + 1);
  if (!session || !/^[\w.-]{20,3800}$/.test(session)) fail('Authentication required', 401);
  let user;
  try {
    user = await supabase('/auth/v1/user', { token:session });
  } catch (error) {
    if ([401,403].includes(error.upstreamStatus)) fail('Authentication required', 401);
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
    if (!/^[\w.-]{20,3800}$/.test(session.access_token || '')) fail('Unable to start admin session', 503);
    cookie(res, session.access_token, Math.min(3600, Number(session.expires_in) || 3600));
    return admin;
  }

  if (req.method === 'POST' && path === '/logout') {
    cookie(res, '', 0);
    return { ok:true };
  }

  const admin = await requireActivationAdmin(req);
  if (req.method === 'GET' && path === '/me') return admin;
  if (req.method === 'GET' && path === '/activations') {
    const select = 'id,amount,currency,crypto_currency,status,activation_tx_hash,activation_network,activation_destination,created_at,confirmed_at';
    const base = '/rest/v1/crypto_payments?select=' + select + '&activation_device=not.is.null';
    const [pending, approved] = await Promise.all([
      supabase(base + '&activation_approved_at=is.null&status=eq.pending&order=created_at.asc,id.asc&limit=100'),
      supabase(base + '&activation_approved_at=not.is.null&order=confirmed_at.desc,id.desc&limit=50'),
    ]);
    return { pending, approved };
  }
  if (req.method === 'POST' && path === '/activations/approve') {
    const id = req.body?.id;
    if (typeof id !== 'string' || !uuid.test(id)) fail('Invalid activation ID', 400);
    try {
      await supabase('/rest/v1/rpc/approve_callme_activation_payment', {
        method:'POST', body:{p_payment:id,p_admin:admin.uid},
      });
    } catch (error) {
      if (error.code === 'P0002') fail('Activation payment not found', 404);
      if (error.code === '22023') fail('Activation payment is no longer pending', 409);
      if (error.code === '42501') fail('Administrator access required', 403);
      throw error;
    }
    return { ok:true };
  }
  fail('Not found', 404);
}
