// Mock-based test for the v1.23.61 (RT-F) owner-side read bridge:
// /api/read-bridge/get.
//
// Proves: the EITHER-role lane (the owner reads anything it owns; a kid
// reads ONLY the docs that target it / its own chunks / its own device),
// the same-shape 404 (missing == foreign, no oracle), the per-collection
// field WHITELISTS (non-whitelisted fields never leave the worker), and
// the kid's chunk-did binding. Stubs global fetch with a fake JWKS +
// in-memory Firestore, exactly like sig-bridge.mjs.
// Run: node cloudflare-backend/test/read-bridge.mjs
import crypto from 'node:crypto';
import worker from '../src/worker.js';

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
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'RS256', kid: KID, typ: 'JWT' };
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
const kidToken = (did) => mintToken({ sub: 'uid-' + did, user_id: 'uid-' + did, role: 'kid', did });
// The OWNER: a plain signed-in account session (email claim, no role).
const ownerToken = () =>
  mintToken({ sub: 'owner-uid', user_id: 'owner-uid', email: 'owner@example.com' });

// --- in-memory Firestore (REST-wrapped values, like the real REST API)
const store = new Map();
// v1.23.81: quota simulation — the exact 429 the production database
// served on 2026-11-20 (proven live with wrangler tail).
let quotaMode = false;
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const u = String(url);
  if (u.startsWith('https://www.googleapis.com/service_accounts')) {
    return mkJson({ keys: [{ ...pubJwk, kid: KID, alg: 'RS256', use: 'sig' }] });
  }
  if (u.startsWith('https://oauth2.googleapis.com/token')) {
    return mkJson({ access_token: 'mock-token', expires_in: 3600 });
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

const env = { SERVICE_ACCOUNT: JSON.stringify(SA), OWNER_EMAIL: 'owner@example.com' };
const BASE = 'https://worker.test';
const post = (path, token, body) =>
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

// --- fixtures ---------------------------------------------------------------
store.set('signals/sig_own', {
  targetDeviceId: { stringValue: 'dev_mine' },
  type: { stringValue: 'screenshot' },
  title: { stringValue: 'Screenshot' },
  status: { stringValue: 'delivered' },
  screenshotBase64: { stringValue: 'enc3:AAECAwQFBgcICQ==' },
  failReason: { nullValue: null },
  photoSetComplete: { booleanValue: false },
  senderUid: { stringValue: 'SECRET-UID' }, // NOT in the read whitelist
  senderName: { stringValue: 'Owner' },
  createdAt: { timestampValue: '2026-11-13T04:00:00.000Z' },
});
store.set('signals/sig_foreign', {
  targetDeviceId: { stringValue: 'dev_SOMEONE_ELSE' },
  type: { stringValue: 'screenshot' },
  status: { stringValue: 'sent' },
});
// A live chunk written by dev_mine + one written by someone else.
store.set('signals/str1__c0', {
  liveStreamId: { stringValue: 'str1' },
  seq: { integerValue: '0' },
  kind: { stringValue: 'audio' },
  did: { stringValue: 'dev_mine' },
  data: { stringValue: 'enc3:CHUNKDATA' },
  createdAt: { timestampValue: '2026-11-16T04:00:00.000Z' },
});
store.set('signals/str2__c0', {
  liveStreamId: { stringValue: 'str2' },
  seq: { integerValue: '0' },
  kind: { stringValue: 'audio' },
  did: { stringValue: 'dev_SOMEONE_ELSE' },
  data: { stringValue: 'enc3:NOT-YOURS' },
});
store.set('rt_sessions/sess_own', {
  targetDid: { stringValue: 'dev_mine' },
  kind: { stringValue: 'check' },
  status: { stringValue: 'connected' },
  offerSdp: { stringValue: 'v=0 offer' },
  answerSdp: { stringValue: 'v=0 answer' },
  kidCandidates: { arrayValue: { values: [{ stringValue: 'c1' }] } },
});
store.set('rt_sessions/sess_foreign', {
  targetDid: { stringValue: 'dev_SOMEONE_ELSE' },
  kind: { stringValue: 'check' },
  status: { stringValue: 'pending' },
});
store.set('devices/dev_mine', {
  deviceId: { stringValue: 'dev_mine' },
  deviceName: { stringValue: 'Kid Phone' },
  appType: { stringValue: 'kid' },
  fcmToken: { stringValue: 'SECRET-TOKEN' }, // NEVER in the whitelist
  pairAnonUid: { stringValue: 'SECRET-PAIR' }, // NEVER in the whitelist
  batt: { integerValue: '84' },
  btel: { stringValue: '3,12,1731717171000,1' },
  locEnc: { stringValue: 'enc3:loc' },
  lastSeen: { timestampValue: '2026-11-16T04:00:00.000Z' },
});

// ============ auth + shape gates ============================================

// 1. no token -> 401; GET -> 405
{
  const r1 = await post('/api/read-bridge/get', null, { path: 'signals/sig_own' });
  const r2 = await worker.fetch(new Request(BASE + '/api/read-bridge/get', { method: 'GET' }), env);
  check('auth gates (401/405)', r1.status === 401 && r2.status === 405, `${r1.status}/${r2.status}`);
}

// 2. bad paths -> 400 (wrong collection, traversal, missing)
{
  const r1 = await post('/api/read-bridge/get', ownerToken(), { path: 'users/x' });
  const r2 = await post('/api/read-bridge/get', ownerToken(), { path: '../etc/passwd' });
  const r3 = await post('/api/read-bridge/get', ownerToken(), {});
  check('bad paths -> 400', r1.status === 400 && r2.status === 400 && r3.status === 400,
    `${r1.status}/${r2.status}/${r3.status}`);
}

// ============ signals =======================================================

// 3. the OWNER reads a result doc: whitelisted fields only
{
  const res = await post('/api/read-bridge/get', ownerToken(), { path: 'signals/sig_own' });
  const body = await res.json();
  check(
    'owner reads result doc (whitelist enforced)',
    res.status === 200 && body.ok === true &&
      body.doc.screenshotBase64 === 'enc3:AAECAwQFBgcICQ==' &&
      body.doc.status === 'delivered' &&
      body.doc.failReason === null &&
      body.doc.photoSetComplete === false &&
      !('senderUid' in body.doc),
    JSON.stringify(body).slice(0, 140)
  );
}

// 4. the KID reads its OWN command doc; a foreign doc is the SAME 404 as
//    a missing one (no oracle)
{
  const rA = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/sig_own' });
  const bodyA = await rA.json();
  const rB = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/sig_foreign' });
  const rC = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/sig_missing' });
  const bodyB = await rB.json();
  const bodyC = await rC.json();
  check(
    'kid reads own doc; foreign == missing (same 404)',
    rA.status === 200 && bodyA.doc.screenshotBase64 === 'enc3:AAECAwQFBgcICQ==' &&
      rB.status === 404 && rC.status === 404 &&
      JSON.stringify(bodyB) === JSON.stringify(bodyC),
    `${rA.status}/${rB.status}/${rC.status}`
  );
}

// ============ live chunks ===================================================

// 5. the KID reads its OWN chunk (did binding); the OWNER reads any chunk
{
  const rKid = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/str1__c0' });
  const bKid = await rKid.json();
  const rOwner = await post('/api/read-bridge/get', ownerToken(), { path: 'signals/str1__c0' });
  check(
    'chunk: kid-own + owner-any reads carry kind + data',
    rKid.status === 200 && bKid.doc.kind === 'audio' && bKid.doc.data === 'enc3:CHUNKDATA' &&
      rOwner.status === 200,
    `${rKid.status}/${rOwner.status}`
  );
}

// 6. a kid CANNOT read another device's chunk (404, same shape as missing)
{
  const rA = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/str2__c0' });
  const rB = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/str9__c9' });
  const bA = await rA.json();
  const bB = await rB.json();
  check(
    "foreign chunk == missing chunk (same 404)",
    rA.status === 404 && rB.status === 404 && JSON.stringify(bA) === JSON.stringify(bB),
    `${rA.status}/${rB.status}`
  );
}

// ============ rt_sessions ===================================================

// 7. owner reads any session; kid reads only its targetDid-bound one
{
  const rOwner = await post('/api/read-bridge/get', ownerToken(), { path: 'rt_sessions/sess_own' });
  const bOwner = await rOwner.json();
  const rKid = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'rt_sessions/sess_own' });
  const rForeign = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'rt_sessions/sess_foreign' });
  check(
    'sessions: owner-any + kid-own targetDid binding (foreign 404)',
    rOwner.status === 200 && bOwner.doc.answerSdp === 'v=0 answer' &&
      Array.isArray(bOwner.doc.kidCandidates) && bOwner.doc.kidCandidates[0] === 'c1' &&
      rKid.status === 200 && rForeign.status === 404,
    `${rOwner.status}/${rKid.status}/${rForeign.status}`
  );
}

