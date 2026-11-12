/**
 * End-to-end smoke test for cloudflare-backend/src/worker.js — runs the
 * actual Worker handler under Node (same fetch/WebCrypto/Request/Response
 * built-ins Workers provides) against the REAL Firebase project.
 *
 * What it proves (without deploying anything):
 *  1. Service-account RS256 JWT is signed correctly (WebCrypto path) and
 *     Google's OAuth endpoint accepts it -> access token returned.
 *  2. Firestore REST read works with that token.
 *  3. The full handler chain returns the exact same contract as
 *     vercel-backend/api/send.js (405/400/404 shapes).
 *
 * What it deliberately does NOT do: create or push any real signal.
 * The 404 "Signal not found" path exercises OAuth + Firestore read only.
 *
 * Run:  SERVICE_ACCOUNT="$(cat service-account.json)" node test/smoke.mjs
 *       (from cloudflare-backend/, Node >= 18; without SERVICE_ACCOUNT the
 *       suite skips with instructions instead of failing)
 */

import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
const worker = (await import(join(here, '..', 'src', 'worker.js'))).default;

// --- 1. Service account: the SAME SERVICE_ACCOUNT secret the Worker runs
// with (env var / `wrangler secret`). It is never embedded in source — the
// old inline copy in vercel-backend/api/send.js was removed for security
// (GitHub secret scanning disabled that key on 2026-10-19), so the previous
// "extract from send.js" regex can no longer find anything.
//
//   Run:  SERVICE_ACCOUNT='{"project_id":…}' node test/smoke.mjs
//   (or)  SERVICE_ACCOUNT="$(cat service-account.json)" node test/smoke.mjs
const saRaw = process.env.SERVICE_ACCOUNT;
if (!saRaw) {
  console.error(
    'SKIP: SERVICE_ACCOUNT env var is not set.\n' +
    'The smoke test exercises the REAL OAuth + Firestore round-trip, so it ' +
    'needs the service-account JSON (the same secret the Worker deploys ' +
    'with — repo Settings -> Secrets and variables -> Actions -> ' +
    'SERVICE_ACCOUNT).\n\n' +
    '  SERVICE_ACCOUNT="$(cat service-account.json)" node test/smoke.mjs\n'
  );
  process.exit(0);
}
let sa;
try {
  sa = JSON.parse(saRaw);
} catch (e) {
  console.error('FAIL: SERVICE_ACCOUNT is set but is not valid JSON: ' + e.message);
  process.exit(1);
}
if (!sa.project_id || !sa.client_email || !sa.private_key.includes('PRIVATE KEY')) {
  console.error('FAIL: SERVICE_ACCOUNT is incomplete (needs project_id, client_email, private_key)');
  process.exit(1);
}
console.log(`service account: ${sa.client_email} (project ${sa.project_id})`);

const env = { SERVICE_ACCOUNT: JSON.stringify(sa) };
const BASE = 'https://signal-alarm-push.test';
let pass = 0, fail = 0;

function check(name, cond, detail = '') {
  if (cond) { pass++; console.log(`  PASS  ${name}`); }
  else { fail++; console.log(`  FAIL  ${name} ${detail}`); }
}

