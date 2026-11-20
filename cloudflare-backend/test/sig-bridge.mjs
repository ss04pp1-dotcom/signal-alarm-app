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
// v1.23.81: QUOTA SIMULATION — flip this to make every Firestore op answer
// the exact 429 RESOURCE_EXHAUSTED body the production database served on
// 2026-11-20 (proven live with wrangler tail).
let quotaMode = false;
// v1.23.81: records the last runQuery limit (the since-gate's limit-1
// probe must never pay for the full 50-doc page).
let lastQueryLimit = null;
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
  if (u.includes('firestore.googleapis.com') && u.endsWith(':runQuery')) {
    const q = JSON.parse(init.body).structuredQuery;
    lastQueryLimit = q.limit || 50;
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
// v1.23.61 (idea 2): the second kid device — its buckets stay clean so
// the btel tests below run regardless of the DA-2 lane-fill tests above.
store.set('devices/dev_other', {
  deviceId: { stringValue: 'dev_other' },
  deviceName: { stringValue: 'Other Kid Phone' },
  fcmToken: { stringValue: 'other-token' },
  pairAnonUid: { stringValue: 'uid-dev_other' },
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

// 4b. v1.23.83 (the full-resolution photo round): the HD photo ref keys
// land on the kid's own doc (small pointer strings, < 220), and an
// oversized ref is refused with bad_field.
{
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    frontImageRef: 'dev_mine/sig_own/hd-front-r90',
    backImageRef: 'dev_mine/sig_own/hd-back-r0',
  });
  const doc = store.get('signals/sig_own');
  check(
    'HD photo ref keys land',
    res.status === 200 &&
      doc.frontImageRef.stringValue === 'dev_mine/sig_own/hd-front-r90' &&
      doc.backImageRef.stringValue === 'dev_mine/sig_own/hd-back-r0',
    `res=${res.status}`
  );
  const r2 = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    frontImageRef: 'x'.repeat(220),
  });
  check(
    'oversized HD ref (>= 220) refused with 400',
    r2.status === 400,
    `res=${r2.status}`
  );
  const r3 = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    backImageRef: '',
  });
  check(
    'empty HD ref refused with 400',
    r3.status === 400,
    `res=${r3.status}`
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

// ============ v1.23.60 (RT-E): deliveredAt marker + SS-1 guard =============

// 15. pure delivered ack on a LIVE doc: status flips + deliveredAt SERVER-stamped
{
  const own = store.get('signals/sig_own');
  own.status = { stringValue: 'pushed' };
  delete own.deliveredAt;
  const t0 = Date.now();
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    status: 'delivered',
    deliveredAt: true,
  });
  const doc = store.get('signals/sig_own');
  const stamped = doc.deliveredAt ? Date.parse(doc.deliveredAt.timestampValue) : NaN;
  check(
    'pure delivered ack: status flips + deliveredAt server-stamped',
    res.status === 200 && doc.status.stringValue === 'delivered' &&
      Number.isFinite(stamped) && stamped >= t0 - 2000 && stamped <= Date.now() + 2000,
    `res=${res.status} deliveredAt=${doc.deliveredAt && doc.deliveredAt.timestampValue}`
  );
}

// 16. pure delivered ack on a TERMINAL doc: idempotent no-op, nothing written
{
  const own = store.get('signals/sig_own');
  own.status = { stringValue: 'failed' };
  own.failReason = { stringValue: 'screenshot_upload_timeout' };
  const before = JSON.stringify(own);
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    status: 'delivered',
    deliveredAt: true,
  });
  const body = await res.json();
  check(
    'pure delivered ack on terminal doc: already_terminal, doc unchanged',
    res.status === 200 && body.note === 'already_terminal' &&
      JSON.stringify(store.get('signals/sig_own')) === before,
    `res=${res.status} body=${JSON.stringify(body)}`
  );
}

// 17. a payload-carrying delivered write on a terminal doc still LANDS —
//     the command's RESULT must survive whatever a racing marker said.
{
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    screenshotBase64: 'enc3:late-result',
    status: 'delivered',
  });
  const doc = store.get('signals/sig_own');
  check(
    'payload + delivered on terminal doc: blind-write semantics kept',
    res.status === 200 && doc.screenshotBase64.stringValue === 'enc3:late-result',
    `res=${res.status}`
  );
}

