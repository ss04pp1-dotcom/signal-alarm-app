// Mock-based test for the v1.23.60 (RT-E) LIVE-CHUNK UPLOAD BRIDGE:
// /api/live-bridge/write — the out-of-band lane for the kid's LIVE
// fallback streams (audio / video / screen) and the file manager's
// chunked downloads.
//
// Proves: the kid-only role gate, the chunkForKid() parent binding (the
// parent signal MUST target the caller's did — same-shape 404 for a
// missing and a foreign parent, no oracle), the stream-id alphabet
// pinned to the rules' ^[A-Za-z0-9_-]{1,64}$, the seq 0..4095 / kind
// whitelist / data < 900k caps, the EXACT v1.19.9 hybrid doc shape with
// every field SERVER-stamped except the ciphertext (did from the TOKEN,
// createdAt now, expiresAt now+35min — the LV-14 early-expiry), the
// CREATE-ONLY semantics (a retried chunk is an idempotent 200 only when
// the existing doc's did matches; a foreign-owned chunk doc is 403), and
// the 10-min parent-binding cache (a cached stream keeps publishing
// after the parent doc is consumed by the owner's listener). Stubs
// global fetch with a fake JWKS + in-memory Firestore, exactly like
// rec-bridge.mjs.
// Run: node cloudflare-backend/test/live-bridge.mjs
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
  // The CREATE-ONLY commit — honors currentDocument{exists:false} exactly
  // like the real Firestore (the v1.23.57 audit B-1 discipline).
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

// --- fixtures: the kid's own LIVE parent signal + a foreign one + a
// foreign-owned chunk doc (the collision case the create-only path must
// refuse).
store.set('signals/live_own', {
  targetDeviceId: { stringValue: 'dev_mine' },
  type: { stringValue: 'live_audio' },
  status: { stringValue: 'pushed' },
  createdAt: { timestampValue: '2026-11-13T04:00:00.000Z' },
});
store.set('signals/live_foreign', {
  targetDeviceId: { stringValue: 'dev_SOMEONE_ELSE' },
  type: { stringValue: 'live_audio' },
  status: { stringValue: 'pushed' },
  createdAt: { timestampValue: '2026-11-13T04:00:01.000Z' },
});
store.set('signals/live_own__c9', {
  // a chunk doc that already exists and belongs to ANOTHER device
  did: { stringValue: 'dev_SOMEONE_ELSE' },
  liveStreamId: { stringValue: 'live_own' },
  seq: { integerValue: '9' },
});

// ============ auth + shape gates ============================================

// 1. no token -> 401; non-kid -> 403; GET -> 405
{
  const r1 = await post('/api/live-bridge/write', null, { streamId: 'live_own' });
  const r2 = await post('/api/live-bridge/write', plainToken(), { streamId: 'live_own' });
  const r3 = await worker.fetch(new Request(BASE + '/api/live-bridge/write', { method: 'GET' }), env);
  check(
    'auth gates (401/403/405)',
    r1.status === 401 && r2.status === 403 && r3.status === 405,
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

// 2. shape gates: bad streamId / seq / kind / data -> 400
{
  const r1 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: '../etc', seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r2 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'x'.repeat(65), seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r3 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: -1, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r4 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 4096, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r5 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 1.5, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r6 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 0, kind: 'alarm', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const r7 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 0, kind: 'audio', data: '',
  });
  const r8 = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 0, kind: 'audio', data: 'x'.repeat(900000),
  });
  check(
    'shape gates (streamId/seq/kind/data) -> 400',
    [r1, r2, r3, r4, r5, r6, r7, r8].every((r) => r.status === 400),
    [r1, r2, r3, r4, r5, r6, r7, r8].map((r) => r.status).join('/')
  );
}

// 3. missing parent -> 404; foreign parent -> the SAME 404 (no oracle)
{
  const rA = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_missing', seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const rB = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_foreign', seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const a = await rA.json();
  const b = await rB.json();
  check(
    'missing parent 404 == foreign parent 404 (same body)',
    rA.status === 404 && rB.status === 404 && JSON.stringify(a) === JSON.stringify(b),
    `missing=${rA.status} foreign=${rB.status}`
  );
}

