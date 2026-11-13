// Mock-based test for the v1.23.59 (RT-D) signals + presence lanes:
// /api/sig-bridge/write + /api/sig-bridge/pending + /api/dev-bridge/write.
//
// Proves: the did binding (a kid writes/reads ONLY its own command docs),
// the same-shape 404 (no registration oracle), the mediaFieldsBounded caps
// mirrored server-side, owner-owned fields (targetDeviceId / senderUid /
// type / deliveredAt) can never be smuggled through the write schema, the
// pending poll returns ONLY dispatch-relevant fields (never payloads), and
// the dev-bridge refreshes ONLY liveness fields with server-stamped
// lastSeen (identity/pairing/push fields are not in the schema at all).
// Stubs global fetch with a fake JWKS + in-memory Firestore, exactly like
// rt-bridge.mjs.
// Run: node cloudflare-backend/test/sig-bridge.mjs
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

// --- in-memory Firestore (REST-wrapped values, like the real REST API)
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
  if (u.includes('firestore.googleapis.com') && u.endsWith(':runQuery')) {
    const q = JSON.parse(init.body).structuredQuery;
    // Naive but faithful: equality on targetDeviceId, orderBy createdAt
    // DESC, limit — the exact query the handler builds.
    const eq = q.where.compositeFilter.filters[0].fieldFilter;
    const did = eq.value.stringValue;
    const rows = [];
    for (const [path, fields] of store.entries()) {
      if (!path.startsWith('signals/')) continue;
      if ((fields.targetDeviceId || {}).stringValue !== did) continue;
      rows.push({ id: path.split('/')[1], fields, createdAt: fields.createdAt });
    }
    rows.sort((a, b) => String((b.createdAt || {}).timestampValue || '').localeCompare(
      String((a.createdAt || {}).timestampValue || '')));
    const limited = rows.slice(0, q.limit || 50);
    return mkJson(limited.map((r) => ({
      document: {
        name: `projects/mock-project/databases/(default)/documents/signals/${r.id}`,
        fields: r.fields,
      },
    })));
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

// --- fixtures: the kid's own command doc + a foreign one + the device doc.
store.set('signals/sig_own', {
  targetDeviceId: { stringValue: 'dev_mine' },
  type: { stringValue: 'screenshot' },
  title: { stringValue: 'Screenshot' },
  message: { stringValue: '' },
  senderName: { stringValue: 'Owner' },
  createdAt: { timestampValue: '2026-11-13T04:00:00.000Z' },
  status: { stringValue: 'pushed' },
});
store.set('signals/sig_foreign', {
  targetDeviceId: { stringValue: 'dev_SOMEONE_ELSE' },
  type: { stringValue: 'screenshot' },
  createdAt: { timestampValue: '2026-11-13T04:00:01.000Z' },
  status: { stringValue: 'sent' },
});
store.set('devices/dev_mine', {
  deviceId: { stringValue: 'dev_mine' },
  deviceName: { stringValue: 'Kid Phone' },
  fcmToken: { stringValue: 'real-token' },
  pairAnonUid: { stringValue: 'uid-dev_mine' },
  accountLinked: { booleanValue: true },
  lastSeen: { timestampValue: '2026-11-13T03:00:00.000Z' },
});

// ============ /api/sig-bridge/write =========================================

// 1. no token -> 401; non-kid -> 403; GET -> 405
{
  const r1 = await post('/api/sig-bridge/write', null, { signalId: 'sig_own' });
  const r2 = await post('/api/sig-bridge/write', plainToken(), { signalId: 'sig_own' });
  const r3 = await worker.fetch(new Request(BASE + '/api/sig-bridge/write', { method: 'GET' }), env);
  check(
    'write auth gates (401/403/405)',
    r1.status === 401 && r2.status === 403 && r3.status === 405,
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

// 2. screenshot result + delivered status lands on the kid's own doc
{
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    screenshotBase64: 'enc3:AAECAwQFBgcICQ==',
    status: 'delivered',
  });
  const doc = store.get('signals/sig_own');
  check(
    'screenshot + delivered lands',
    res.status === 200 &&
      doc.screenshotBase64.stringValue === 'enc3:AAECAwQFBgcICQ==' &&
      doc.status.stringValue === 'delivered',
    `res=${res.status}`
  );
}

// 3. honest failure (status + failReason) lands
{
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    status: 'failed',
    failReason: 'screenshot_upload_timeout',
  });
  const doc = store.get('signals/sig_own');
  check(
    'failed + failReason lands',
    res.status === 200 &&
      doc.status.stringValue === 'failed' &&
      doc.failReason.stringValue === 'screenshot_upload_timeout',
    `res=${res.status}`
  );
}