// 18. deliveredAt as a NON-true value never lands (no forged timestamps)
{
  const own = store.get('signals/sig_own');
  own.status = { stringValue: 'pushed' };
  delete own.deliveredAt;
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    status: 'delivered',
    deliveredAt: '2020-01-01T00:00:00.000Z',
  });
  const doc = store.get('signals/sig_own');
  check(
    'deliveredAt string value ignored — never written',
    res.status === 200 && doc.status.stringValue === 'delivered' && !('deliveredAt' in doc),
    `res=${res.status}`
  );
}

// 19. a deliveredAt-ONLY write (no fields) is legal: the ack marker alone
{
  const own = store.get('signals/sig_own');
  own.status = { stringValue: 'pushed' };
  const res = await post('/api/sig-bridge/write', kidToken('dev_mine'), {
    signalId: 'sig_own',
    deliveredAt: true,
  });
  const doc = store.get('signals/sig_own');
  check(
    'deliveredAt-only write stamps the marker (no fields needed)',
    res.status === 200 && !!doc.deliveredAt && doc.status.stringValue === 'pushed',
    `res=${res.status}`
  );
}

// ============ v1.23.60 (RT-E): dev-bridge locEnc lane ======================

// 20. locEnc: the sealed location envelope lands + locationUpdatedAt server-stamped
{
  const t0 = Date.now();
  const res = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
    locEnc: 'enc3:cGF0LGF0LGNn',
  });
  const doc = store.get('devices/dev_mine');
  const stamped = doc.locationUpdatedAt ? Date.parse(doc.locationUpdatedAt.timestampValue) : NaN;
  check(
    'locEnc lands + locationUpdatedAt server-stamped',
    res.status === 200 && doc.locEnc.stringValue === 'enc3:cGF0LGF0LGNn' &&
      Number.isFinite(stamped) && stamped >= t0 - 2000 && stamped <= Date.now() + 2000,
    `res=${res.status}`
  );
}

// 21. locEnc shape gates: non-string / oversize / empty -> 400
{
  const r1 = await post('/api/dev-bridge/write', kidToken('dev_mine'), { locEnc: 123 });
  const r2 = await post('/api/dev-bridge/write', kidToken('dev_mine'), { locEnc: 'x'.repeat(2048) });
  const r3 = await post('/api/dev-bridge/write', kidToken('dev_mine'), { locEnc: '' });
  check(
    'bad locEnc shapes -> 400',
    r1.status === 400 && r2.status === 400 && r3.status === 400,
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

// 22. locEnc rides its OWN rate bucket — a locEnc-carrying call with a
//     spent locEnc budget must still not block the heartbeat lane's
//     fields on a SEPARATE call (and vice versa the heartbeat writes
//     never consume the locEnc budget). Structural check here (the
//     shared limiter itself is covered by the route suite): a plain
//     presence write after many locEnc writes still succeeds.
{
  let ok = true;
  for (let i = 0; i < 10; i++) {
    const r = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
      locEnc: 'enc3:filler-' + i,
    });
    if (r.status !== 200) ok = false;
  }
  const rHeart = await post('/api/dev-bridge/write', kidToken('dev_mine'), { batt: 61 });
  check(
    'locEnc lane + heartbeat lane coexist',
    ok && rHeart.status === 200,
    `fills=${ok} heartbeat=${rHeart.status}`
  );
}

// ============ v1.23.61 (audit DA-2): lane-based metering pins ============

// 23. THE DISCRIMINATING PAIR: with the SHARED heartbeat bucket filled to
//     its exact 30/5-min cap, (a) one more heartbeat call 429s, while
//     (b) a locEnc call STILL succeeds — under the old double-metering
//     the locEnc call consumed the shared bucket FIRST, so a moving
//     tracker (10 s cadence = 30/5 min exactly) starved the heartbeat
//     lane into the "deeply asleep" lie.
{
  // Fill the shared bucket: prior heartbeat-lane calls for dev_mine in
  // this process were few (each 200/400 answer consumed one); add calls
  // until one 429s, then prove the loc lane is still open.
  let heartBlocked = false;
  for (let i = 0; i < 40 && !heartBlocked; i++) {
    const r = await post('/api/dev-bridge/write', kidToken('dev_mine'), { batt: 62 });
    if (r.status === 429) heartBlocked = true;
  }
  const rLoc = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
    locEnc: 'enc3:tracker-point',
  });
  check(
    'shared bucket full -> heartbeat 429 but locEnc lane still 200 (DA-2)',
    heartBlocked && rLoc.status === 200,
    `heartBlocked=${heartBlocked} loc=${rLoc.status}`
  );
}

