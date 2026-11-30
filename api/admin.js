// Admin API router for Supabase-authenticated manual activation review.
import {handleActivationAdmin} from '../server/admin/activation-admin.js';
import {parseRoute, publicError} from '../server/shared/http.js';

export default async function handler(req, res) {
  // Same-origin only: no CORS headers are ever sent for the admin API.
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  if (req.method === 'OPTIONS') return res.status(403).json({error: 'Origin is not allowed'});
  const path = parseRoute(req, '/api/admin').replace(/\/+$/, '') || '/';
  try {
    return res.status(200).json(await handleActivationAdmin(req, res, path));
  } catch (error) {
    if (error.retryAfter) res.setHeader('Retry-After', String(error.retryAfter));
    const message = publicError(error, 'Admin request failed');
    return res.status(error.status || 500).json({error: message});
  }
}
