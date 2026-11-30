const project = 'https://wwehdzkmoxyfkvkrascn.supabase.co';

export function fail(message, status) {
  throw Object.assign(new Error(message), { status });
}

export async function supabase(path, { method = 'GET', token, body, prefer, publicAuth = false } = {}) {
  const secret = process.env.SUPABASE_SERVICE_ROLE_KEY?.trim() || process.env.SUPABASE_SECRET_KEY?.trim();
  if (!secret) fail('Supabase service credentials are missing', 503);
  const key = publicAuth ? process.env.SUPABASE_PUBLISHABLE_KEY?.trim() : secret;
  if (!key) fail('Supabase public credentials are missing', 503);
  const headers = {
    apikey: key,
    'Content-Type': 'application/json',
  };
  if (token || key.startsWith('eyJ')) headers.Authorization = `Bearer ${token || key}`;
  if (prefer) headers.Prefer = prefer;
  const response = await fetch(project + path, {
    method, headers, body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(12000),
  });
  const json = await response.json().catch(() => null);
  if (!response.ok) {
    const error = new Error('Supabase request failed');
    error.code = json?.code || json?.error_code;
    error.upstreamStatus = response.status;
    throw error;
  }
  return json;
}