// 24. the loc lane has its OWN cap: fill it, then a locEnc call 429s
//     while... the shared lane is already full from 23, so only the loc
//     verdict is asserted here.
{
  let locBlocked = false;
  for (let i = 0; i < 80 && !locBlocked; i++) {
    const r = await post('/api/dev-bridge/write', kidToken('dev_mine'), {
      locEnc: 'enc3:fill-' + i,
    });
    if (r.status === 429) locBlocked = true;
  }
  check(
    'locEnc lane fills to its own 60/5-min cap (independent budget)',
    locBlocked,
    'loc lane never blocked in 80 calls'
  );
}

// 25. v1.23.61 (idea 2): the btel telemetry string lands on the device doc
{
  const res = await post('/api/dev-bridge/write', kidToken('dev_other'), {
    btel: '3,12,1731717171000,1',
  });
  const doc = store.get('devices/dev_other');
  check(
    'btel telemetry lands on the device doc',
    res.status === 200 && doc && doc.btel.stringValue === '3,12,1731717171000,1',
    `res=${res.status}`
  );
}

// 26. btel shape gates: oversize -> 400; a btel-ONLY write is legal
{
  const r1 = await post('/api/dev-bridge/write', kidToken('dev_other'), {
    btel: 'x'.repeat(64),
  });
  const r2 = await post('/api/dev-bridge/write', kidToken('dev_other'), {
    btel: '0,0,0,0',
  });
  check(
    'btel oversize -> 400 + btel-only write legal',
    r1.status === 400 && r2.status === 200,
    `${r1.status}/${r2.status}`
  );
}


// ============ v1.23.78: the write/poll bucket split ==========================
// (the "full network but the relay refused the photo upload" field round:
// writes and pending polls used to SHARE one 60/5-min bucket — a
// bridge-resident kid's ~20 polls / 5 min starved its own photo-ladder
// result writes into 429 and the owner saw "the relay refused the
// upload" on a perfect network)

// fixtures: a third kid device whose sig-bridge buckets start clean.
store.set('devices/dev_split', {
  deviceId: { stringValue: 'dev_split' },
  deviceName: { stringValue: 'Split Test Phone' },
  fcmToken: { stringValue: 'split-token' },
  pairAnonUid: { stringValue: 'uid-dev_split' },
  accountLinked: { booleanValue: true },
  lastSeen: { timestampValue: '2026-11-13T03:00:00.000Z' },
});
store.set('signals/sig_split', {
  targetDeviceId: { stringValue: 'dev_split' },
  type: { stringValue: 'screenshot' },
  title: { stringValue: 'Screenshot' },
  message: { stringValue: '' },
  senderName: { stringValue: 'Owner' },
  createdAt: { timestampValue: '2026-11-13T04:00:00.000Z' },
  status: { stringValue: 'pushed' },
});

// 27. THE DISCRIMINATING PAIR: with the PENDING bucket filled to its cap,
//     (a) one more poll 429s, while (b) a result WRITE for the SAME did
//     still succeeds — under the old shared bucket the polls would have
//     starved the write lane (the exact field shape).
{
  let pollBlocked = false;
  let polls = 0;
  for (let i = 0; i < 70 && !pollBlocked; i++) {
    const r = await post('/api/sig-bridge/pending', kidToken('dev_split'), { deviceId: 'dev_split' });
    polls++;
    if (r.status === 429) pollBlocked = true;
  }
  const rWrite = await post('/api/sig-bridge/write', kidToken('dev_split'), {
    signalId: 'sig_split',
    status: 'delivered',
  });
  check(
    'pending bucket full -> poll 429 but result write still 200 (v1.23.78 split)',
    pollBlocked && rWrite.status === 200,
    `pollBlocked=${pollBlocked} polls=${polls} write=${rWrite.status}`
  );
}

// 28. the WRITE lane has its OWN cap: fill it, then a write 429s (the
//     lane still meters abuse — the split doubled headroom, not openness).
{
  let writeBlocked = false;
  for (let i = 0; i < 100 && !writeBlocked; i++) {
    const r = await post('/api/sig-bridge/write', kidToken('dev_split'), {
      signalId: 'sig_split',
      status: 'delivered',
    });
    if (r.status === 429) writeBlocked = true;
  }
  check(
    'write lane fills to its own 90/5-min cap',
    writeBlocked,
    'write lane never blocked in 100 calls'
  );
}

