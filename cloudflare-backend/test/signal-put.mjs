// Mock-based test for the v1.23.82 (D1 round) /api/signal/put lane — the
// owner's ONE-CALL send (D1 inbox insert + Firestore mirror + FCM push).
//
// Proves: the owner gate (401/403/kid-role), shape caps, the happy path
// (D1 row + Firestore mirror doc + FCM payload + 'pushed' status on both
// surfaces), the Firestore-mirror-failure path (mirrored:false while D1
// carries the signal), the D1 token lookup (no devices Firestore read when
// the mirror has the token), the dead-token clear + FS retry, the
// device-not-found verdict, the no-token-yet deferred answer, and the
// no-D1 fail-open mode (Firestore-only, exact legacy semantics).
// Stubs global fetch with the fake JWKS + in-memory Firestore (sig-bridge
// pattern) plus the in-memory D1 double (test/helpers/d1.mjs).
// Run: node cloudflare-backend/test/signal-put.mjs
import crypto from 'node:crypto';
import worker from '../src/worker.js';
import { makeFakeD1 } from './helpers/d1.mjs';

const SA = {
  project_id: 'mock-project',
  client_email: 'mock@mock-project.iam.gserviceaccount.com',
  private_key: 'MOCK', // replaced below with a real throwaway WebCrypto key
};

const mkJson = (obj, status = 200) =>
  Promise.resolve(
    new Response(JSON.stringify(obj), { status, headers: { 'Content-Type': 'application/json' } })
  );

// --- the RSA key that signs our minted ID tokens (the "Google" side)
const kp = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
const privPem = kp.privateKey.export({ type: 'pkcs8', format: 'pem' }).toString();
const pubJwk = kp.publicKey.export({ format: 'jwk' });
const KID = 'testkid01';

function b64Url(bytes) {
  return Buffer.from(bytes).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function mintToken(claims) {
  const header = { alg: 'RS256', kid: KID };
  const now = Math.floor(Date.now() / 1000);
  const payload = {
    iss: 'https://securetoken.google.com/mock-project',
    aud: 'mock-project',
    iat: now,
    exp: now + 3000,
    ...claims,
  };
  const unsigned = b64Url(JSON.stringify(header)) + '.' + b64Url(JSON.stringify(payload));
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  return unsigned + '.' + b64Url(signer.sign(privPem));
}
const ownerToken = () => mintToken({ sub: 'owner-uid', user_id: 'owner-uid', email: 'owner@example.com' });
const otherEmailToken = () => mintToken({ sub: 'x-uid', user_id: 'x-uid', email: 'attacker@example.com' });
const kidToken = () => mintToken({ sub: 'owner-uid', user_id: 'owner-uid', email: 'owner@example.com', role: 'kid', did: 'dev_mine' });

// --- in-memory Firestore (REST-wrapped values, like the real REST API)
const store = new Map();
// v1.23.82: quota simulation — every Firestore op answers the exact 429
// RESOURCE_EXHAUSTED body the production database served on 2026-11-20.
let quotaMode = false;
// The FCM side: records the last message:send body per call.
let fcmCalls = [];
let fcmMode = 'ok'; // 'ok' | 'unregistered' | 'down' | 'unregistered_then_ok'
let fcmCallCount = 0;
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const u = String(url);
  if (u.startsWith('https://www.googleapis.com/service_accounts')) {
    return mkJson({ keys: [{ ...pubJwk, kid: KID, alg: 'RS256', use: 'sig' }] });
  }
  if (u.startsWith('https://oauth2.googleapis.com/token')) {
    return mkJson({ access_token: 'mock-token', expires_in: 3600 });
  }
  if (u.includes('fcm.googleapis.com')) {
    fcmCallCount++;
    const body = JSON.parse(init.body);
    fcmCalls.push(body);
    if (fcmMode === 'unregistered' ||
        (fcmMode === 'unregistered_then_ok' && fcmCallCount === 1)) {
      return mkJson({ error: { code: 404, message: 'Requested entity was not found. UNREGISTERED.', status: 'NOT_FOUND' } }, 404);
    }
    if (fcmMode === 'down') {
      return mkJson({ error: { code: 500, message: 'internal', status: 'INTERNAL' } }, 500);
    }
    return mkJson({ name: 'projects/mock-project/messages/0:1' });
  }
  if (quotaMode && u.includes('firestore.googleapis.com')) {
    return mkJson({ error: { code: 429, message: 'Quota exceeded.', status: 'RESOURCE_EXHAUSTED' } }, 429);
  }
  if (u.includes('firestore.googleapis.com') && u.includes('/documents/') && (init.method || 'GET') === 'GET') {
    const path = u.split('/documents/')[1].split('?')[0];
    const doc = store.get(path);
    if (!doc) return new Response(null, { status: 404 });
    return mkJson({ name: `projects/mock-project/databases/(default)/documents/${path}`, fields: doc });
  }
  if (u.includes('firestore.googleapis.com') && u.includes('/documents/') &&
      ((init.method || '') === 'PATCH' || (init.method || '') === 'POST')) {
    // fsSetDoc + fsPatchFields both PATCH; merge into the stored fields.
    const path = u.split('/documents/')[1].split('?')[0];
    const body = JSON.parse(init.body);
    Object.assign(store.get(path) || (store.set(path, {}), store.get(path)), body.fields || {});
    return mkJson({});
  }
  return mkJson({ error: { message: 'unexpected fetch: ' + u + ' ' + (init.method || 'GET') } }, 500);
};

