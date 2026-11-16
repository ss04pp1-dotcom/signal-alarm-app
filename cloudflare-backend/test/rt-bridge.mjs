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
// v1.23.61 (DA-4): transaction bookkeeping for the :beginTransaction mock.
let txnCounter = 0;
const openTxns = new Set();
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
  // v1.23.61 (audit DA-4): :beginTransaction — the read-write transaction
  // the candidate-append path now opens before its merged-cap check.
  // Tracks issued ids so the :commit handler can enforce the pairing.
  if (u.includes('firestore.googleapis.com') && u.endsWith(':beginTransaction')) {
    const txn = 'mock-txn-' + (++txnCounter);
    openTxns.add(txn);
    return mkJson({ transaction: txn });
  }
  // v1.23.59 (RT-D): :commit — update+updateMask fields, transform
  // fieldTransforms (appendMissingElements with set-union semantics),
  // currentDocument exists:true. Applies writes in order, same as Firestore.
  // v1.23.61 (DA-4): a commit carrying a `transaction` id is only valid
  // when that id was issued by :beginTransaction and not yet consumed
  // (one-shot) — anything else is a 409, mirroring Firestore's contention
  // rejection.
  if (u.includes('firestore.googleapis.com') && u.endsWith(':commit')) {
    const body = JSON.parse(init.body);
    if (body.transaction !== undefined) {
      if (typeof body.transaction !== 'string' || !openTxns.has(body.transaction)) {
        return new Response(JSON.stringify({ error: { code: 409, message: 'TRANSACTION' } }), {
          status: 409,
          headers: { 'Content-Type': 'application/json' },
        });
      }
      openTxns.delete(body.transaction);
    }
    for (const w of body.writes || []) {
      const name = (w.update && w.update.name) || (w.transform && w.transform.document);
      if (!name) return mkJson({ error: 'bad write' }, 400);
      const path = name.split('/documents/')[1];
      const doc = store.get(path);
      if (w.currentDocument && w.currentDocument.exists === true && !doc) {
        return new Response(null, { status: 404 });
      }
      const target = doc || (store.set(path, {}), store.get(path));
      if (w.update && w.updateMask && w.updateMask.fieldPaths) {
        for (const fp of w.updateMask.fieldPaths) target[fp] = w.update.fields[fp];
      }
      if (w.transform && Array.isArray(w.transform.fieldTransforms)) {
        for (const t of w.transform.fieldTransforms) {
          if (t.appendMissingElements) {
            const cur = target[t.fieldPath] && target[t.fieldPath].arrayValue
              ? target[t.fieldPath] : { arrayValue: { values: [] } };
            const seen = new Set((cur.arrayValue.values || []).map((v) => JSON.stringify(v)));
            for (const v of t.appendMissingElements.values || []) seen.add(JSON.stringify(v));
            target[t.fieldPath] = {
              arrayValue: { values: [...seen].map((s) => JSON.parse(s)) },
            };
          }
        }
      }
    }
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

// --- v1.23.59 (RT-D): the offer / kidIce / kidCandidates lanes ------------

// 14. write: offerSdp lands (the rescue lane — a gRPC-dead kid can now
//     DELIVER its offer, not just report its death)
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    offerSdp: 'v=0\r\no=- 46117317 46117317 IN IP4 127.0.0.1',
  });
  const doc = store.get('rt_sessions/sess_own');
  check(
    'offerSdp write lands',
    res.status === 200 && doc.offerSdp.stringValue.startsWith('v=0'),
    `res=${res.status} offer=${doc.offerSdp.stringValue.slice(0, 20)}`
  );
}

// 15. write: kidIce lands
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidIce: '{"iceServers":[{"urls":["turn:turn.example:3478"]}]}' + 'x'.repeat(60),
  });
  const doc = store.get('rt_sessions/sess_own');
  check(
    'kidIce write lands',
    res.status === 200 && doc.kidIce.stringValue.startsWith('{"iceServers"'),
    `res=${res.status}`
  );
}

// 16. write: kidCandidates append — pure transform, dedupes on re-flush
{
  await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidCandidates: ['candidate:1', 'candidate:2', 'candidate:3'],
  });
  await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidCandidates: ['candidate:3', 'candidate:4'],
  });
  const doc = store.get('rt_sessions/sess_own');
  const vals = (doc.kidCandidates.arrayValue.values || []).map((v) => v.stringValue);
  check(
    'kidCandidates append + dedupe',
    vals.length === 4 && vals.includes('candidate:4'),
    `vals=${JSON.stringify(vals)}`
  );
}

// 17. write: kidDiag + kidCandidates in ONE atomic call
{
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'flushing 2 candidates over the bridge',
    kidCandidates: ['candidate:atomic1', 'candidate:atomic2'],
  });
  const doc = store.get('rt_sessions/sess_own');
  const vals = (doc.kidCandidates.arrayValue.values || []).map((v) => v.stringValue);
  check(
    'atomic combined write (kidDiag + candidates)',
    res.status === 200 &&
      doc.kidDiag.stringValue.includes('over the bridge') &&
      vals.includes('candidate:atomic1') && vals.includes('candidate:atomic2'),
    `res=${res.status}`
  );
}