// ============ devices =======================================================

// 8. kid reads ONLY its own device doc; the owner reads any — and the
//    secrets (fcmToken, pairAnonUid) are NEVER in the response
{
  const rKid = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'devices/dev_mine' });
  const bKid = await rKid.json();
  const rForeign = await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'devices/dev_other' });
  const rOwner = await post('/api/read-bridge/get', ownerToken(), { path: 'devices/dev_mine' });
  const bOwner = await rOwner.json();
  check(
    'devices: kid-own only; liveness + btel + locEnc served; secrets stripped',
    rKid.status === 200 && bKid.doc.btel === '3,12,1731717171000,1' &&
      bKid.doc.locEnc === 'enc3:loc' && bKid.doc.batt === 84 &&
      !('fcmToken' in bKid.doc) && !('pairAnonUid' in bKid.doc) &&
      rForeign.status === 404 && rOwner.status === 200 && !('fcmToken' in bOwner.doc),
    `${rKid.status}/${rForeign.status}/${rOwner.status}`
  );
}

// ============ missing docs ==================================================

// 9. a missing doc is a plain 404 for the owner too (the honest verdict
//    the last-chance ladders treat as "nothing new")
{
  const r = await post('/api/read-bridge/get', ownerToken(), { path: 'signals/sig_never' });
  check('missing doc -> 404 for the owner', r.status === 404, 'got ' + r.status);
}

