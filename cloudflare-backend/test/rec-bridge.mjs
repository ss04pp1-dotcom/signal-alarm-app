// Mock-based test for the v1.23.55 RECORDINGS UPLOAD BRIDGE:
// /api/rec-bridge/write (op=chunk | meta | state).
//
// Proves: the kid-only role gate, the did-stamping from the TOKEN (a kid
// can never write another device's docs — a forged did in the body is
// ignored), the recMetaForKid()/recChunkForKid() caps (data < 900k, dir
// whitelist, number/name/format/src bounds, durSec/bytes/chunkCount
// ranges), the meta's pinned status:'ready', the own-device-doc-only
// state patch (identity fields untouched), and the same-shape 404 for a
// missing device doc. Stubs global fetch with a fake JWKS + in-memory
// Firestore, exactly like rt-bridge.mjs.
// Run: node cloudflare-backend/test/rec-bridge.mjs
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
  // v1.23.57 (full audit B-1): the CREATE-ONLY commit — honors
  // currentDocument{exists:false} exactly like the real Firestore.
  if (u.includes('firestore.googleapis.com') && u.endsWith(':commit')) {
    const body = JSON.parse(init.body);
    const w = body.writes && body.writes[0];
    if (!w || !w.update || !w.update.name) return mkJson({ error: { message: 'bad commit' } }, 400);
    const path = w.update.name.split('/documents/')[1];
    const createOnly = w.currentDocument && w.currentDocument.exists === false;
    if (createOnly && store.has(path)) {
      return new Response(JSON.stringify([{ error: { code: 409, message: 'ALREADY_EXISTS' } }]), {
        status: 409,
        headers: { 'Content-Type': 'application/json' },
      });
    }
    store.set(path, w.update.fields || {});
    return mkJson([{ commit: { writeResults: [{}] } }]);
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

// --- the kid's own device doc (the state op patches THIS; identity fields
// must survive untouched) and someone else's (never reachable).
store.set('devices/dev_mine', {
  deviceId: { stringValue: 'dev_mine' },
  fcmToken: { stringValue: 'tok' },
  deviceName: { stringValue: 'Kid Phone' },
  ownerUid: { stringValue: 'owner-uid' },
  callRecPending: { integerValue: '2' },
});
store.set('devices/dev_OTHER', {
  deviceId: { stringValue: 'dev_OTHER' },
  fcmToken: { stringValue: 'tok2' },
  deviceName: { stringValue: 'Someone Else' },
});

// 1. GET -> 405
{
  const res = await worker.fetch(new Request(BASE + '/api/rec-bridge/write', { method: 'GET' }), env);
  check('GET returns 405', res.status === 405);
}

// 2. POST without a token -> 401
{
  const res = await post('/api/rec-bridge/write', null, { op: 'chunk', recId: 'r1', seq: 0, data: 'abc' });
  check('no token -> 401', res.status === 401, 'got ' + res.status);
}

// 3. Non-kid token -> 403
{
  const res = await post('/api/rec-bridge/write', plainToken(), { op: 'chunk', recId: 'r1', seq: 0, data: 'abc' });
  check('non-kid token -> 403', res.status === 403, 'got ' + res.status);
}

// 4. op=chunk happy path -> 200 + lands with the TOKEN's did stamp
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'chunk',
    recId: 'r1234_abcd',
    seq: 0,
    data: 'ENC3:abcdef',
  });
  const doc = store.get('call_recordings/r1234_abcd__c0');
  check(
    'chunk lands at {recId}__c{seq} with token did',
    res.status === 200 &&
      doc &&
      doc.did.stringValue === 'dev_mine' &&
      doc.recId.stringValue === 'r1234_abcd' &&
      doc.seq.integerValue === '0' &&
      doc.data.stringValue === 'ENC3:abcdef' &&
      !!doc.createdAt.timestampValue,
    `res=${res.status} doc=${JSON.stringify(doc)}`
  );
}

// 5. op=chunk with a FORGED did in the body -> ignored (token wins)
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'chunk',
    recId: 'r1234_abcd',
    seq: 1,
    data: 'ENC3:more',
    did: 'dev_OTHER', // must be ignored — the worker stamps from the token
  });
  const doc = store.get('call_recordings/r1234_abcd__c1');
  check(
    'forged body did is ignored (token did wins)',
    res.status === 200 && doc && doc.did.stringValue === 'dev_mine',
    `res=${res.status} did=${doc && doc.did.stringValue}`
  );
}

