// Mock-based test for the v1.23.54 (RT-C) HTTPS signaling bridge:
// /api/rt-bridge/session + /api/rt-bridge/write.
//
// Proves: the did binding (a kid reads/writes ONLY its own session), the
// same-shape 404 (no registration oracle), the kid-only role gate, the
// kid-aware-9 write caps, and that owner-owned fields (answerSdp etc.)
// can never be smuggled through the bridge write schema. Stubs global
// fetch with a fake JWKS + in-memory Firestore, exactly like
// pair-rebind.mjs.
// Run: node cloudflare-backend/test/rt-bridge.mjs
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
const plainToken = () => mintToken({ sub: 'owner-uid', user_id: 'owner-uid' });

// --- in-memory Firestore
const store = new Map();
const realFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const u = String(url);
  if (u.startsWith('https://www.googleapis.com/service_accounts')) {
    return mkJson({ keys: [{ ...pubJwk, kid: KID, alg: 'RS256', use: 'sig' }] });
  }
  if (u.startsWith('https://oauth2.googleapis.com/token')) {
    return mkJson({ access_token: 'mock-token', expires_in: 3600 });
  }
  if (u.includes('firestore.googleapis.com') && u.includes('/documents/') && (init.method || 'GET') === 'GET') {
    const path = u.split('/documents/')[1].split('?')[0];
    const doc = store.get(path);
    if (!doc) return new Response(null, { status: 404 });
    return mkJson({ name: `projects/mock-project/databases/(default)/documents/${path}`, fields: doc });
  }
  if (u.includes('firestore.googleapis.com') && u.includes('/documents/') && (init.method || '') === 'PATCH') {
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

// --- the kid's own session doc (targetDid dev_mine), fully populated.
const ownSession = {
  targetDid: { stringValue: 'dev_mine' },
  kind: { stringValue: 'check' },
  status: { stringValue: 'pending' },
  offerSdp: { stringValue: 'v=0 offer' },
  answerSdp: { stringValue: 'v=0 answer' },
  kidCandidates: { arrayValue: { values: [{ stringValue: 'candidate:1' }] } },
  ownerCandidates: { arrayValue: { values: [{ stringValue: 'candidate:o1' }] } },
  kidDiag: { stringValue: 'turn: available' },
  ownerIce: { stringValue: '{"iceServers":[]}' },
  kidIce: { stringValue: '{"iceServers":[]}' },
  stopReason: { stringValue: null },
};
store.set('rt_sessions/sess_own', ownSession);
store.set('rt_sessions/sess_other', {
  targetDid: { stringValue: 'dev_SOMEONE_ELSE' },
  kind: { stringValue: 'check' },
  status: { stringValue: 'pending' },
});

// 1. GET -> 405
{
  const res = await worker.fetch(new Request(BASE + '/api/rt-bridge/session', { method: 'GET' }), env);
  check('GET /session returns 405', res.status === 405);
}

// 2. POST without a token -> 401
{
  const res = await post('/api/rt-bridge/session', null, { sessionId: 'sess_own' });
  check('no token -> 401', res.status === 401, 'got ' + res.status);
}

// 3. Non-kid token (no role/did claims) -> 403
{
  const res = await post('/api/rt-bridge/session', plainToken(), { sessionId: 'sess_own' });
  check('non-kid token -> 403', res.status === 403, 'got ' + res.status);
}

// 4. Own session -> 200 with the full session (incl. answerSdp!)
{
  const res = await post('/api/rt-bridge/session', kidToken('dev_mine'), { sessionId: 'sess_own' });
  const body = await res.json();
  check(
    'own session -> 200 + answerSdp delivered',
    res.status === 200 &&
      body.ok === true &&
      body.session.answerSdp === 'v=0 answer' &&
      body.session.status === 'pending' &&
      body.session.kind === 'check' &&
      Array.isArray(body.session.ownerCandidates) &&
      body.session.ownerCandidates[0] === 'candidate:o1' &&
      body.session.kidDiag === 'turn: available',
    JSON.stringify(body).slice(0, 200)
  );
}

// 5. Someone else's session -> 404, same shape as a missing doc (no oracle)
{
  const resA = await post('/api/rt-bridge/session', kidToken('dev_mine'), { sessionId: 'sess_other' });
  const resB = await post('/api/rt-bridge/session', kidToken('dev_mine'), { sessionId: 'sess_missing' });
  const a = await resA.json();
  const b = await resB.json();
  check(
    "someone else's session 404 == missing doc 404 (same body)",
    resA.status === 404 && resB.status === 404 && JSON.stringify(a) === JSON.stringify(b),
    `other=${resA.status} missing=${resB.status} bodies ${JSON.stringify(a)} vs ${JSON.stringify(b)}`
  );
}

// 6. Bad sessionId shapes -> 400
{
  const r1 = await post('/api/rt-bridge/session', kidToken('dev_mine'), { sessionId: '../etc' });
  const r2 = await post('/api/rt-bridge/session', kidToken('dev_mine'), {});
  check('bad sessionId shapes -> 400', r1.status === 400 && r2.status === 400, `${r1.status}/${r2.status}`);
}

// 7. write: honest kidDiag -> 200 + lands in the store
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'session-doc reads are timing out on this phone (streak 2)',
  });
  const ok = res.status === 200;
  const landed = store.get('rt_sessions/sess_own').kidDiag.stringValue.includes('streak 2');
  check('kidDiag write lands', ok && landed, `res=${res.status} landed=${landed}`);
}

// 8. write: status + stopReason together -> both land (one PATCH)
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    status: 'failed',
    stopReason: 'no answer read from the session doc within 40 s',
  });
  const doc = store.get('rt_sessions/sess_own');
  check(
    'status+stopReason write lands',
    res.status === 200 &&
      doc.status.stringValue === 'failed' &&
      doc.stopReason.stringValue.includes('no answer read'),
    `res=${res.status} status=${doc.status.stringValue} reason=${doc.stopReason && doc.stopReason.stringValue}`
  );
}

// 9. write: oversize kidDiag -> 400 (kid-aware-9 cap)
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'x'.repeat(2000),
  });
  check('oversize kidDiag -> 400', res.status === 400, 'got ' + res.status);
}

// 10. write: answerSdp smuggled alongside an honest field -> ignored
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'honest line',
    answerSdp: 'FORGED',
    targetDid: 'dev_mine',
    ownerCandidates: ['FORGED-CAND'],
  });
  const doc = store.get('rt_sessions/sess_own');
  check(
    'owner-owned fields cannot be written through the bridge',
    res.status === 200 &&
      doc.answerSdp.stringValue === 'v=0 answer' &&
      doc.targetDid.stringValue === 'dev_mine' &&
      doc.kidDiag.stringValue === 'honest line',
    `res=${res.status} answer=${doc.answerSdp.stringValue}`
  );
}

// 11. write: someone else's session -> 404, nothing written
{
  const before = JSON.stringify(store.get('rt_sessions/sess_other'));
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_other',
    kidDiag: 'intrusion attempt',
  });
  check(
    "write to someone else's session -> 404 + no write",
    res.status === 404 && JSON.stringify(store.get('rt_sessions/sess_other')) === before,
    'got ' + res.status
  );
}

// 12. write: no writable field at all -> 400
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), { sessionId: 'sess_own' });
  check('empty write -> 400', res.status === 400, 'got ' + res.status);
}

// 13. write: GET -> 405
{
  const res = await worker.fetch(new Request(BASE + '/api/rt-bridge/write', { method: 'GET' }), env);
  check('GET /write returns 405', res.status === 405);
}

console.log(failures === 0 ? '\nALL RT-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
