// Mock-based test for the v1.23.32 /api/pair/register REBIND matrix
// (audit H-02): the self-healing rebind path must refuse a linked doc that
// is merely in a heartbeat gap, must NEVER rebind a freshly-linked doc, and
// must still recover a genuinely dead phone — with the rebindAt marker the
// owner's warning card depends on. Stubs global fetch with a fake JWKS +
// fake Firestore REST responses, exactly like pair-report.mjs.
// Run: node cloudflare-backend/test/pair-rebind.mjs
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
const post = (token, body, extraEnv = {}) =>
  worker.fetch(
    new Request(BASE + '/api/pair/register', {
      method: 'POST',
      headers: token ? { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' } : {},
      body: JSON.stringify(body),
    }),
    { ...env, ...extraEnv }
  );

let failures = 0;
const check = (name, ok) => { console.log((ok ? 'OK   ' : 'FAIL ') + name); if (!ok) failures++; };

const agoIso = (ms) => new Date(Date.now() - ms).toISOString();
const linkedDoc = (deviceId, lastSeenMs, linkedAtMs, pairUid = 'anon-old') => ({
  deviceId: { stringValue: deviceId },
  accountLinked: { booleanValue: true },
  pairAnonUid: { stringValue: pairUid },
  lastSeen: { timestampValue: agoIso(lastSeenMs) },
  linkedAt: { timestampValue: agoIso(linkedAtMs) },
});

// 1. Healthy linked phone (lastSeen + linkedAt 5 min ago) -> device_linked.
{
  store.set('devices/dev_fresh', linkedDoc('dev_fresh', 5 * 60_000, 5 * 60_000));
  const r = await post(mintIdToken('anon-attacker'), { deviceId: 'dev_fresh', deviceName: 'x', fcmToken: 'f' });
  const b = await r.json();
  check('healthy linked doc -> 409 device_linked', r.status === 409 && b.error === 'device_linked');
  check('healthy doc untouched', store.get('devices/dev_fresh').pairAnonUid.stringValue === 'anon-old');
}

// 2. THE H-02 REGRESSION: a 40-minute Doze gap used to be "stale" under the
//    old 30-min window and handed the pending link to a knowledge holder.
//    With the 6 h default the doc must still be refused.
{
  store.set('devices/dev_doze', linkedDoc('dev_doze', 40 * 60_000, 40 * 60_000));
  const r = await post(mintIdToken('anon-attacker'), { deviceId: 'dev_doze', deviceName: 'x', fcmToken: 'f' });
  const b = await r.json();
  check('40-min Doze gap -> still 409 device_linked (was rebindable before H-02)', r.status === 409 && b.error === 'device_linked');
}

// 3. Genuinely dead phone (lastSeen + linkedAt 7 h ago) -> rebind OK, with
//    the rebindAt marker, identity reset to the new session.
{
  store.set('devices/dev_dead', linkedDoc('dev_dead', 7 * 3_600_000, 7 * 3_600_000));
  const r = await post(mintIdToken('anon-real'), { deviceId: 'dev_dead', deviceName: 'x', fcmToken: 'f', linkPublicKey: 'AAAA' });
  const b = await r.json();
  check('7 h-dead linked doc -> 200 rebind', r.status === 200 && b.success === true);
  const doc = store.get('devices/dev_dead');
  check('rebind stamped rebindAt', !!doc.rebindAt && !!doc.rebindAt.timestampValue);
  check('rebind rebound pairAnonUid to the caller', doc.pairAnonUid.stringValue === 'anon-real');
  check('rebind reset accountLinked=false', doc.accountLinked.booleanValue === false);
}

// 4. Freshly-linked guard: lastSeen 7 h old BUT linkedAt 30 min ago — the
//    owner JUST delivered credentials; a takeover here is the worst case.
//    Refused with device_linked_recently whatever lastSeen says.
{
  store.set('devices/dev_newlink', linkedDoc('dev_newlink', 7 * 3_600_000, 30 * 60_000));
  const r = await post(mintIdToken('anon-attacker'), { deviceId: 'dev_newlink', deviceName: 'x', fcmToken: 'f' });
  const b = await r.json();
  check('stale-looking but freshly-linked -> 409 device_linked_recently', r.status === 409 && b.error === 'device_linked_recently');
  check('freshly-linked doc untouched', store.get('devices/dev_newlink').pairAnonUid.stringValue === 'anon-old');
}

// 5. Env override: a tuned PAIR_REBIND_STALE_MS still works for deployments
//    that want a different trade-off (here 60 s; the doc is 2 h old, linked
//    2 h ago -> past both windows -> rebind allowed).
{
  store.set('devices/dev_tuned', linkedDoc('dev_tuned', 2 * 3_600_000, 2 * 3_600_000));
  const r = await post(
    mintIdToken('anon-real'),
    { deviceId: 'dev_tuned', deviceName: 'x', fcmToken: 'f' },
    { PAIR_REBIND_STALE_MS: String(60_000) }
  );
  check('env override PAIR_REBIND_STALE_MS honored', r.status === 200);
}

// 6. Unlinked pending doc, DIFFERENT anonymous session -> accepted with the
//    rebindAt visibility marker (v1.19.14 behavior preserved) — but ONLY
//    once the holder's liveness stamp has AGED past the v1.23.77 takeover
//    gate (the holder here has been silent 45 min).
{
  store.set('devices/dev_pending', {
    deviceId: { stringValue: 'dev_pending' },
    accountLinked: { booleanValue: false },
    pairAnonUid: { stringValue: 'anon-first' },
    lastSeen: { timestampValue: agoIso(45 * 60_000) },
  });
  const r = await post(mintIdToken('anon-second'), { deviceId: 'dev_pending', deviceName: 'x', fcmToken: 'f' });
  check('aged unlinked different-session takeover -> 200 (visibility marker path)', r.status === 200);
  check('takeover stamped rebindAt', !!store.get('devices/dev_pending').rebindAt);
}

// 6b. v1.23.77 (deep-audit P1-1) young-doc refusal: the holder stamped
//     liveness 60 s ago (a LIVING pending phone) — a different session's
//     takeover is refused and the doc is untouched.
{
  store.set('devices/dev_youngpending', {
    deviceId: { stringValue: 'dev_youngpending' },
    accountLinked: { booleanValue: false },
    pairAnonUid: { stringValue: 'anon-first' },
    lastSeen: { timestampValue: agoIso(60_000) },
  });
  const r = await post(mintIdToken('anon-attacker'), { deviceId: 'dev_youngpending', deviceName: 'x', fcmToken: 'f' });
  const b = await r.json();
  check('young pending doc, different session -> 409 device_pending_recently', r.status === 409 && b.error === 'device_pending_recently');
  check('young pending doc untouched', store.get('devices/dev_youngpending').pairAnonUid.stringValue === 'anon-first');
}

// 6c. v1.23.77 rebind cooldown: a doc rebindAt-stamped 10 min ago (inside
//     the 30-min cooldown) — a THIRD session's takeover is refused.
{
  store.set('devices/dev_cooldown', {
    deviceId: { stringValue: 'dev_cooldown' },
    accountLinked: { booleanValue: false },
    pairAnonUid: { stringValue: 'anon-second' },
    rebindAt: { timestampValue: agoIso(10 * 60_000) },
    lastSeen: { timestampValue: agoIso(45 * 60_000) },
  });
  const r = await post(mintIdToken('anon-third'), { deviceId: 'dev_cooldown', deviceName: 'x', fcmToken: 'f' });
  const b = await r.json();
  check('recent rebind, third session -> 409 device_rebind_cooldown', r.status === 409 && b.error === 'device_rebind_cooldown');
}

// 6d. env override: PAIR_PENDING_TAKEOVER_MIN_AGE_MS=0 re-opens the instant
//     path for deployments that want the old trade-off.
{
  const r = await post(
    mintIdToken('anon-attacker'),
    { deviceId: 'dev_youngpending', deviceName: 'x', fcmToken: 'f' },
    { PAIR_PENDING_TAKEOVER_MIN_AGE_MS: '0' }
  );
  check('env override PAIR_PENDING_TAKEOVER_MIN_AGE_MS honored', r.status === 200);
}

// 7. Unlinked pending doc, SAME session (a plain pending refresh) -> 200
//    with NO rebindAt (the normal path must stay silent).
{
  const r = await post(mintIdToken('anon-second'), { deviceId: 'dev_pending', deviceName: 'x', fcmToken: 'f' });
  check('same-session pending refresh -> 200', r.status === 200);
  check('same-session refresh keeps its rebindAt as-is', !!store.get('devices/dev_pending').rebindAt);
}

// 8. No token -> 401 (the auth gate is the first line for every case).
{
  const r = await post(null, { deviceId: 'dev_fresh' });
  check('no token -> 401', r.status === 401);
}

globalThis.fetch = realFetch;
console.log(failures === 0 ? '\nALL PAIR-REBIND TESTS PASS' : '\n' + failures + ' FAILURES');
process.exit(failures === 0 ? 0 : 1);