// 29. route isolation sanity: with both sig-bridge lanes for dev_split
//     full, the device heartbeat lane (dev-bridge) still answers.
{
  const rHeart = await post('/api/dev-bridge/write', kidToken('dev_split'), { batt: 88 });
  check(
    'dev-bridge lane unaffected by full sig-bridge lanes',
    rHeart.status === 200,
    `heart=${rHeart.status}`
  );
}

// ============ v1.23.81 — the quota round ====================================
// The 2026-11-20 field disease, proven live with wrangler tail: the free
// plan's daily READ quota died and EVERY Firestore op answered 429 — the
// photo/screenshot uploads were dying INSIDE the write handler's fsGetDoc
// while the app told the owner "the relay's storage write failed". These
// tests pin both halves of the cure: the honest quota_exhausted verdict and
// the since-gated cheap poll.

store.set('devices/dev_quota', {
  deviceId: { stringValue: 'dev_quota' },
  deviceName: { stringValue: 'Quota Test Phone' },
  fcmToken: { stringValue: 'quota-token' },
  pairAnonUid: { stringValue: 'uid-dev_quota' },
  accountLinked: { booleanValue: true },
  lastSeen: { timestampValue: '2026-11-20T03:00:00.000Z' },
});
const T_OLD = Date.parse('2026-11-20T03:00:00.000Z');
const T_NEW = Date.parse('2026-11-20T04:00:00.000Z');
store.set('signals/sig_q_old', {
  targetDeviceId: { stringValue: 'dev_quota' },
  type: { stringValue: 'screenshot' },
  title: { stringValue: 'Old' },
  message: { stringValue: '' },
  senderName: { stringValue: 'Owner' },
  createdAt: { timestampValue: '2026-11-20T03:00:00.000Z' },
  status: { stringValue: 'pushed' },
});
store.set('signals/sig_q_new', {
  targetDeviceId: { stringValue: 'dev_quota' },
  type: { stringValue: 'snapshot' },
  title: { stringValue: 'New' },
  message: { stringValue: '' },
  senderName: { stringValue: 'Owner' },
  createdAt: { timestampValue: '2026-11-20T04:00:00.000Z' },
  status: { stringValue: 'sent' },
});

// 30. THE SINCE-GATE IDLE PROBE: a poll whose watermark already covers the
//     newest doc answers EMPTY after a LIMIT-1 query (1 read, not 50) and
//     still advances the caller's watermark via newestAt.
{
  lastQueryLimit = null;
  const r = await post('/api/sig-bridge/pending', kidToken('dev_quota'), {
    deviceId: 'dev_quota',
    since: T_NEW,
  });
  const b = await r.json();
  check(
    'since >= newest -> empty answer at a limit-1 probe + newestAt',
    r.status === 200 &&
      Array.isArray(b.signals) && b.signals.length === 0 &&
      b.newestAt === T_NEW &&
      lastQueryLimit === 1,
    `status=${r.status} n=${b.signals && b.signals.length} newestAt=${b.newestAt} limit=${lastQueryLimit}`
  );
}

// 31. THE SINCE-GATE CATCHES A NEW DOC: a watermark older than the newest
//     doc runs the FULL pull (limit 50) and returns the new command.
{
  lastQueryLimit = null;
  const r = await post('/api/sig-bridge/pending', kidToken('dev_quota'), {
    deviceId: 'dev_quota',
    since: T_OLD,
  });
  const b = await r.json();
  const ids = (b.signals || []).map((s) => s.signalId);
  check(
    'since < newest -> full pull returns the new doc',
    r.status === 200 &&
      ids.includes('sig_q_new') &&
      ids.includes('sig_q_old') &&
      b.newestAt === T_NEW &&
      lastQueryLimit === 50,
    `status=${r.status} ids=${ids.join(',')} newestAt=${b.newestAt} limit=${lastQueryLimit}`
  );
}

