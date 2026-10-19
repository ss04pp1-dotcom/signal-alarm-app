/**
 * check_final.mjs — FINAL full-stack verification of both push APIs.
 * ====================================================================
 * Sends real requests to EVERY endpoint of BOTH backends + Firebase and
 * verifies the complete contract, exactly as the app exercises them:
 *
 *   Cloudflare Worker (primary):
 *     - POST /api/send  {}                      -> 400 Missing signalId
 *     - POST /api/send  {signalId: fake}        -> 404 Signal not found
 *     - GET  /api/send                          -> 405 Method not allowed
 *     - GET  /api/turn  (no client header)      -> 403 forbidden
 *     - GET  /api/turn  (X-Turn-Client)         -> 200 + turn.cloudflare.com
 *                                                  relay credentials (REALTIME FIX)
 *     - POST /api/turn  (X-Turn-Client)         -> 200 (method also allowed)
 *     - DELETE /api/turn                        -> 405
 *     - POST /api/send  {real signal}           -> 200 success (real FCM v1 push)
 *
 *   Vercel (backup):
 *     - POST /api/send  {}                      -> 400
 *     - POST /api/send  {signalId: fake}        -> 404 Signal not found
 *     - GET  /api/send                          -> 405
 *     - POST /api/send  {real signal}           -> 200 success
 *
 *   Firebase (the always-on third leg):
 *     - OAuth RS256 JWT -> access token
 *     - device doc readable with live fcmToken
 *     - signal doc created -> both backends mark it "delivered" + deliveredAt
 *     - TURN server reachability: DNS + TCP connect to turn.cloudflare.com
 *       on 3478/443 (relay answers TCP SYN — proves the fleet is reachable)
 *
 * Usage:  node scripts/check_final.mjs [deviceId]
 */
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import net from 'node:net';
import dns from 'node:dns/promises';

const here = dirname(fileURLToPath(import.meta.url));
const ROOT = join(here, '..');

const WORKER_BASE = 'https://signal-alarm-push.salman61902.workers.dev';
const WORKER_SEND = WORKER_BASE + '/api/send';
const WORKER_TURN = WORKER_BASE + '/api/turn';
const VERCEL_SEND = 'https://signal-alarm-app-peach.vercel.app/api/send';
const TARGET_DEVICE = process.argv[2] || 'dev_e7b4fc8c5edef4d6';

let pass = 0, fail = 0;
const fails = [];
function check(name, cond, detail = '') {
  if (cond) { pass++; console.log(`  PASS  ${name}`); }
  else { fail++; fails.push(name); console.log(`  FAIL  ${name}  ${detail}`); }
}
async function probe(method, url, body, headers = {}) {
  const t = Date.now();
  try {
    const res = await fetch(url, {
      method,
      headers: { ...(body ? { 'Content-Type': 'application/json' } : {}), ...headers },
      body: body ? JSON.stringify(body) : undefined,
    });
    const text = await res.text();
    let json = null; try { json = JSON.parse(text); } catch {}
    return { status: res.status, json, text, ms: Date.now() - t };
  } catch (e) {
    return { status: 0, json: null, text: String(e), ms: Date.now() - t };
  }
}

console.log('================================================================');
console.log(' FINAL VERIFICATION — both push APIs + Firebase + TURN relay');
console.log('================================================================');
console.log(`worker : ${WORKER_BASE}`);
console.log(`vercel : ${VERCEL_SEND}`);
console.log(`device : ${TARGET_DEVICE}\n`);

// --- 0. Service account: the SAME SERVICE_ACCOUNT secret the Worker runs
// with (env var / GitHub secret / `wrangler secret`). The old inline copy in
// vercel-backend/api/send.js was removed for security (GitHub secret scanning
// disabled that key on 2026-10-19), so the previous "extract from send.js"
// regex can no longer find anything.
//
//   Run:  SERVICE_ACCOUNT="$(cat service-account.json)" node scripts/check_final.mjs
const saRaw = process.env.SERVICE_ACCOUNT;
if (!saRaw) {
  console.error(
    'FATAL: SERVICE_ACCOUNT env var is not set.\n' +
    'This final verification needs the service-account JSON (repo Settings ' +
    '-> Secrets and variables -> Actions -> SERVICE_ACCOUNT).\n\n' +
    '  SERVICE_ACCOUNT="$(cat service-account.json)" node scripts/check_final.mjs\n'
  );
  process.exit(1);
}
const sa = JSON.parse(saRaw);