// ============ the happy path ================================================

// 4. chunk created with the EXACT v1.19.9 hybrid shape, all server-stamped
{
  const t0 = Date.now();
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const doc = store.get('signals/live_own__c0');
  const created = doc ? Date.parse(doc.createdAt.timestampValue) : NaN;
  const expires = doc ? Date.parse(doc.expiresAt.timestampValue) : NaN;
  check(
    'chunk doc: exact hybrid shape, did from token, server-stamped times',
    res.status === 200 &&
      doc.signalId.stringValue === 'live_own__c0' &&
      doc.targetDeviceId.stringValue === 'live:live_own' &&
      doc.type.stringValue === 'live_chunk' &&
      doc.status.stringValue === 'chunk' &&
      doc.liveStreamId.stringValue === 'live_own' &&
      doc.seq.integerValue === '0' &&
      doc.kind.stringValue === 'audio' &&
      doc.did.stringValue === 'dev_mine' &&
      doc.data.stringValue === 'enc3:AAECAwQFBgcICQ==' &&
      Number.isFinite(created) && created >= t0 - 2000 && created <= Date.now() + 2000 &&
      Number.isFinite(expires) && Math.abs(expires - created - 35 * 60_000) < 2000,
    `res=${res.status} created=${created} expires=${expires}`
  );
}

// 4b. v1.24.02: the MediaRecorder FALLBACK lane's `amr` kind rides the same
//     bridge (whitelisted like audio/video/screen/file) and lands with its
//     own kind — the owner's live-chunk consumer dispatches on it.
{
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 1, kind: 'amr', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const doc = store.get('signals/live_own__c1');
  check(
    "fallback lane: kind 'amr' accepted, stored as kind=amr",
    res.status === 200 && doc && doc.kind.stringValue === 'amr' &&
      doc.liveStreamId.stringValue === 'live_own' && doc.seq.integerValue === '1',
    `res=${res.status} kind=${doc && doc.kind && doc.kind.stringValue}`
  );
}

// 5. same chunk retried by the SAME kid -> 200 already_uploaded, doc untouched
{
  const before = JSON.stringify(store.get('signals/live_own__c0'));
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 0, kind: 'audio', data: 'enc3:DIFFERENT-ENVELOPE',
  });
  const body = await res.json();
  check(
    'retried chunk is idempotent (already_uploaded, doc untouched)',
    res.status === 200 && body.note === 'already_uploaded' &&
      JSON.stringify(store.get('signals/live_own__c0')) === before,
    `res=${res.status} body=${JSON.stringify(body)}`
  );
}

// 6. a chunk doc owned by ANOTHER device -> 403, doc untouched
{
  const before = JSON.stringify(store.get('signals/live_own__c9'));
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 9, kind: 'video', data: 'enc3:AAECAwQFBgcICQ==',
  });
  check(
    'foreign-owned chunk doc -> 403 (no clobber)',
    res.status === 403 && JSON.stringify(store.get('signals/live_own__c9')) === before,
    `res=${res.status}`
  );
}

// 7. the parent-binding cache: a consumed parent (the owner's listener
//    deletes chunk docs + the parent doc as it consumes the stream) must
//    not kill an in-flight stream mid-publish.
{
  store.delete('signals/live_own'); // the owner consumed it
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own', seq: 1, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  const doc = store.get('signals/live_own__c1');
  check(
    'cached parent binding keeps an in-flight stream publishing',
    res.status === 200 && doc && doc.did.stringValue === 'dev_mine' &&
      doc.liveStreamId.stringValue === 'live_own',
    `res=${res.status}`
  );
}

// 8. a NEW stream after the parent is gone -> 404 (the cache is per-stream)
{
  const res = await post('/api/live-bridge/write', kidToken('dev_mine'), {
    streamId: 'live_own2', seq: 0, kind: 'audio', data: 'enc3:AAECAwQFBgcICQ==',
  });
  check('uncached missing parent -> 404 again', res.status === 404, 'got ' + res.status);
}

console.log(failures === 0 ? '\nALL LIVE-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