// 6. op=chunk shape violations -> 400
{
  const r1 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'chunk', recId: '../etc', seq: 0, data: 'x' });
  const r2 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'chunk', recId: 'r1', seq: -1, data: 'x' });
  const r3 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'chunk', recId: 'r1', seq: 4096, data: 'x' });
  const r4 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'chunk', recId: 'r1', seq: 0, data: 'x'.repeat(900000) });
  const r5 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'chunk', recId: 'r1', seq: 0 });
  check(
    'bad chunk shapes -> 400',
    [r1.status, r2.status, r3.status, r4.status, r5.status].every((s) => s === 400),
    `${r1.status}/${r2.status}/${r3.status}/${r4.status}/${r5.status}`
  );
}

// 7. op=meta happy path -> 200 + the full meta doc, status pinned 'ready'
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'meta',
    recId: 'r1234_abcd',
    callAt: 1765500000000,
    number: '+8801853357803',
    name: 'Ariyan',
    dir: 'out',
    durSec: 42,
    bytes: 166000,
    chunkCount: 2,
    format: 'amr',
    silent: false,
    src: 'VOICE_COMMUNICATION',
    appVersion: '1.23.55-kid',
    status: 'FORGED-STATUS', // must be ignored — pinned server-side
  });
  const doc = store.get('call_recordings/r1234_abcd');
  check(
    'meta lands with pinned status + full shape',
    res.status === 200 &&
      doc &&
      doc.status.stringValue === 'ready' &&
      doc.did.stringValue === 'dev_mine' &&
      doc.number.stringValue === '+8801853357803' &&
      doc.dir.stringValue === 'out' &&
      doc.durSec.integerValue === '42' &&
      doc.bytes.integerValue === '166000' &&
      doc.chunkCount.integerValue === '2' &&
      doc.silent.booleanValue === false &&
      doc.appVersion.stringValue === '1.23.55-kid',
    `res=${res.status} doc=${JSON.stringify(doc)}`
  );
}

// 8. op=meta bound violations -> 400
{
  const r1 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'x'.repeat(64), name: 'n', dir: 'out', durSec: 1, bytes: 1, chunkCount: 1, format: 'amr', silent: false, src: 'MIC' });
  const r2 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'n', name: 'n', dir: 'sideways', durSec: 1, bytes: 1, chunkCount: 1, format: 'amr', silent: false, src: 'MIC' });
  const r3 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'n', name: 'n', dir: 'out', durSec: 14401, bytes: 1, chunkCount: 1, format: 'amr', silent: false, src: 'MIC' });
  const r4 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'n', name: 'n', dir: 'out', durSec: 1, bytes: 67108865, chunkCount: 1, format: 'amr', silent: false, src: 'MIC' });
  const r5 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'n', name: 'n', dir: 'out', durSec: 1, bytes: 1, chunkCount: 1, format: 'toolong8', silent: false, src: 'MIC' });
  const r6 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'meta', recId: 'r1', number: 'n', name: 'n', dir: 'out', durSec: 1, bytes: 1, chunkCount: 1, format: 'amr', silent: 'yes', src: 'MIC' });
  check(
    'bad meta bounds -> 400',
    [r1.status, r2.status, r3.status, r4.status, r5.status, r6.status].every((s) => s === 400),
    `${r1.status}/${r2.status}/${r3.status}/${r4.status}/${r5.status}/${r6.status}`
  );
}

// 9. op=state happy path -> 200 + ONLY the two badge fields move
{
  const before = JSON.parse(JSON.stringify(store.get('devices/dev_mine')));
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'state', pending: 0, muted: true });
  const doc = store.get('devices/dev_mine');
  check(
    'state patches ONLY callRecPending/callRecMuted on the OWN device doc',
    res.status === 200 &&
      doc.callRecPending.integerValue === '0' &&
      doc.callRecMuted.booleanValue === true &&
      doc.deviceId.stringValue === before.deviceId.stringValue &&
      doc.fcmToken.stringValue === before.fcmToken.stringValue &&
      doc.deviceName.stringValue === before.deviceName.stringValue &&
      doc.ownerUid.stringValue === before.ownerUid.stringValue,
    `res=${res.status} doc=${JSON.stringify(doc)}`
  );
}

