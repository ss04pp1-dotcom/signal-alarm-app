/**
 * e2e_verify.mjs — full end-to-end verification of the push pipeline.
 * ====================================================================
 * Proves the WHOLE chain works against the REAL Firebase project:
 *
 *   1. OAuth: service-account RS256 JWT -> Google access token
 *   2. Firestore REST: read the target device doc (fcmToken, lastSeen)
 *   3. Firestore REST: CREATE a real signal doc (type "message" — harmless
 *      on the kid phone: message-only signals are silent there)
 *   4. Cloudflare Worker  POST /api/send -> expect 200 {"success": true}
 *      (this fires a REAL FCM v1 HIGH-priority push to the device)
 *   5. Vercel backup      POST /api/send -> expect 200 {"success": true}
 *      (same signal id — the receiver dedupes by signalId, v1.10.1)
 *   6. Firestore REST: read the signal back -> status must be "delivered"
 *      with deliveredAt set
 *
 * Usage (from repo root):  node scripts/e2e_verify.mjs [deviceId]
 * Default deviceId: dev_e7b4fc8c5edef4d6
 */

import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
const ROOT = join(here, '..');

const WORKER_URL = 'https://signal-alarm-push.salman61902.workers.dev/api/send';
const VERCEL_URL = 'https://signal-alarm-app-peach.vercel.app/api/send';
const TARGET_DEVICE = process.argv[2] || 'dev_e7b4fc8c5edef4d6';

let pass = 0, fail = 0;
function check(name, cond, detail = '') {
  if (cond) { pass++; console.log(`  PASS  ${name}`); }
  else { fail++; console.log(`  FAIL  ${name}  ${detail}`); }
}

// --- 0. Service account: the SAME SERVICE_ACCOUNT secret the Worker runs
// with (env var / GitHub secret / `wrangler secret`). The old inline copy in
// vercel-backend/api/send.js was removed for security (GitHub secret scanning
// disabled that key on 2026-10-19), so the previous "extract from send.js"
// regex can no longer find anything.
//
//   Run:  SERVICE_ACCOUNT="$(cat service-account.json)" node scripts/e2e_verify.mjs <targetDeviceId>
const saRaw = process.env.SERVICE_ACCOUNT;
if (!saRaw) {
  console.error(
    'FAIL: SERVICE_ACCOUNT env var is not set.\n' +
    'This end-to-end check pushes through the REAL Firebase project, so it ' +
    'needs the service-account JSON (repo Settings -> Secrets and variables ' +
    '-> Actions -> SERVICE_ACCOUNT).\n\n' +
    '  SERVICE_ACCOUNT="$(cat service-account.json)" node scripts/e2e_verify.mjs\n'
  );
  process.exit(1);
}
const sa = JSON.parse(saRaw);
console.log(`service account : ${sa.client_email}`);
console.log(`project         : ${sa.project_id}`);
console.log(`target device   : ${TARGET_DEVICE}`);
console.log(`worker          : ${WORKER_URL}`);
console.log(`vercel          : ${VERCEL_URL}\n`);

// --- 1. Mint an OAuth access token (same JWT recipe as the Worker) ---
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
const now = Math.floor(Date.now() / 1000);
const header = { alg: 'RS256', typ: 'JWT' };
const claims = {
  iss: sa.client_email,
  scope: 'https://www.googleapis.com/auth/datastore',
  aud: 'https://oauth2.googleapis.com/token',
  iat: now - 60,
  exp: now + 3600,
};
const enc = new TextEncoder();
const unsigned =
  b64UrlEncode(enc.encode(JSON.stringify(header))) + '.' +
  b64UrlEncode(enc.encode(JSON.stringify(claims)));
const key = await crypto.subtle.importKey(
  'pkcs8', pemToBinary(sa.private_key),
  { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']
);
const signature = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, enc.encode(unsigned));
const jwt = unsigned + '.' + b64UrlEncode(signature);

const tokRes = await fetch('https://oauth2.googleapis.com/token', {
  method: 'POST',
  headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
  body: new URLSearchParams({
    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
    assertion: jwt,
  }),
});
const tok = await tokRes.json();
check('1. OAuth token minted (service account accepted by Google)',
  tokRes.ok && !!tok.access_token, `status ${tokRes.status}`);
const TOKEN = tok.access_token;
const FS = `https://firestore.googleapis.com/v1/projects/${sa.project_id}/databases/(default)/documents`;

