/**
 * signal-alarm-app — Vercel /api/health, v1.23.47 (full-project audit F-40).
 *
 * The Worker's /api/health (audit C2, v1.22.14), ported. The CI smoke used
 * to stop at GET /api/send -> 405 — that proves ROUTING only: a broken or
 * missing FIREBASE_SERVICE_ACCOUNT still deployed green and the first real
 * push 500'd in production. This probe is side-effect-free and exercises
 * the SERVICE ACCOUNT path for real: it mints the SA access token (the
 * exact credential the send path uses, cached by the SDK so repeated
 * probes are free) and reports ok. It also fails when OWNER_EMAIL is not
 * configured — the send path fails closed without it (v1.19.11), so a
 * deploy that would 500 on every send must not pass the smoke.
 *
 * Rate-limited per warm lambda (the same best-effort guard send.js carries
 * — a serverless function cannot share counters across instances). The
 * response never contains secret material.
 */
const admin = require('firebase-admin');

const rateBuckets = new Map(); // key -> [timestamps]
function allowRequest(key, limit, windowMs) {
  const now = Date.now();
  const arr = rateBuckets.get(key) || [];
  while (arr.length && now - arr[0] > windowMs) arr.shift();
  if (arr.length >= limit) return false;
  arr.push(now);
  rateBuckets.set(key, arr);
  return true;
}
const HEALTH_LIMIT = 10;
const HEALTH_WINDOW_MS = 5 * 60 * 1000;

let initError = null;
let initErrorClass = null; // v1.23.76: the client-visible CLASS of the failure
let projectId = null;
if (!admin.apps.length) {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT;
  if (raw) {
    try {
      const parsed = JSON.parse(raw);
      projectId = parsed.project_id || null;
      admin.initializeApp({ credential: admin.credential.cert(parsed) });
    } catch (e) {
      // v1.23.76 (L-76, the Worker's pair/register doctrine): the honest
      // reason — including any JSON.parse snippet — goes to the LOG; the
      // anonymous prober gets a class, not parse positions or upstream
      // text.
      initError = 'FIREBASE_SERVICE_ACCOUNT is set but could not be parsed: ' + e.message;
      initErrorClass = 'sa_config_unparseable';
      console.error('health:', initError);
    }
  } else {
    initError =
      'FIREBASE_SERVICE_ACCOUNT env var is not set (Vercel dashboard -> Settings -> Environment Variables)';
    initErrorClass = 'sa_config_missing';
  }
}

export default async function handler(req, res) {
  if (req.method !== 'GET') {
    return res.status(405).json({ error: 'Method not allowed' });
  }
  const ip = String((req.headers && req.headers['x-forwarded-for']) || 'unknown').slice(0, 64);
  if (!allowRequest('health/' + ip, HEALTH_LIMIT, HEALTH_WINDOW_MS)) {
    return res.status(429).json({ error: 'rate_limited' });
  }
  if (initError || !admin.apps.length) {
    return res.status(500).json({ ok: false, error: initErrorClass || 'not_initialized' });
  }
  if (!process.env.OWNER_EMAIL) {
    // v1.19.11: the send path fails CLOSED without this — a deploy missing
    // it would 500 every real send while the routing smoke stayed green.
    return res
      .status(500)
      .json({ ok: false, error: 'OWNER_EMAIL env var not set — send() fails closed without it' });
  }
  try {
    const credential = admin.app().options.credential;
    const token = await credential.getAccessToken();
    if (!token || !token.access_token) {
      throw new Error('no access token returned');
    }
    return res.status(200).json({ ok: true, project: projectId });
  } catch (e) {
    // v1.23.76 (L-76, the Worker twin's doctrine): the honest reason goes
    // to the LOG; the anonymous prober gets a CLASS, not google's OAuth
    // error text (grant details, request shapes, sometimes the SA
    // client_email — free recon on an unauthenticated route).
    const reason = String((e && e.message) || 'unknown').slice(0, 300);
    console.error('health: SA token mint failed —', reason);
    return res.status(500).json({ ok: false, error: 'sa_token_mint_failed' });
  }
}
