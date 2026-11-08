// Mock-based sanity test for the v1.22.6 /api/pair/report route (the
// link-apply failure feedback path). Stubs global fetch with a fake JWKS +
// fake Firestore REST responses and exercises the full auth/binding/state
// matrix offline. Run: node cloudflare-backend/test/pair-report.mjs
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

// --- generate the RSA key that signs our minted ID tokens (the "Google" side)
const kp = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
const privPem = kp.privateKey.export({ type: 'pkcs8', format: 'pem' }).toString();
const pubJwk = kp.publicKey.export({ format: 'jwk' });
const KID = 'testkid01';

function b64Url(bytes) {
  return Buffer.from(bytes).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function mintIdToken(uid) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'RS256', kid: KID, typ: 'JWT' };
  const payload = {
    iss: 'https://securetoken.google.com/mock-project',
    aud: 'mock-project',
    iat: now,
    exp: now + 3000,
    sub: uid,
    user_id: uid,
  };
  const unsigned = b64Url(JSON.stringify(header)) + '.' + b64Url(JSON.stringify(payload));
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  return unsigned + '.' + b64Url(signer.sign(privPem));
}

// --- in-memory Firestore
const store = new Map();
const patches = [];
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
    patches.push({ path, body });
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
// Built piecewise so the PEM markers survive verbatim in the source.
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
const post = (token, body) =>
  worker.fetch(
    new Request(BASE + '/api/pair/report', {
      method: 'POST',
      headers: token ? { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' } : {},
      body: JSON.stringify(body),
    }),
    env
  );

let failures = 0;
const check = (name, ok) => { console.log((ok ? 'OK   ' : 'FAIL ') + name); if (!ok) failures++; };

// A registered, pair-bound device + a pending account_link doc.
store.set('devices/dev_V2556', { pairAnonUid: { stringValue: 'anon-1' }, deviceId: { stringValue: 'dev_V2556' } });
store.set('signals/sig_1', {
  targetDeviceId: { stringValue: 'dev_V2556' },
  type: { stringValue: 'account_link' },
  status: { stringValue: 'sent' },
  payload: { stringValue: 'CIPHERTEXT' },
});

// 1. No token -> 401.
{
  const r = await post(null, {});
  check('no token -> 401', r.status === 401);
}

// 2. Valid binding + pending doc -> stamp failed + link_ reason + payload wiped.
{
  const r = await post(mintIdToken('anon-1'), { deviceId: 'dev_V2556', signalId: 'sig_1', reason: 'decrypt_failed' });
  const b = await r.json();
  check('valid report -> 200 success', r.status === 200 && b.success === true);
  check('reason echoed (whitelisted code)', b.reason === 'decrypt_failed');
  const sig = store.get('signals/sig_1');
  check('doc status=failed', sig.status.stringValue === 'failed');
  check('doc reason=link_decrypt_failed', sig.reason.stringValue === 'link_decrypt_failed');
  check('doc payload wiped', sig.payload.stringValue === '');
}

// 3. Same session re-reports -> doc is no longer pending -> not_applicable, no patch.
{
  const before = patches.length;
  const r = await post(mintIdToken('anon-1'), { deviceId: 'dev_V2556', signalId: 'sig_1', reason: 'signin_failed' });
  const b = await r.json();
  check('re-report -> not_applicable', r.status === 200 && b.success === false && b.error === 'not_applicable');
  check('no extra patch written', patches.length === before);
}

// 4. A DIFFERENT session's report is refused (pairAnonUid binding).
{
  store.set('signals/sig_2', {
    targetDeviceId: { stringValue: 'dev_V2556' },
    type: { stringValue: 'account_link' },
    status: { stringValue: 'sent' },
    payload: { stringValue: 'CIPHERTEXT' },
  });
  const r = await post(mintIdToken('anon-OTHER'), { deviceId: 'dev_V2556', signalId: 'sig_2', reason: 'decrypt_failed' });
  // v1.23.33 (audit L-76): the old 409/404 split was an existence oracle —
  // a foreign session now gets the SAME 404 pair_not_registered as a
  // missing doc, so probing deviceIds learns nothing.
  check('foreign session -> 404 (same as missing doc)', r.status === 404);
  check('foreign report stamped nothing', store.get('signals/sig_2').status.stringValue === 'sent');
}

// 5. Non-whitelisted reason falls back to 'unknown' (never free text in the doc).
{
  const r = await post(mintIdToken('anon-1'), { deviceId: 'dev_V2556', signalId: 'sig_2', reason: '<script>alert(1)</script>' });
  const b = await r.json();
  check('garbage reason -> unknown code', b.reason === 'unknown');
  check('doc reason sanitized', store.get('signals/sig_2').reason.stringValue === 'link_unknown');
}

// 6. A pending doc that targets ANOTHER device is ignored.
{
  store.set('devices/dev_OTHER', { pairAnonUid: { stringValue: 'anon-1' }, deviceId: { stringValue: 'dev_OTHER' } });
  store.set('signals/sig_3', {
    targetDeviceId: { stringValue: 'dev_OTHER' },
    type: { stringValue: 'account_link' },
    status: { stringValue: 'sent' },
    payload: { stringValue: 'CIPHERTEXT' },
  });
  const r = await post(mintIdToken('anon-1'), { deviceId: 'dev_V2556', signalId: 'sig_3', reason: 'decrypt_failed' });
  const b = await r.json();
  check('cross-target report -> not_applicable', b.success === false && b.error === 'not_applicable');
  check('cross-target doc untouched', store.get('signals/sig_3').status.stringValue === 'sent');
}

globalThis.fetch = realFetch;
console.log(failures === 0 ? '\nALL PAIR-REPORT TESTS PASS' : '\n' + failures + ' FAILURES');
process.exit(failures === 0 ? 0 : 1);