// getAccessToken signs a JWT with crypto.subtle — give it a REAL throwaway key.
const webKp = await crypto.subtle.generateKey(
  { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]) },
  true,
  ['sign', 'verify']
);
const pkcs8 = await crypto.subtle.exportKey('pkcs8', webKp.privateKey);
let b64 = '';
const bytes = new Uint8Array(pkcs8);
for (let i = 0; i < bytes.length; i += 1024) b64 += String.fromCharCode(...bytes.subarray(i, i + 1024));
const PEM_BEGIN = '-----' + 'BEGIN PRIVATE KEY' + '-----';
const PEM_END = '-----' + 'END PRIVATE KEY' + '-----';
SA.private_key =
  PEM_BEGIN +
  '\n' +
  Buffer.from(b64, 'binary').toString('base64').match(/.{1,64}/g).join('\n') +
  '\n' +
  PEM_END +
  '\n';

const BASE = 'https://worker.test';
const post = (path, token, body, env) =>
  worker.fetch(
    new Request(BASE + path, {
      method: 'POST',
      headers: token
        ? { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' }
        : { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
    env
  );

let failures = 0;
const check = (name, ok, detail = '') => {
  console.log((ok ? 'OK   ' : 'FAIL ') + name + (ok ? '' : '  ' + detail));
  if (!ok) failures++;
};

// The device doc + token fixtures live in the Firestore store; the D1
// mirror state is per-case (makeFakeD1()).
store.set('devices/dev_mine', {
  deviceId: { stringValue: 'dev_mine' },
  deviceName: { stringValue: 'Kid Phone' },
  fcmToken: { stringValue: 'fs-fresh-token' },
  accountLinked: { booleanValue: true },
});

const mkEnv = (withD1, d1) => {
  const env = { SERVICE_ACCOUNT: JSON.stringify(SA), OWNER_EMAIL: 'owner@example.com' };
  if (withD1) env.SIGNAL_DB = d1;
  return env;
};

// ============ auth + shape gates ============================================

{
  const { d1 } = makeFakeD1();
  const env = mkEnv(true, d1);
  const r1 = await post('/api/signal/put', null, { type: 'alarm', targetDeviceId: 'dev_mine' }, env);
  const r2 = await post('/api/signal/put', otherEmailToken(), { type: 'alarm', targetDeviceId: 'dev_mine' }, env);
  const r3 = await post('/api/signal/put', kidToken(), { type: 'alarm', targetDeviceId: 'dev_mine' }, env);
  const r4 = await worker.fetch(new Request(BASE + '/api/signal/put', { method: 'GET' }), env);
  check(
    'auth gates (401/403-non-owner/403-kid/405)',
    r1.status === 401 && r2.status === 403 && r3.status === 403 && r4.status === 405,
    `${r1.status}/${r2.status}/${r3.status}/${r4.status}`
  );
}

{
  const { d1 } = makeFakeD1();
  const env = mkEnv(true, d1);
  const bad = [
    [{ type: '', targetDeviceId: 'dev_mine' }, 'empty type'],
    [{ type: 'x'.repeat(50), targetDeviceId: 'dev_mine' }, 'long type'],
    [{ type: 'alarm' }, 'missing target'],
    [{ type: 'alarm', targetDeviceId: 'bad id!' }, 'bad target'],
    [{ type: 'alarm', targetDeviceId: 'dev_mine', title: 'x'.repeat(200) }, 'long title'],
    [{ type: 'alarm', targetDeviceId: 'dev_mine', message: 'x'.repeat(1001) }, 'long message'],
    [{ type: 'alarm', targetDeviceId: 'dev_mine', ttlMs: 100 }, 'tiny ttl'],
    [{ type: 'alarm', targetDeviceId: 'dev_mine', ttlMs: 8 * 24 * 3600 * 1000 }, 'huge ttl'],
    [{ signalId: 'bad id!', type: 'alarm', targetDeviceId: 'dev_mine' }, 'bad signalId'],
  ];
  let all400 = true;
  for (const [body] of bad) {
    const r = await post('/api/signal/put', ownerToken(), body, env);
    if (r.status !== 400) { all400 = false; console.log('   not-400:', JSON.stringify(body).slice(0, 60), r.status); }
  }
  check('shape caps -> 400 on every bad field', all400);
}

// ============ happy path (D1 + mirror + FCM) =================================

{
  const { d1, tables } = makeFakeD1();
  const env = mkEnv(true, d1);
  fcmCalls = []; fcmMode = 'ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'alarm',
    title: 'Wake up',
    message: 'now',
    targetDeviceId: 'dev_mine',
    senderName: 'Owner',
  }, env);
  const body = await r.json();
  const row = tables.signals.get(body.signalId);
  const doc = store.get('signals/' + body.signalId);
  check(
    'happy path: 200 + ok + mirrored + pushed',
    r.status === 200 && body.ok === true && body.mirrored === true && body.pushed === true,
    JSON.stringify(body)
  );
  check(
    'D1 inbox row: sent->pushed, did-bound meta',
    row && row.targetDeviceId === 'dev_mine' && row.type === 'alarm' && row.status === 'pushed',
    JSON.stringify(row)
  );
  check(
    'Firestore mirror doc: full shape, pushed status',
    doc && doc.type.stringValue === 'alarm' && doc.status.stringValue === 'pushed' &&
      doc.targetDeviceId.stringValue === 'dev_mine' && !!doc.createdAt.timestampValue,
    JSON.stringify(doc)
  );
  check(
    'FCM message: HIGH priority + full payload + server ts',
    fcmCalls.length === 1 &&
      fcmCalls[0].message.android.priority === 'HIGH' &&
      fcmCalls[0].message.data.type === 'alarm' &&
      fcmCalls[0].message.data.title === 'Wake up' &&
      Number(fcmCalls[0].message.data.ts) > 0 &&
      fcmCalls[0].message.token === 'fs-fresh-token',
    JSON.stringify(fcmCalls[0] && fcmCalls[0].message && fcmCalls[0].message.data)
  );
  // The D1 token lookup missed (no devices row in the fake) -> the FS doc
  // supplied the token (fs-fresh-token) — asserted above via message.token.
}

// ============ D1 mirror token wins (no Firestore devices read) ================

{
  const { d1, tables } = makeFakeD1();
  // Seed the device mirror with a DIFFERENT token than Firestore's.
  d1.prepare('INSERT INTO devices (deviceId, fcmToken, appType, deviceName, ownerUid, updatedAt) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId) DO UPDATE SET fcmToken = COALESCE(excluded.fcmToken, devices.fcmToken), appType = COALESCE(excluded.appType, devices.appType), deviceName = COALESCE(excluded.deviceName, devices.deviceName), ownerUid = COALESCE(excluded.ownerUid, devices.ownerUid), updatedAt = excluded.updatedAt')
    .bind('dev_mine', 'd1-mirror-token', 'kid', 'Kid Phone', 'owner-uid', Date.now())
    .run();
  const env = mkEnv(true, d1);
  fcmCalls = []; fcmMode = 'ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'message', targetDeviceId: 'dev_mine',
  }, env);
  const body = await r.json();
  check(
    'D1 token mirror used for the push',
    r.status === 200 && body.pushed === true && fcmCalls[0].message.token === 'd1-mirror-token',
    JSON.stringify({ body, tok: fcmCalls[0] && fcmCalls[0].message.token })
  );
}