// --- v1.23.73 (audit BE-02): ANONYMOUS identities are NOT the owner -----
// A validly-signed project token with no email and no role claim (exactly
// what anyone minting an anonymous sign-in with the public Firebase API
// key gets) used to fall into the owner branch and read ANY doc. Now it
// must 403 — and so must a signed-in session with the WRONG email.
{
  const anonToken = mintToken({ sub: 'anon-uid', user_id: 'anon-uid' });
  const strangerToken = mintToken({ sub: 'stranger-uid', user_id: 'stranger-uid', email: 'stranger@example.com' });
  const rAnon = await post('/api/read-bridge/get', anonToken, { path: 'signals/sig_own' });
  const rStranger = await post('/api/read-bridge/get', strangerToken, { path: 'signals/sig_own' });
  const bAnon = await rAnon.json();
  check(
    'anonymous + wrong-email identities -> 403, no doc body',
    rAnon.status === 403 && rStranger.status === 403 && bAnon.error &&
      bAnon.error.includes('owner'),
    `${rAnon.status}/${rStranger.status} ${JSON.stringify(bAnon)}`
  );
}

// --- v1.23.81 (the quota round): the honest verdict on a dead database ---
// With Firestore answering the exact 429 the production database served on
// 2026-11-20, the owner's read lane answers 429 quota_exhausted (the app
// can then say the truth — "the daily free quota ran out" — instead of a
// generic relay failure, and stop hammering).
{
  quotaMode = true;
  const r = await post('/api/read-bridge/get', ownerToken(), { path: 'signals/sig_own' });
  const b = await r.json();
  quotaMode = false;
  check(
    'Firestore 429 -> 429 quota_exhausted (v1.23.81)',
    r.status === 429 && b.error === 'quota_exhausted',
    `status=${r.status} body=${JSON.stringify(b)}`
  );
}

console.log(failures === 0 ? '\nALL READ-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
