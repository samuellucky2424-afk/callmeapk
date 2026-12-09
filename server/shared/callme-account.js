import {fail, supabase} from './callme-supabase.js';

const uuid = /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i;

export async function findCallMeAdmin(user) {
  if (!uuid.test(user?.id || '') || !user.email || !user.email_confirmed_at) return null;
  const records = await supabase('/rest/v1/admin_users?select=user_id,email&user_id=eq.' + user.id + '&limit=1');
  const email = user.email.toLowerCase();
  return records[0]?.email?.toLowerCase() === email ? {uid:user.id, email, mode:'activation'} : null;
}

export async function requireCallMeAccount(req) {
  const token = /^Bearer ([\w.-]+)$/i.exec(req.headers?.authorization || '')?.[1];
  if (!token) fail('Please sign in to CALL ME.', 401);
  try {
    const user = await supabase('/auth/v1/user', {token});
    if (!user?.id || !user.email || !user.email_confirmed_at) fail('Confirm your email before continuing.', 403);
    return user;
  } catch (error) {
    if ([400,401,403].includes(error.upstreamStatus)) fail('Please sign in to CALL ME again.', 401);
    throw error;
  }
}

export async function handleCallMeAccount(req, res) {
  const {action, email, password, refreshToken, includeAdmin} = req.body || {};
  try {
    let response;
    if (action === 'refresh') {
      if (typeof refreshToken !== 'string' || !refreshToken || refreshToken.length > 1024) fail('Session expired.', 401);
      response = await supabase('/auth/v1/token?grant_type=refresh_token', {
        method:'POST', publicAuth:true, body:{refresh_token:refreshToken},
      });
    } else if (['login','signup'].includes(action)) {
      if (typeof email !== 'string' || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email.trim()) || email.length > 254 ||
          typeof password !== 'string' || !password || password.length > 512) fail('Enter a valid email and password.', 400);
      if (action === 'signup' && password.length < 8) fail('Use a password with at least 8 characters.', 400);
      const endpoint = action === 'signup' ? '/auth/v1/signup' : '/auth/v1/token?grant_type=password';
      response = await supabase(endpoint, {method:'POST', publicAuth:true, body:{email:email.trim().toLowerCase(),password}});
    } else fail('Invalid account request.', 400);

    if (action === 'signup' && (!response?.access_token || !response.user?.email_confirmed_at)) {
      return res.json({confirmationRequired:true});
    }
    if (!response?.access_token || !response.refresh_token || !response.user?.email_confirmed_at) fail('Confirm your email before signing in.', 403);
    return res.json({
      accessToken:response.access_token, refreshToken:response.refresh_token,
      expiresIn:response.expires_in, userId:response.user.id, email:response.user.email,
      ...(includeAdmin === true && action !== 'refresh' ? {isAdmin:Boolean(await findCallMeAdmin(response.user))} : {}),
    });
  } catch (error) {
    if (error.status && error.status < 500) return res.status(error.status).json({error:error.message});
    if (error.upstreamStatus === 429) return res.status(429).json({error:'Too many attempts. Try again shortly.'});
    if ([400,401,403,422].includes(error.upstreamStatus)) {
      return res.status(action === 'signup' ? 400 : 401).json({
        error:action === 'signup' ? 'Could not create the account. Check the email and password.' : 'Invalid sign-in details or expired session.',
      });
    }
    return res.status(503).json({error:'Account service unavailable. Try again shortly.'});
  }
}