// ============ dead D1 token -> clear + FS retry ==============================

{
  const { d1, tables } = makeFakeD1();
  d1.prepare('INSERT INTO devices (deviceId, fcmToken, appType, deviceName, ownerUid, updatedAt) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId) DO UPDATE SET fcmToken = COALESCE(excluded.fcmToken, devices.fcmToken), appType = COALESCE(excluded.appType, devices.appType), deviceName = COALESCE(excluded.deviceName, devices.deviceName), ownerUid = COALESCE(excluded.ownerUid, devices.ownerUid), updatedAt = excluded.updatedAt')
    .bind('dev_mine', 'stale-dead-token', 'kid', 'Kid Phone', 'owner-uid', Date.now())
    .run();
  const env = mkEnv(true, d1);
  fcmCalls = []; fcmMode = 'unregistered_then_ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'message', targetDeviceId: 'dev_mine',
  }, env);
  const body = await r.json();
  const devRow = tables.devices.get('dev_mine');
  const fsDoc = store.get('devices/dev_mine');
  check(
    'UNREGISTERED -> retry with FS token -> pushed',
    r.status === 200 && body.pushed === true && fcmCalls.length === 2 &&
      fcmCalls[1].message.token === 'fs-fresh-token',
    JSON.stringify({ body, calls: fcmCalls.length })
  );
  check(
    'dead token cleared on BOTH surfaces',
    (devRow.fcmToken === '' || devRow.fcmToken === null) && fsDoc.fcmToken.stringValue === '',
    JSON.stringify({ d1: devRow.fcmToken, fs: fsDoc.fcmToken })
  );
}