// 4. photo set completion marker (true) + per-lens errors land
{
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    photoSetComplete: true,
    frontPhotoError: 'front_upload_failed',
  });
  const doc = store.get('signals/sig_own');
  check(
    'photoSetComplete(true) + frontPhotoError land',
    res.status === 200 &&
      doc.photoSetComplete.booleanValue === true &&
      doc.frontPhotoError.stringValue === 'front_upload_failed',
    `res=${res.status}`
  );
}

// 5. photoSetComplete:false refused; oversize failReason refused
{
  const r1 = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    photoSetComplete: false,
  });
  const r2 = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    failReason: 'x'.repeat(64),
  });
  check(
    'photoSetComplete:false -> 400 + oversize failReason -> 400',
    r1.status === 400 && r2.status === 400,
    `${r1.status}/${r2.status}`
  );
}

// 6. owner-owned fields smuggled alongside honest ones are IGNORED
{
  const before = JSON.stringify({
    target: store.get('signals/sig_own').targetDeviceId,
    type: store.get('signals/sig_own').type,
  });
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    status: 'delivered',
    targetDeviceId: 'dev_SOMEONE_ELSE',
    senderUid: 'forged-uid',
    type: 'alarm',
    deliveredAt: '2020-01-01T00:00:00.000Z',
    screenshotBase64: 'enc3:again',
  });
  const doc = store.get('signals/sig_own');
  check(
    'owner-owned fields never written through the bridge',
    res.status === 200 &&
      doc.targetDeviceId.stringValue === 'dev_mine' &&
      doc.type.stringValue === 'screenshot' &&
      !('senderUid' in doc) && !('deliveredAt' in doc) &&
      doc.screenshotBase64.stringValue === 'enc3:again' &&
      before === JSON.stringify({ target: doc.targetDeviceId, type: doc.type }),
    `res=${res.status} target=${doc.targetDeviceId.stringValue}`
  );
}

// 7. foreign / missing signal -> same-shape 404, nothing written
{
  const beforeForeign = JSON.stringify(store.get('signals/sig_foreign'));
  const rA = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_foreign',
    screenshotBase64: 'enc3:intrusion',
  });
  const rB = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_missing',
    screenshotBase64: 'enc3:x',
  });
  const a = await rA.json();
  const b = await rB.json();
  check(
    'foreign 404 == missing 404 (same body) + nothing written',
    rA.status === 404 && rB.status === 404 && JSON.stringify(a) === JSON.stringify(b) &&
      JSON.stringify(store.get('signals/sig_foreign')) === beforeForeign,
    `foreign=${rA.status} missing=${rB.status}`
  );
}

// 8. bad signalId shape / empty write -> 400
{
  const r1 = await post('/api/sig-bridge/write', kidToken('dev_mine'), { signalId: '../etc' });
  const r2 = await post('/api/sig-bridge/write', kidToken('dev_mine'), { signalId: 'sig_own' });
  check('bad shape / empty -> 400', r1.status === 400 && r2.status === 400, `${r1.status}/${r2.status}`);
}

// ============ /api/sig-bridge/pending =======================================