// 10. op=state: a missing device doc -> 404 (no registration oracle shape)
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_ghost'), { op: 'state', pending: 1, muted: false });
  check('state on a missing device doc -> 404', res.status === 404, 'got ' + res.status);
}

// 11. op=state: the OTHER device's doc is unreachable (path is the token did)
{
  const before = JSON.stringify(store.get('devices/dev_OTHER'));
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'state', pending: 99, muted: true });
  check(
    "state can never touch someone else's device doc",
    res.status === 200 && JSON.stringify(store.get('devices/dev_OTHER')) === before,
    'got ' + res.status
  );
}

// 12. op=state bad shapes -> 400
{
  const r1 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'state', pending: -1, muted: false });
  const r2 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'state', pending: 1000, muted: false });
  const r3 = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'state', pending: 1, muted: 'no' });
  check('bad state shapes -> 400', [r1.status, r2.status, r3.status].every((s) => s === 400), `${r1.status}/${r2.status}/${r3.status}`);
}

// 13. unknown op -> 400
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), { op: 'delete_everything' });
  check('unknown op -> 400', res.status === 400, 'got ' + res.status);
}

// 14. v1.23.57 (full audit B-1): a RETRIED chunk is an idempotent 200 and
//     the ORIGINAL bytes survive — create-only, never a replace.
{
  const res = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'chunk', recId: 'r1234_abcd', seq: 0, data: 'JUNK-TAMPER-ATTEMPT',
  });
  const doc = store.get('call_recordings/r1234_abcd__c0');
  check(
    'retried chunk -> 200 already_uploaded, ORIGINAL bytes kept (no tamper)',
    res.status === 200 && doc.data.stringValue === 'ENC3:abcdef',
    `res=${res.status} data=${doc && doc.data.stringValue}`
  );
}

// 15. v1.23.57 (full audit B-1): a chunk doc owned by ANOTHER device is
//     untouchable — the crafted-recId cross-device clobber is dead.
{
  store.set('call_recordings/victim__c0', {
    did: { stringValue: 'dev_OTHER' },
    recId: { stringValue: 'victim' },
    seq: { integerValue: '0' },
    data: { stringValue: 'VICTIM-BYTES' },
  });
  const r = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'chunk', recId: 'victim', seq: 0, data: 'CLOBBER',
  });
  const doc = store.get('call_recordings/victim__c0');
  check(
    "chunk on another device's doc -> 403, bytes untouched",
    r.status === 403 && doc.data.stringValue === 'VICTIM-BYTES',
    `res=${r.status} data=${doc && doc.data.stringValue}`
  );
}

// 16. v1.23.57 (full audits B-1 + B-2): meta is create-only too, and EMPTY
//     number/name are legal (the common nameless-call case the bridge
//     exists for).
{
  const r1 = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'meta', recId: 'r_empty_name', callAt: 1, number: '', name: '',
    dir: 'unknown', durSec: 5, bytes: 100, chunkCount: 1, format: 'amr',
    silent: true, src: 'MIC',
  });
  const doc = store.get('call_recordings/r_empty_name');
  const okEmpty = r1.status === 200 && doc && doc.number.stringValue === '' && doc.name.stringValue === '';
  // same-did retry -> 200 already_uploaded; the meta is never rewritten
  const r2 = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'meta', recId: 'r_empty_name', callAt: 1, number: 'FORGED',
    name: 'FORGED', dir: 'in', durSec: 5, bytes: 100, chunkCount: 1,
    format: 'amr', silent: true, src: 'MIC',
  });
  const notRewritten = r2.status === 200 && doc.number.stringValue === '' && doc.name.stringValue === '';
  store.set('call_recordings/victim', { did: { stringValue: 'dev_OTHER' }, status: { stringValue: 'ready' } });
  const r3 = await post('/api/rec-bridge/write', kidToken('dev_mine'), {
    op: 'meta', recId: 'victim', number: 'x', name: 'x', dir: 'out',
    durSec: 1, bytes: 1, chunkCount: 1, format: 'amr', silent: false, src: 'MIC',
  });
  check(
    'empty number/name OK; same-did meta retry 200 (no rewrite); foreign meta 403',
    okEmpty && notRewritten && r3.status === 403,
    `empty=${okEmpty} retry=${r2.status}/${notRewritten} foreign=${r3.status}`
  );
}

console.log(failures === 0 ? '\nALL REC-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