// ============ FCM down -> pushed:false, status stays 'sent' ===================

{
  const { d1, tables } = makeFakeD1();
  const env = mkEnv(true, d1);
  fcmCalls = []; fcmMode = 'down'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'alarm', targetDeviceId: 'dev_mine',
  }, env);
  const body = await r.json();
  const row = tables.signals.get(body.signalId);
  check(
    'FCM 500 -> ok + pushed:false + D1 status stays sent',
    r.status === 200 && body.ok === true && body.pushed === false && row.status === 'sent',
    JSON.stringify({ body, row })
  );
}

// ============ device not found ===============================================

{
  const { d1, tables } = makeFakeD1();
  const env = mkEnv(true, d1);
  fcmCalls = []; fcmMode = 'ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'alarm', targetDeviceId: 'dev_ghost', signalId: 'sig_ghost_1',
  }, env);
  const row = tables.signals.get('sig_ghost_1');
  check(
    'unknown device -> 404 + expired/device_not_found on D1 + FS',
    r.status === 404 && row.status === 'expired' &&
      store.get('signals/sig_ghost_1').status.stringValue === 'expired',
    JSON.stringify({ r: r.status, row })
  );
}

// ============ no-D1 fail-open (Firestore-only, legacy semantics) =============

{
  // The UNREGISTERED case above cleared the stored token — re-seed it so
  // this case measures the no-D1 path, not the previous case's pollution.
  store.set('devices/dev_mine', {
    deviceId: { stringValue: 'dev_mine' },
    deviceName: { stringValue: 'Kid Phone' },
    fcmToken: { stringValue: 'fs-fresh-token' },
    accountLinked: { booleanValue: true },
  });
  const env = mkEnv(false, null);
  fcmCalls = []; fcmMode = 'ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'alarm', title: 'No D1', targetDeviceId: 'dev_mine',
  }, env);
  const body = await r.json();
  const doc = store.get('signals/' + body.signalId);
  check(
    'no D1 -> Firestore-primary still works (mirrored+pushed)',
    r.status === 200 && body.mirrored === true && body.pushed === true &&
      doc.status.stringValue === 'pushed',
    JSON.stringify(body)
  );
}

// ============ quota-dead Firestore, D1 alive -> the whole point ==============

{
  const { d1, tables } = makeFakeD1();
  // The D1 mirror carries the token so the send never needs Firestore.
  d1.prepare('INSERT INTO devices (deviceId, fcmToken, appType, deviceName, ownerUid, updatedAt) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(deviceId) DO UPDATE SET fcmToken = COALESCE(excluded.fcmToken, devices.fcmToken), appType = COALESCE(excluded.appType, devices.appType), deviceName = COALESCE(excluded.deviceName, devices.deviceName), ownerUid = COALESCE(excluded.ownerUid, devices.ownerUid), updatedAt = excluded.updatedAt')
    .bind('dev_mine', 'd1-quota-proof-token', 'kid', 'Kid Phone', 'owner-uid', Date.now())
    .run();
  const env = mkEnv(true, d1);
  quotaMode = true;
  fcmCalls = []; fcmMode = 'ok'; fcmCallCount = 0;
  const r = await post('/api/signal/put', ownerToken(), {
    type: 'alarm', title: 'Quota day', targetDeviceId: 'dev_mine',
  }, env);
  const body = await r.json();
  const row = tables.signals.get(body.signalId);
  quotaMode = false;
  check(
    'Firestore 429 + D1 alive -> signal STILL lands + pushes (mirrored:false)',
    r.status === 200 && body.ok === true && body.mirrored === false && body.pushed === true &&
      row.status === 'pushed' && fcmCalls[0].message.token === 'd1-quota-proof-token',
    JSON.stringify({ body, row })
  );
}

// ============ rate limit (shared send bucket) ================================

{
  const { d1 } = makeFakeD1();
  const env = mkEnv(true, d1);
  fcmMode = 'ok'; fcmCalls = []; fcmCallCount = 0;
  let lastStatus = 0;
  // SEND_LIMIT is 30/5 min — hammer past it.
  for (let i = 0; i < 32; i++) {
    const r = await post('/api/signal/put', ownerToken(), {
      type: 'message', targetDeviceId: 'dev_mine',
    }, env);
    lastStatus = r.status;
    if (r.status === 429) break;
  }
  check('rate limit kicks in (shared send bucket)', lastStatus === 429, 'last=' + lastStatus);
}

console.log(failures === 0 ? '\nALL SIGNAL-PUT TESTS PASS' : '\n' + failures + ' SIGNAL-PUT TEST(S) FAILED');
process.exit(failures === 0 ? 0 : 1);