// ================= A. Worker — error contract =================
console.log('== A. Cloudflare Worker — /api/send error contract ==');
{
  const r = await probe('POST', WORKER_SEND, {});
  check('A1. POST {} -> 400 "Missing signalId"',
    r.status === 400 && r.json?.error === 'Missing signalId', `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('POST', WORKER_SEND, { signalId: 'ci-final-fake-' + Date.now() });
  check('A2. POST fake signalId -> 404 "Signal not found"',
    r.status === 404 && r.json?.error === 'Signal not found', `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('GET', WORKER_SEND);
  check('A3. GET /api/send -> 405 "Method not allowed"',
    r.status === 405 && r.json?.error === 'Method not allowed', `${r.status} ${r.text.slice(0, 80)}`);
}

// ================= B. Worker — /api/turn (REALTIME FIX) =================
console.log('\n== B. Cloudflare Worker — /api/turn (realtime relay) ==');
let turnServers = null;
{
  const r = await probe('GET', WORKER_TURN, null);
  check('B1. GET /api/turn without client header -> 403 "forbidden"',
    r.status === 403 && r.json?.error === 'forbidden', `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('GET', WORKER_TURN, null, { 'X-Turn-Client': 'signal-alarm' });
  check('B2. GET /api/turn with header -> 200 (TURN configured — the realtime fix)',
    r.status === 200 && Array.isArray(r.json?.iceServers) && r.json.iceServers.length > 0,
    `${r.status} ${r.text.slice(0, 120)}`);
  if (r.status === 200) {
    turnServers = r.json.iceServers;
    const urls = turnServers.flatMap(s => [].concat(s.urls || []));
    const turnUrls = urls.filter(u => u.startsWith('turn:') || u.startsWith('turns:'));
    const hasCreds = turnServers.some(s => s.username && s.credential);
    const hasUdp = turnUrls.some(u => u.includes('transport=udp'));
    const hasTcp = turnUrls.some(u => u.includes('transport=tcp'));
    const hasTls = turnUrls.some(u => u.startsWith('turns:'));
    console.log(`        iceServers: ${turnServers.length} entries, ${urls.length} urls`);
    urls.forEach(u => console.log(`          ${u}`));
    check('B3. TURN relay URLs present (turn.cloudflare.com)',
      turnUrls.length > 0 && urls.some(u => u.includes('turn.cloudflare.com')),
      `urls=${urls.join(',')}`);
    check('B4. username + credential present (short-lived REST auth)',
      hasCreds, JSON.stringify(turnServers).slice(0, 120));
    check('B5. UDP + TCP + TLS(TURNS) transports all offered',
      hasUdp && hasTcp && hasTls, `udp=${hasUdp} tcp=${hasTcp} tls=${hasTls}`);
  }
}
{
  const r = await probe('POST', WORKER_TURN, {}, { 'X-Turn-Client': 'signal-alarm' });
  check('B6. POST /api/turn also accepted -> 200',
    r.status === 200 && Array.isArray(r.json?.iceServers), `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('DELETE', WORKER_TURN, null, { 'X-Turn-Client': 'signal-alarm' });
  check('B7. DELETE /api/turn -> 405 "Method not allowed"',
    r.status === 405, `${r.status} ${r.text.slice(0, 80)}`);
}
// TURN fleet reachability: DNS + TCP connect (relay must answer SYN)
if (turnServers) {
  try {
    const addrs = await dns.resolve4('turn.cloudflare.com');
    check('B8. turn.cloudflare.com resolves (anycast fleet)', addrs.length > 0, String(addrs));
    for (const port of [3478, 443]) {
      const ok = await new Promise((resolve) => {
        const s = net.connect({ host: 'turn.cloudflare.com', port, timeout: 5000 });
        s.on('connect', () => { s.destroy(); resolve(true); });
        s.on('error', () => resolve(false));
        s.on('timeout', () => { s.destroy(); resolve(false); });
      });
      check(`B9. TURN relay TCP ${port} reachable`, ok, 'connection failed');
    }
  } catch (e) {
    check('B8. turn.cloudflare.com resolves', false, String(e).slice(0, 80));
  }
}

// ================= C. Firebase — OAuth + device =================
console.log('\n== C. Firebase — OAuth + Firestore + device ==');
function b64UrlEncode(bytes) {
  let bin = '';
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function pemToBinary(pem) {
  const b64 = String(pem)
    .replace('-----BEGIN PRIVATE KEY-----', '')
    .replace('-----END PRIVATE KEY-----', '')
    .replace(/\s+/g, '');
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}
const nowS = Math.floor(Date.now() / 1000);
const enc = new TextEncoder();
const unsigned =
  b64UrlEncode(enc.encode(JSON.stringify({ alg: 'RS256', typ: 'JWT' }))) + '.' +
  b64UrlEncode(enc.encode(JSON.stringify({
    iss: sa.client_email,
    scope: 'https://www.googleapis.com/auth/datastore',
    aud: 'https://oauth2.googleapis.com/token',
    iat: nowS - 60, exp: nowS + 3600,
  })));
const key = await crypto.subtle.importKey(
  'pkcs8', pemToBinary(sa.private_key),
  { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']
);
const signature = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, enc.encode(unsigned));
const tokRes = await fetch('https://oauth2.googleapis.com/token', {
  method: 'POST',
  headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
  body: new URLSearchParams({
    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
    assertion: unsigned + '.' + b64UrlEncode(signature),
  }),
});
const tok = await tokRes.json();
check('C1. OAuth: service-account JWT accepted by Google',
  tokRes.ok && !!tok.access_token, `status ${tokRes.status}`);
const TOKEN = tok.access_token;
const FS = `https://firestore.googleapis.com/v1/projects/${sa.project_id}/databases/(default)/documents`;

let hasToken = false;
if (TOKEN) {
  const devRes = await fetch(`${FS}/devices/${encodeURIComponent(TARGET_DEVICE)}`, {
    headers: { Authorization: 'Bearer ' + TOKEN },
  });
  const devDoc = devRes.ok ? await devRes.json() : null;
  const f = devDoc?.fields || {};
  const devFields = {};
  for (const [k, v] of Object.entries(f)) {
    devFields[k] = v.stringValue ?? v.integerValue ?? v.doubleValue ?? v.booleanValue ?? v.timestampValue;
  }
  hasToken = !!devFields.fcmToken && devFields.fcmToken.length > 20;
  check('C2. device doc readable + live fcmToken present',
    devRes.ok && hasToken, `status ${devRes.status}`);
  console.log(`        deviceName=${devFields.deviceName || '?'} appType=${devFields.appType || '?'} version=${devFields.appVersion || '?'} battery=${devFields.batt ?? '?'}% lastSeen=${devFields.lastSeen || '?'}`);
}

// ================= D. Real signal — full E2E through BOTH backends =================
console.log('\n== D. Real signal E2E — both backends (real FCM push) ==');
if (TOKEN && hasToken) {
  const createRes = await fetch(`${FS}/signals`, {
    method: 'POST',
    headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' },
    body: JSON.stringify({
      fields: {
        title: { stringValue: 'Final verification' },
        message: { stringValue: 'final pipeline test — you can ignore this message.' },
        type: { stringValue: 'message' },   // silent on the kid phone
        targetDeviceId: { stringValue: TARGET_DEVICE },
        senderUid: { stringValue: 'final-verify-script' },
        senderName: { stringValue: 'verification' },
        createdAt: { timestampValue: new Date().toISOString() },
        status: { stringValue: 'sent' },
        expiresAt: { timestampValue: new Date(Date.now() + 24 * 3600 * 1000).toISOString() },
      },
    }),
  });
  const created = await createRes.json();
  const signalId = (created.name || '').split('/').pop();
  check('D1. signal doc created in Firestore', createRes.ok && !!signalId, `status ${createRes.status}`);
  console.log(`        signalId=${signalId}`);

  if (signalId) {
    for (const [name, url] of [['Cloudflare Worker (primary)', WORKER_SEND], ['Vercel (backup)', VERCEL_SEND]]) {
      const r = await probe('POST', url, { signalId });
      check(`D2. ${name}: 200 success (real FCM v1 push accepted)`,
        r.status === 200 && r.json?.success === true, `${r.status} ${r.text.slice(0, 100)} (${r.ms} ms)`);
      console.log(`        (${r.ms} ms round-trip)`);
    }
    await new Promise((r) => setTimeout(r, 800));
    const sigRes = await fetch(`${FS}/signals/${signalId}`, {
      headers: { Authorization: 'Bearer ' + TOKEN },
    });
    const sigDoc = await sigRes.json();
    const sigStatus = sigDoc.fields?.status?.stringValue;
    const deliveredAt = sigDoc.fields?.deliveredAt?.timestampValue;
    check('D3. signal status flipped to "delivered" + deliveredAt set',
      sigStatus === 'delivered' && !!deliveredAt, `status=${sigStatus}`);
    console.log(`        deliveredAt=${deliveredAt || '-'}`);
  }
} else {
  console.log('  SKIP (no token / device offline) — open the app once on the phone and re-run.');
}

// ================= E. Vercel — error contract =================
console.log('\n== E. Vercel backup — /api/send error contract ==');
{
  const r = await probe('POST', VERCEL_SEND, {});
  check('E1. POST {} -> 400 "Missing signalId"',
    r.status === 400 && r.json?.error === 'Missing signalId', `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('POST', VERCEL_SEND, { signalId: 'ci-final-fake-' + Date.now() });
  check('E2. POST fake signalId -> 404 "Signal not found"',
    r.status === 404 && r.json?.error === 'Signal not found', `${r.status} ${r.text.slice(0, 80)}`);
}
{
  const r = await probe('GET', VERCEL_SEND);
  check('E3. GET /api/send -> 405 "Method not allowed"',
    r.status === 405 && r.json?.error === 'Method not allowed', `${r.status} ${r.text.slice(0, 80)}`);
}

console.log('\n' + '='.repeat(64));
console.log(`${pass} passed, ${fail} failed`);
if (fails.length) {
  console.log('FAILED:');
  fails.forEach((f) => console.log('  - ' + f));
}
process.exit(fail === 0 ? 0 : 1);