// 32. BACKWARD COMPAT: no since (the old app) keeps the exact old behavior
//     — a full pull every time.
{
  lastQueryLimit = null;
  const r = await post('/api/sig-bridge/pending', kidToken('dev_quota'), {
    deviceId: 'dev_quota',
  });
  const b = await r.json();
  check(
    'no since -> unchanged full pull (old app compatibility)',
    r.status === 200 && (b.signals || []).length === 2 && lastQueryLimit === 50,
    `status=${r.status} n=${b.signals && b.signals.length} limit=${lastQueryLimit}`
  );
}

// 33. THE HONEST QUOTA VERDICT: with Firestore answering the exact 429 the
//     production database served, BOTH the pending poll and the RESULT
//     WRITE (the photo/screenshot lane — the write dies inside its
//     read-first step) answer 429 quota_exhausted, never a generic
//     internal_error 500.
{
  quotaMode = true;
  const rPoll = await post('/api/sig-bridge/pending', kidToken('dev_quota'), {
    deviceId: 'dev_quota',
    since: T_NEW,
  });
  const bPoll = await rPoll.json();
  const rWrite = await post('/api/sig-bridge/write', kidToken('dev_quota'), {
    signalId: 'sig_q_new',
    screenshotBase64: 'enc3:AAECAwQFBgcICQ==',
    status: 'delivered',
  });
  const bWrite = await rWrite.json();
  quotaMode = false;
  check(
    'Firestore 429 -> honest 429 quota_exhausted on poll AND write',
    rPoll.status === 429 && bPoll.error === 'quota_exhausted' &&
      rWrite.status === 429 && bWrite.error === 'quota_exhausted',
    `poll=${rPoll.status}/${bPoll.error} write=${rWrite.status}/${bWrite.error}`
  );
}

// 34-39. v1.23.82 (the D1 round): the pending poll's D1-PRIMARY path. With
// SIGNAL_DB bound, the poll reads the D1 inbox (quota-free) and NEVER
// touches Firestore; the since-gate probe + full pull keep their exact
// semantics; the write lane mirrors its status meta into the D1 row; and a
// D1 outage falls back to the unchanged Firestore path.

// The D1 double (in-memory, the exact statement shapes the worker issues).
import { makeFakeD1 } from './helpers/d1.mjs';

const postD1 = (path, token, body, d1) =>
  worker.fetch(
    new Request(BASE + path, {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    }),
    { SERVICE_ACCOUNT: JSON.stringify(SA), OWNER_EMAIL: 'owner@example.com', SIGNAL_DB: d1 }
  );

// Seed a fresh D1 inbox for dev_d1: one old pushed row + one new sent row.
const mkD1Inbox = () => {
  const { d1, tables } = makeFakeD1();
  d1.prepare('INSERT OR IGNORE INTO signals (signalId, targetDeviceId, type, title, message, senderName, status, createdAt, updatedAt, expiresAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)')
    .bind('sig_d1_old', 'dev_d1', 'screenshot', 'Old', '', 'Owner', 'pushed', T_OLD, T_OLD, T_OLD + 86400000).run();
  d1.prepare('INSERT OR IGNORE INTO signals (signalId, targetDeviceId, type, title, message, senderName, status, createdAt, updatedAt, expiresAt) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)')
    .bind('sig_d1_new', 'dev_d1', 'snapshot', 'New', '', 'Owner', 'sent', T_NEW, T_NEW, T_NEW + 86400000).run();
  return { d1, tables };
};

// 34. D1 idle probe: watermark covers the newest row -> EMPTY answer, no
//     Firestore query issued at all (lastQueryLimit stays null).
{
  const { d1 } = mkD1Inbox();
  lastQueryLimit = 'unset';
  const r = await postD1('/api/sig-bridge/pending', kidToken('dev_d1'), {
    deviceId: 'dev_d1',
    since: T_NEW,
  }, d1);
  const b = await r.json();
  check(
    'D1: since >= newest -> empty answer, ZERO Firestore queries',
    r.status === 200 && b.signals.length === 0 && b.newestAt === T_NEW &&
      lastQueryLimit === 'unset',
    `status=${r.status} n=${b.signals.length} newestAt=${b.newestAt} fsQuery=${lastQueryLimit}`
  );
}