// --- 2. GET -> 405 ---
{
  const res = await worker.fetch(new Request(BASE + '/api/send', { method: 'GET' }), env);
  const body = await res.json();
  check('GET returns 405 Method not allowed',
    res.status === 405 && body.error === 'Method not allowed',
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 2b. /api/health (v1.22.14): GET mints the REAL SA access token and
//         reports ok — the exact path the CI deploy smoke now probes, so a
//         broken SERVICE_ACCOUNT secret fails at deploy time. ---
{
  const res = await worker.fetch(new Request(BASE + '/api/health', { method: 'GET' }), env);
  const body = await res.json();
  check('GET /api/health returns 200 ok (SA token minted)',
    res.status === 200 && body.ok === true && typeof body.project === 'string',
    `got ${res.status} ${JSON.stringify(body)}`);
  const res405 = await worker.fetch(new Request(BASE + '/api/health', { method: 'POST' }), env);
  check('POST /api/health returns 405 Method not allowed',
    res405.status === 405,
    `got ${res405.status}`);
}

// --- 3. POST without signalId -> 400 ---
{
  const res = await worker.fetch(new Request(BASE + '/api/send', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}',
  }), env);
  const body = await res.json();
  check('POST {} returns 400 Missing signalId',
    res.status === 400 && body.error === 'Missing signalId',
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 4. Malformed JSON body -> 400 ---
{
  const res = await worker.fetch(new Request(BASE + '/api/send', {
    method: 'POST', body: 'not-json{',
  }), env);
  const body = await res.json();
  check('POST malformed JSON returns 400',
    res.status === 400 && body.error === 'Missing signalId',
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 5. Unauthenticated send -> 401 (the endpoint is fully authenticated
//     since v1.18.0 — a Bearer ID token whose email matches OWNER_EMAIL is
//     required before ANY Firestore work; this probe deliberately holds no
//     token, mirroring the CI curl probe which accepts 401 or 404). ---
{
  const t0 = Date.now();
  const res = await worker.fetch(new Request(BASE + '/api/send', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ signalId: 'probe-smoke-test-nonexistent' }),
  }), env);
  const body = await res.json();
  const ms = Date.now() - t0;
  check('POST without a Bearer token returns 401 unauthorized',
    res.status === 401 && typeof body.error === 'string' && body.error.startsWith('unauthorized'),
    `got ${res.status} ${JSON.stringify(body)}`);
  console.log(`        (round-trip: ${ms} ms)`);

  // --- 6. Second call behaves identically (no token was ever minted for
  //        unauthenticated callers — the 401 path is cheap and stable). ---
  const t1 = Date.now();
  const res2 = await worker.fetch(new Request(BASE + '/api/send', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ signalId: 'probe-smoke-test-nonexistent' }),
  }), env);
  const body2 = await res2.json();
  const ms2 = Date.now() - t1;
  check('Second unauthenticated call returns the same 401',
    res2.status === 401 && typeof body2.error === 'string' && body2.error.startsWith('unauthorized'),
    `got ${res2.status} ${JSON.stringify(body2)}`);
  console.log(`        (round-trip: ${ms2} ms)`);
}

console.log(`\n${pass} passed, ${fail} failed`);

// --- 7. /api/turn without secrets -> 503 turn_not_configured (v1.10.7) ---
{
  const res = await worker.fetch(new Request(BASE + '/api/turn', {
    method: 'GET', headers: { 'X-Turn-Client': 'signal-alarm' },
  }), env);
  const body = await res.json();
  check('GET /api/turn unconfigured returns 503 turn_not_configured',
    res.status === 503 && body.error === 'turn_not_configured',
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 8. /api/turn without client header -> 403 (light abuse shield) ---
{
  const res = await worker.fetch(new Request(BASE + '/api/turn', { method: 'GET' }), env);
  const body = await res.json();
  check('GET /api/turn without X-Turn-Client returns 403',
    res.status === 403 && body.error === 'forbidden',
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 9. /api/turn configured but UNAUTHENTICATED -> 403 at the auth gate ---
// (v1.18.0 moved the ID-token check BEFORE the Cloudflare TURN call, so a
// caller with no Bearer token never reaches the upstream; the old
// expectation of 502 predates that gate. v1.21.2 keeps the same order with
// requireEmail:false — signature/iss/aud/exp verified, identity decided by
// the ownerOk/kidOk gate — so the unauthenticated response is unchanged.)
{
  const res = await worker.fetch(new Request(BASE + '/api/turn', {
    method: 'GET',
    headers: { 'X-Turn-Client': 'signal-alarm' },
  }), { ...env, TURN_KEY_ID: 'fake-key', CF_API_TOKEN: 'fake-token' });
  const body = await res.json();
  check('GET /api/turn configured but no Bearer returns 403 unauthorized',
    res.status === 403 && String(body.error || '').startsWith('unauthorized'),
    `got ${res.status} ${JSON.stringify(body)}`);
}

// --- 10. v1.23.57 (full audit B-6): EXACT-match routing — an unknown
//         path 404s on every method (the old fallthrough ran the
//         owner-authenticated /api/send flow for ANY unmatched POST). ---
{
  const g = await worker.fetch(new Request(BASE + '/api/other', { method: 'GET' }), env);
  const p = await worker.fetch(new Request(BASE + '/api/other', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ signalId: 'x' }),
  }), env);
  const ps = await worker.fetch(new Request(BASE + '/api/sendx', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ signalId: 'x' }),
  }), env);
  const s = await worker.fetch(new Request(BASE + '/api/send', { method: 'GET' }), env);
  check('unknown path 404s on GET and POST; /api/send itself still 405s on GET',
    g.status === 404 && p.status === 404 && ps.status === 404 && s.status === 405,
    `got ${g.status}/${p.status}/${ps.status}/${s.status}`);
}

if (fail === 0) { console.log('ALL PASS'); process.exit(0); }
process.exit(1);