// --- 2. Read the target device doc ---
const devRes = await fetch(`${FS}/devices/${encodeURIComponent(TARGET_DEVICE)}`, {
  headers: { Authorization: 'Bearer ' + TOKEN },
});
if (devRes.status === 404) {
  console.log(`\nDevice doc ${TARGET_DEVICE} not found in Firestore — nothing to push to.`);
  console.log('Register the app once (open it on the phone) and re-run.');
  process.exit(1);
}
const devDoc = await devRes.json();
const devFields = {};
for (const [k, v] of Object.entries(devDoc.fields || {})) {
  devFields[k] = v.stringValue ?? v.integerValue ?? v.doubleValue ?? v.booleanValue ?? v.timestampValue;
}
const hasToken = !!devFields.fcmToken && devFields.fcmToken.length > 20;
check('2. target device doc readable, fcmToken present',
  devRes.ok && hasToken,
  `fcmToken=${(devFields.fcmToken || '').slice(0, 12)}… lastSeen=${devFields.lastSeen || '?'}`);
console.log(`        deviceName=${devFields.deviceName || '?'} appType=${devFields.appType || '?'} version=${devFields.appVersion || '?'} batt=${devFields.batt ?? '?'}%`);

// --- 3. Create a real signal doc (type "message": silent on kid) ---
const t0 = Date.now();
const createdAt = new Date().toISOString();
const expiresAt = new Date(Date.now() + 24 * 3600 * 1000).toISOString();
const createRes = await fetch(`${FS}/signals`, {
  method: 'POST',
  headers: { Authorization: 'Bearer ' + TOKEN, 'Content-Type': 'application/json' },
  body: JSON.stringify({
    fields: {
      title: { stringValue: 'Backend verification' },
      message: { stringValue: 'e2e pipeline test — you can ignore this message.' },
      type: { stringValue: 'message' },
      targetDeviceId: { stringValue: TARGET_DEVICE },
      senderUid: { stringValue: 'e2e-verify-script' },
      senderName: { stringValue: 'verification' },
      createdAt: { timestampValue: createdAt },
      status: { stringValue: 'sent' },
      expiresAt: { timestampValue: expiresAt },
    },
  }),
});
const created = await createRes.json();
const signalId = (created.name || '').split('/').pop();
check('3. signal doc created in Firestore', createRes.ok && !!signalId,
  `status ${createRes.status}`);
console.log(`        signalId=${signalId}`);

// --- 4+5. Fire BOTH backends (exactly what the app does since v1.10.4) ---
async function fireBackend(name, url) {
  const t = Date.now();
  try {
    const res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ signalId }),
    });
    const body = await res.json().catch(() => ({}));
    const ms = Date.now() - t;
    check(`4. ${name}: 200 success (real FCM v1 push accepted)`,
      res.status === 200 && body.success === true,
      `got ${res.status} ${JSON.stringify(body)}`);
    console.log(`        (${ms} ms round-trip)`);
    return res.status === 200;
  } catch (e) {
    check(`4. ${name}: reachable`, false, String(e).slice(0, 120));
    return false;
  }
}
const workerOk = await fireBackend('Cloudflare Worker', WORKER_URL);
const vercelOk = await fireBackend('Vercel backup', VERCEL_URL);

// --- 6. Read the signal back: status must be "delivered" ---
await new Promise((r) => setTimeout(r, 800));
const sigRes = await fetch(`${FS}/signals/${signalId}`, {
  headers: { Authorization: 'Bearer ' + TOKEN },
});
const sigDoc = await sigRes.json();
const sigStatus = sigDoc.fields?.status?.stringValue;
const deliveredAt = sigDoc.fields?.deliveredAt?.timestampValue;
check('5. signal status flipped to "delivered" in Firestore',
  sigStatus === 'delivered', `status=${sigStatus}`);
console.log(`        deliveredAt=${deliveredAt || '-'}`);

console.log(`\n${pass} passed, ${fail} failed`);
if (!workerOk || !vercelOk) {
  console.log('\nNOTE: a backend 500 with "UNREGISTERED" means the device FCM');
  console.log('token is stale (app not online since it was reinstalled).');
  console.log('The backend + Firestore + OAuth chain still verified — open');
  console.log('the app once on the phone and re-run to see the full 200 path.');
}
process.exit(fail === 0 ? 0 : 1);