// 9. pending poll: returns ONLY the kid's own signals, dispatch fields only
{
  const res = await post('/api/sig-bridge/pending', kidToken('dev_mine'), { deviceId: 'dev_mine' });
  const body = await res.json();
  const own = body.signals.find((s) => s.signalId === 'sig_own');
  const foreign = body.signals.find((s) => s.signalId === 'sig_foreign');
  check(
    'pending returns own signals with dispatch fields only',
    res.status === 200 && body.ok === true && !!own && !foreign &&
      own.type === 'screenshot' && own.status === 'delivered' &&
      own.senderName === 'Owner' && own.createdAt === '2026-11-13T04:00:00.000Z' &&
      !('screenshotBase64' in own) && !('targetDeviceId' in own),
    JSON.stringify(body).slice(0, 160)
  );
}

// 10. pending: body deviceId mismatch -> 403
{
  const res = await post('/api/sig-bridge/pending', kidToken('dev_mine'), { deviceId: 'dev_SOMEONE_ELSE' });
  check('pending deviceId mismatch -> 403', res.status === 403, 'got ' + res.status);
}

// ============ /api/dev-bridge/write =========================================

// 11. presence refresh: lastSeen server-stamped + liveness fields land
{
  const res = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
    appVersion: '1.23.59',
    net: 'mobile',
    wifi: '',
    batt: 84,
    chg: false,
    perm: { a11y: true, notif: true },
  });
  const doc = store.get('devices/dev_mine');
  check(
    'presence refresh lands (server-stamped lastSeen)',
    res.status === 200 &&
      doc.appVersion.stringValue === '1.23.59' &&
      doc.net.stringValue === 'mobile' &&
      doc.batt.integerValue === '84' &&
      doc.chg.booleanValue === false &&
      doc.perm.mapValue.fields.a11y.booleanValue === true &&
      Date.parse(doc.lastSeen.timestampValue) > Date.parse('2026-11-13T03:00:00.000Z'),
    `res=${res.status} lastSeen=${doc.lastSeen.timestampValue}`
  );
}

// 12. presence: identity/pairing/push fields are NOT in the schema
{
  const before = JSON.stringify({
    fcm: store.get('devices/dev_mine').fcmToken,
    linked: store.get('devices/dev_mine').accountLinked,
    pair: store.get('devices/dev_mine').pairAnonUid,
    name: store.get('devices/dev_mine').deviceName,
  });
  const res = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
    appVersion: '1.23.59',
    fcmToken: 'FORGED-TOKEN',
    deviceName: 'FORGED-NAME',
    ownerUid: 'forged-uid',
    appType: 'full',
    accountLinked: false,
    pairAnonUid: 'forged-pair',
    linkPublicKey: 'FORGED-KEY',
  });
  const doc = store.get('devices/dev_mine');
  check(
    'identity/pairing/push fields never written through the bridge',
    res.status === 200 &&
      before === JSON.stringify({
        fcm: doc.fcmToken,
        linked: doc.accountLinked,
        pair: doc.pairAnonUid,
        name: doc.deviceName,
      }),
    `res=${res.status}`
  );
}

// 13. presence: missing device doc -> 404 (the pairing channel owns creation)
{
  const res = await post('/api/dev-bridge/write', kidToken('dev_nobody'), { batt: 50 });
  check('missing device -> 404', res.status === 404, 'got ' + res.status);
}

// 14. presence: bad batt / bad perm / nothing-to-write -> 400
{
  const r1 = await post('/api/dev-bridge/write', kidToken('dev_mine'), { batt: 101 });
  const r2 = await post('/api/dev-bridge/write', kidToken('dev_mine'), { perm: { ok: 'yes' } });
  const r3 = await post('/api/dev-bridge/write', kidToken('dev_mine'), {});
  check(
    'bad shapes -> 400',
    r1.status === 400 && r2.status === 400 && r3.status === 400,
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

console.log(failures === 0 ? '\nALL SIG-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