// 35. D1 catch-up: older watermark -> the full page returns the rows with
//     the EXACT response shape the Firestore lane produces (ISO createdAt).
{
  const { d1 } = mkD1Inbox();
  lastQueryLimit = 'unset';
  const r = await postD1('/api/sig-bridge/pending', kidToken('dev_d1'), {
    deviceId: 'dev_d1',
    since: T_OLD,
  }, d1);
  const b = await r.json();
  const ids = (b.signals || []).map((s) => s.signalId);
  check(
    'D1: since < newest -> full page, ISO createdAt, no Firestore',
    r.status === 200 && ids.includes('sig_d1_new') && ids.includes('sig_d1_old') &&
      b.newestAt === T_NEW &&
      b.signals.find((s) => s.signalId === 'sig_d1_new').type === 'snapshot' &&
      lastQueryLimit === 'unset',
    `status=${r.status} ids=${ids.join(',')} newestAt=${b.newestAt} fsQuery=${lastQueryLimit}`
  );
}

// 36. D1 no-since: the old app's full pull works against the inbox too.
{
  const { d1 } = mkD1Inbox();
  const r = await postD1('/api/sig-bridge/pending', kidToken('dev_d1'), {
    deviceId: 'dev_d1',
  }, d1);
  const b = await r.json();
  check(
    'D1: no since -> full pull (old app compatibility)',
    r.status === 200 && (b.signals || []).length === 2 && b.newestAt === T_NEW,
    `status=${r.status} n=${b.signals && b.signals.length}`
  );
}

// 37. The write lane mirrors status meta into the D1 row (Firestore doc
//     AND the inbox row both say delivered).
{
  store.set('signals/sig_d1_new', {
    targetDeviceId: { stringValue: 'dev_d1' },
    type: { stringValue: 'snapshot' },
    title: { stringValue: 'New' },
    message: { stringValue: '' },
    senderName: { stringValue: 'Owner' },
    createdAt: { timestampValue: '2026-11-20T04:00:00.000Z' },
    status: { stringValue: 'sent' },
  });
  const { d1, tables } = mkD1Inbox();
  const r = await postD1('/api/sig-bridge/write', kidToken('dev_d1'), {
    signalId: 'sig_d1_new',
    status: 'delivered',
    deliveredAt: true,
  }, d1);
  const row = tables.signals.get('sig_d1_new');
  const doc = store.get('signals/sig_d1_new');
  check(
    'write lane: Firestore patch AND D1 status mirror both land',
    r.status === 200 && doc.status.stringValue === 'delivered' &&
      row.status === 'delivered' && Number(row.deliveredAt) > 0,
    `res=${r.status} fs=${doc.status && doc.status.stringValue} d1=${row.status}`
  );
}

// 38. D1 outage (prepare throws) -> the poll falls back to the unchanged
//     Firestore path and still serves.
{
  const { d1 } = mkD1Inbox();
  const broken = {
    prepare() { throw new Error('D1 is down'); },
  };
  store.set('signals/sig_d1_new', {
    targetDeviceId: { stringValue: 'dev_d1' },
    type: { stringValue: 'snapshot' },
    title: { stringValue: 'New' },
    message: { stringValue: '' },
    senderName: { stringValue: 'Owner' },
    createdAt: { timestampValue: '2026-11-20T04:00:00.000Z' },
    status: { stringValue: 'sent' },
  });
  lastQueryLimit = null;
  const r = await postD1('/api/sig-bridge/pending', kidToken('dev_d1'), {
    deviceId: 'dev_d1',
  }, broken);
  const b = await r.json();
  const ids = (b.signals || []).map((s) => s.signalId);
  check(
    'D1 outage -> Firestore fallback serves the poll',
    r.status === 200 && ids.includes('sig_d1_new') && lastQueryLimit === 50,
    `status=${r.status} ids=${ids.join(',')} fsQuery=${lastQueryLimit}`
  );
}

// 39. Quota-dead Firestore + healthy D1: the pending poll — the lane that
//     died all day on 2026-11-20 — keeps serving from the inbox.
{
  const { d1 } = mkD1Inbox();
  quotaMode = true;
  const r = await postD1('/api/sig-bridge/pending', kidToken('dev_d1'), {
    deviceId: 'dev_d1',
    since: T_OLD,
  }, d1);
  const b = await r.json();
  quotaMode = false;
  check(
    'Firestore 429 + D1 alive -> the poll STILL serves',
    r.status === 200 && (b.signals || []).some((s) => s.signalId === 'sig_d1_new'),
    `status=${r.status} n=${b.signals && b.signals.length}`
  );
}

console.log(failures === 0 ? '\nALL SIG-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