// 18. write: merged candidate cap — a session already at 127 entries + 1
//     new candidate is refused (the rules' < 128 bound, mirrored)
{
  const big = [];
  for (let i = 0; i < 127; i++) big.push({ stringValue: 'candidate:cap' + i });
  store.set('rt_sessions/sess_cap', {
    targetDid: { stringValue: 'dev_mine' },
    kind: { stringValue: 'check' },
    status: { stringValue: 'pending' },
    kidCandidates: { arrayValue: { values: big } },
  });
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_cap',
    kidCandidates: ['candidate:overflow'],
  });
  const doc = store.get('rt_sessions/sess_cap');
  const n = (doc.kidCandidates.arrayValue.values || []).length;
  check('merged candidate cap -> 400 + no append', res.status === 400 && n === 127, `res=${res.status} n=${n}`);
}

// 19. write: shape violations — non-array candidates, oversize entry,
//     oversize offerSdp (kid-aware-9 cap)
{
  const r1 = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidCandidates: 'candidate:not-an-array',
  });
  const r2 = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidCandidates: ['x'.repeat(2048)],
  });
  const r3 = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    offerSdp: 'x'.repeat(24000),
  });
  check(
    'candidate/offer shape violations -> 400',
    r1.status === 400 && r2.status === 400 && r3.status === 400,
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

// 20. write: candidates to someone else's session -> 404, nothing written
{
  const before = JSON.stringify(store.get('rt_sessions/sess_other'));
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_other',
    offerSdp: 'FORGED-OFFER',
    kidCandidates: ['candidate:forged'],
  });
  check(
    "offer/candidates to someone else's session -> 404 + no write",
    res.status === 404 && JSON.stringify(store.get('rt_sessions/sess_other')) === before,
    'got ' + res.status
  );
}

// ============ v1.23.61 (audit DA-4): the transactional candidate append ==

// 21. a candidate append now opens a :beginTransaction and commits WITH
//     the issued transaction id (the merged-cap check is race-free only
//     inside a transaction — a bare read+commit was a TOCTOU window).
{
  const txnBefore = txnCounter;
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidCandidates: ['candidate:txn-1'],
  });
  const doc = store.get('rt_sessions/sess_own');
  const cands = (doc.kidCandidates.arrayValue.values || []).map((v) => v.stringValue);
  check(
    'candidate append rides a one-shot transaction',
    res.status === 200 &&
      txnCounter === txnBefore + 1 && // exactly one begin
      cands.includes('candidate:txn-1'),
    `res=${res.status} begins=${txnCounter - txnBefore}`
  );
}

// 22. the merged-cap check runs against the FRESH in-transaction read:
//     a doc already carrying 127 candidates refuses a 2-entry batch (the
//     pre-DA-4 code checked the same number, but against a snapshot that
//     could be stale — this pins that the fresh read is what counts).
{
  const capped = {
    targetDid: { stringValue: 'dev_mine' },
    kind: { stringValue: 'check' },
    status: { stringValue: 'pending' },
    kidCandidates: {
      arrayValue: { values: Array.from({ length: 127 }, (_, i) => ({ stringValue: 'c' + i })) },
    },
  };
  store.set('rt_sessions/sess_cap', capped);
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_cap',
    kidCandidates: ['candidate:over-1', 'candidate:over-2'],
  });
  check(
    'merged-cap refused against the fresh in-txn read (127 + 2 >= 128)',
    res.status === 400,
    'got ' + res.status
  );
}

// 23. a plain-field write (NO candidates) stays on the plain PATCH path —
//     no transaction is opened for writes without a cap decision to make.
{
  const txnBefore = txnCounter;
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'plain write must not open a transaction',
  });
  check(
    'plain field write opens no transaction',
    res.status === 200 && txnCounter === txnBefore,
    `res=${res.status} begins=${txnCounter - txnBefore}`
  );
}

// 24. combined fields+candidates commit also carries the transaction id
//     (ONE atomic write, now also race-free).
{
  const txnBefore = txnCounter;
  const res = await post('/api/rt-bridge/write', kidToken('dev_mine'), {
    sessionId: 'sess_own',
    kidDiag: 'combined with candidates',
    kidCandidates: ['candidate:txn-2'],
  });
  const doc = store.get('rt_sessions/sess_own');
  const cands = (doc.kidCandidates.arrayValue.values || []).map((v) => v.stringValue);
  check(
    'combined fields+candidates commit is transactional too',
    res.status === 200 && txnCounter === txnBefore + 1 &&
      doc.kidDiag.stringValue === 'combined with candidates' &&
      cands.includes('candidate:txn-2'),
    `res=${res.status} begins=${txnCounter - txnBefore}`
  );
}

console.log(failures === 0 ? '\nALL RT-BRIDGE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
