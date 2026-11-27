// Mock-based test for the v1.23.61 (audit idea 5) R2 media lane:
// /api/media/put + /api/media/get + /api/media/delete (+ the cron sweep).
//
// Proves: the honest 503 while the MEDIA_R2 binding is absent (the
// staged-activation contract), the kid-only put with did-namespaced
// create-only keys, the owner-any / kid-own-namespace get + delete, the
// idempotent delete, and the 7-day cron sweep. The R2 bucket is mocked
// with an in-memory Map exposing the binding API surface we use
// (head/get/put/delete/list).
// Run: node cloudflare-backend/test/media-lane.mjs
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
const ownerToken = () =>
  mintToken({ sub: 'owner-uid', user_id: 'owner-uid', email: 'owner@example.com' });

// --- the mocked R2 bucket (the binding API surface the worker uses)
function mockBucket() {
  const objects = new Map(); // key -> { data, customMetadata, uploaded, size? }
  const deleted = [];
  return {
    objects,
    deleted,
    async head(key) {
      return objects.has(key) ? { key, customMetadata: objects.get(key).customMetadata } : null;
    },
    async get(key) {
      const o = objects.get(key);
      if (!o) return null;
      return { text: async () => o.data, customMetadata: o.customMetadata };
    },
    async put(key, data, opts = {}) {
      // v1.23.76: the conditional-write surface the worker now rides —
      // onlyIf (Headers | R2Conditional) with If-None-Match '*' is
      // CREATE-ONLY: an existing key refuses the write (returns null,
      // nothing stored), the production R2 contract.
      const cond = opts.onlyIf;
      if (cond) {
        const inm = typeof cond.get === 'function' ? cond.get('If-None-Match') : null;
        const etagDont = cond && typeof cond === 'object' ? cond.etagDoesNotMatch : null;
        if ((inm === '*' || etagDont === '*') && objects.has(key)) {
          return null; // precondition failed — nothing stored
        }
      }
      objects.set(key, {
        data,
        customMetadata: opts.customMetadata || {},
        uploaded: new Date().toISOString(),
      });
      return { key, customMetadata: opts.customMetadata || {} };
    },
    async delete(key) {
      deleted.push(key);
      objects.delete(key);
    },
    // Round 2 fixes (backend#1/#2): the list() surface the worker now rides
    // — prefix + limit + CURSOR pagination (lexicographic key order, the
    // real R2 contract) and per-object SIZE (the quota sum). A stored
    // object's .size is `size` when present (tests fake huge objects),
    // else the data length — the honest shape.
    async list(opts = {}) {
      const prefix = opts.prefix || '';
      const limit = Math.min(Number(opts.limit) || 1000, 1000);
      const keys = [...objects.keys()].filter((k) => k.startsWith(prefix)).sort();
      let start = 0;
      if (opts.cursor) {
        start = keys.findIndex((k) => k > opts.cursor);
        if (start < 0) start = keys.length;
      }
      const page = keys.slice(start, start + limit);
      const truncated = start + limit < keys.length;
      return {
        objects: page.map((key) => {
          const o = objects.get(key);
          return {
            key,
            uploaded: o.uploaded,
            size: o.size !== undefined ? o.size : o.data.length,
          };
        }),
        truncated,
        cursor: truncated ? page[page.length - 1] : undefined,
      };
    },
  };
}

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
    return mkJson([]); // the cron pass queries find nothing
  }
  return mkJson({ error: { message: 'unexpected fetch: ' + u + ' ' + (init.method || 'GET') } }, 500);
};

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

// ============ 1. staged activation: no binding -> honest 503 =============

{
  const env = { SERVICE_ACCOUNT: JSON.stringify(SA) };
  const r1 = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/a', data: 'x' }, env);
  const r2 = await post('/api/media/get', ownerToken(), { key: 'dev_mine/a' }, env);
  const r3 = await post('/api/media/delete', ownerToken(), { key: 'dev_mine/a' }, env);
  const b1 = await r1.json();
  check(
    'no MEDIA_R2 binding -> 503 r2_not_configured on all three routes',
    r1.status === 503 && r2.status === 503 && r3.status === 503 && b1.error === 'r2_not_configured',
    `${r1.status}/${r2.status}/${r3.status}`
  );
}

// ============ the bound bucket =============================================

const bucket = mockBucket();
const env = { SERVICE_ACCOUNT: JSON.stringify(SA), MEDIA_R2: bucket, OWNER_EMAIL: 'owner@example.com' };

// 2. put is KID-ONLY; the key MUST be namespaced under the caller's did
{
  const rOwner = await post('/api/media/put', ownerToken(), { key: 'dev_mine/a', data: 'x' }, env);
  const rForeign = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_SOMEONE_ELSE/a', data: 'x' }, env);
  const rOk = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/rec1/part1', data: 'enc3:BLOBDATA' }, env);
  const stored = bucket.objects.get('dev_mine/rec1/part1');
  check(
    'put: kid-only + did-namespace + happy path stores ciphertext + did metadata',
    rOwner.status === 403 && rForeign.status === 403 && rOk.status === 200 &&
      stored.data === 'enc3:BLOBDATA' && stored.customMetadata.did === 'dev_mine',
    `${rOwner.status}/${rForeign.status}/${rOk.status}`
  );
}

// 3. create-only: the same key again is an honest 409, never an overwrite
{
  const before = JSON.stringify([...bucket.objects.entries()]);
  const res = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/rec1/part1', data: 'enc3:OTHER' }, env);
  check(
    'create-only: existing key -> 409 + no overwrite',
    res.status === 409 && JSON.stringify([...bucket.objects.entries()]) === before,
    'got ' + res.status
  );
}

// 4. put shape gates: bad key / empty data -> 400
{
  const r1 = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/bad key!', data: 'x' }, env);
  const r2 = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/b', data: '' }, env);
  const r3 = await post('/api/media/put', kidToken('dev_mine'), { key: 'dev_mine/b' }, env);
  check('put bad shapes -> 400', r1.status === 400 && r2.status === 400 && r3.status === 400,
    `${r1.status}/${r2.status}/${r3.status}`);
}

// 5. get: the owner reads any namespace; a kid ONLY its own; missing -> 404
{
  const rOwner = await post('/api/media/get', ownerToken(), { key: 'dev_mine/rec1/part1' }, env);
  const bOwner = await rOwner.json();
  const rKid = await post('/api/media/get', kidToken('dev_mine'), { key: 'dev_mine/rec1/part1' }, env);
  const rForeign = await post('/api/media/get', kidToken('dev_mine'), { key: 'dev_SOMEONE_ELSE/x' }, env);
  const rMissing = await post('/api/media/get', ownerToken(), { key: 'dev_mine/nope' }, env);
  const bMissing = await rMissing.json();
  check(
    'get: owner-any + kid-own-namespace + missing 404 (same shape as foreign)',
    rOwner.status === 200 && bOwner.ok === true && bOwner.data === 'enc3:BLOBDATA' &&
      rKid.status === 200 && rForeign.status === 404 && rMissing.status === 404 &&
      JSON.stringify(bMissing) === JSON.stringify({ error: 'not_found' }),
    `${rOwner.status}/${rKid.status}/${rForeign.status}/${rMissing.status}`
  );
}

// 6. delete: idempotent for the owner; a kid cannot delete outside its
//    namespace (same 404 as a missing key — no oracle)
{
  const rDel = await post('/api/media/delete', ownerToken(), { key: 'dev_mine/rec1/part1' }, env);
  const rAgain = await post('/api/media/delete', ownerToken(), { key: 'dev_mine/rec1/part1' }, env);
  const rForeign = await post('/api/media/delete', kidToken('dev_mine'), { key: 'dev_SOMEONE_ELSE/x' }, env);
  check(
    'delete: idempotent + namespace-bound',
    rDel.status === 200 && rAgain.status === 200 && rForeign.status === 404 &&
      bucket.deleted.includes('dev_mine/rec1/part1'),
    `${rDel.status}/${rAgain.status}/${rForeign.status}`
  );
}

// 7. the cron sweep: objects older than 7 days are deleted, fresh ones stay
{
  // Seed one fresh (now) and one ancient (8 days ago) object.
  await bucket.put('dev_mine/fresh', 'enc3:fresh', { customMetadata: { did: 'dev_mine' } });
  await bucket.put('dev_mine/ancient', 'enc3:ancient', { customMetadata: { did: 'dev_mine' } });
  bucket.objects.get('dev_mine/ancient').uploaded = new Date(Date.now() - 8 * 86400000).toISOString();
  await worker.scheduled(
    { cron: '*/30 * * * *' },
    { SERVICE_ACCOUNT: JSON.stringify(SA), MEDIA_R2: bucket },
    { waitUntil: () => {} }
  );
  await new Promise((r) => setTimeout(r, 100));
  check(
    'cron sweep removes only the 7-day-old object',
    bucket.deleted.includes('dev_mine/ancient') &&
      !bucket.deleted.includes('dev_mine/fresh') &&
      bucket.objects.has('dev_mine/fresh'),
    'deleted=' + JSON.stringify(bucket.deleted)
  );
}

// 8. v1.23.73 (audit BE-03): an ANONYMOUS token (valid signature, project
//    aud, no email, no role — mintable by anyone holding the public
//    Firebase API key) must NOT read or delete media: "non-kid" is not
//    owner proof. A wrong-email account session is refused the same way.
{
  const anonToken = mintToken({ sub: 'anon-uid', user_id: 'anon-uid' });
  const strangerToken = mintToken({ sub: 'stranger-uid', user_id: 'stranger-uid', email: 'stranger@example.com' });
  await bucket.put('dev_mine/secret', 'enc3:SECRET', { customMetadata: { did: 'dev_mine' } });
  const rGetAnon = await post('/api/media/get', anonToken, { key: 'dev_mine/secret' }, env);
  const rGetStranger = await post('/api/media/get', strangerToken, { key: 'dev_mine/secret' }, env);
  const rDelAnon = await post('/api/media/delete', anonToken, { key: 'dev_mine/secret' }, env);
  check(
    'anonymous + wrong-email identities: get/delete -> 403, object untouched',
    rGetAnon.status === 403 && rGetStranger.status === 403 && rDelAnon.status === 403 &&
      bucket.objects.has('dev_mine/secret') && !bucket.deleted.includes('dev_mine/secret'),
    `${rGetAnon.status}/${rGetStranger.status}/${rDelAnon.status}`
  );
}

// 9. v1.23.76 (P1-2 residual): create-only is ATOMIC now. A key that
//    appears BETWEEN the handler's head() and its put() (the old race
//    window — head said absent, put clobbered) must still answer 409 and
//    leave the winner's bytes untouched.
{
  const realHead = bucket.head.bind(bucket);
  let lieOnce = true;
  bucket.head = async (key) => {
    if (lieOnce) {
      lieOnce = false;
      return null; // the object "appears" right after the head passes
    }
    return realHead(key);
  };
  const before = bucket.objects.get('dev_mine/secret').data;
  const res = await post(
    '/api/media/put',
    kidToken('dev_mine'),
    { key: 'dev_mine/secret', data: 'enc3:RACE_LOSER' },
    env
  );
  bucket.head = realHead; // restore before asserting
  check(
    'race: key appears between head and put -> 409, winner bytes intact',
    res.status === 409 && bucket.objects.get('dev_mine/secret').data === before,
    'got ' + res.status
  );
}

// 10. belt and braces: a runtime that refuses a create-only write over an
//     ABSENT key (put returns null, nothing stored — the refusal disease)
//     must NOT read as a 409-the-client-folds-into-success: the answer is
//     an honest 500 and the log line names it.
{
  const stubborn = mockBucket();
  const realPut = stubborn.put.bind(stubborn);
  stubborn.put = async (key, data, opts = {}) => {
    if (opts && opts.onlyIf) return null; // refuses EVERY conditional write
    return realPut(key, data, opts);
  };
  const env2 = {
    SERVICE_ACCOUNT: JSON.stringify(SA),
    MEDIA_R2: stubborn,
    OWNER_EMAIL: 'owner@example.com',
  };
  const res = await post(
    '/api/media/put',
    kidToken('dev_mine'),
    { key: 'dev_mine/never_stored', data: 'enc3:X' },
    env2
  );
  check(
    'refused-over-absent-key -> honest 500 (never a silent capture loss)',
    res.status === 500 && !stubborn.objects.has('dev_mine/never_stored'),
    'got ' + res.status
  );
}

// 11. Round 2 fix (backend#5): a body fatter than the media cap is refused
//     on Content-Length BEFORE the JSON parse — 413, not a parse-then-400
//     (the old path made the isolate chew every junk byte first).
{
  const res = await worker.fetch(
    new Request(BASE + '/api/media/put', {
      method: 'POST',
      headers: {
        Authorization: 'Bearer ' + kidToken('dev_mine'),
        'Content-Type': 'application/json',
        // Node's Request does not auto-expose Content-Length on the headers
        // object, so it is set the way a real HTTP client would send it —
        // the Worker reads the very same header in production.
        'content-length': String(30 * 1000 * 1000),
      },
      // NOT valid JSON — the pre-check must fire without a parse attempt.
      body: 'not-json-at-all',
    }),
    env
  );
  const b = await res.json();
  check(
    'oversized body -> 413 body_too_large (pre-parse rejection)',
    res.status === 413 && b.error === 'body_too_large',
    'got ' + res.status + ' ' + JSON.stringify(b)
  );
}

// 12. Round 2 fix (backend#1): the per-device STORAGE quota. A did whose
//     namespace already holds >= 2 GiB is refused (429 device_media_quota,
//     nothing stored) while a DIFFERENT did under quota still uploads.
{
  const fat = mockBucket();
  const envFat = {
    SERVICE_ACCOUNT: JSON.stringify(SA),
    MEDIA_R2: fat,
    OWNER_EMAIL: 'owner@example.com',
  };
  await fat.put('dev_mine/hd-1', 'enc3:small', { customMetadata: { did: 'dev_mine' } });
  await fat.put('dev_mine/hd-2', 'enc3:small', { customMetadata: { did: 'dev_mine' } });
  fat.objects.get('dev_mine/hd-1').size = 1100000000;
  fat.objects.get('dev_mine/hd-2').size = 1100000000;
  const res = await post(
    '/api/media/put',
    kidToken('dev_mine'),
    { key: 'dev_mine/hd-3', data: 'enc3:x' },
    envFat
  );
  const resOther = await post(
    '/api/media/put',
    kidToken('dev_other'),
    { key: 'dev_other/hd-1', data: 'enc3:x' },
    envFat
  );
  check(
    'namespace over 2 GiB -> 429 device_media_quota (other did unaffected)',
    res.status === 429 &&
      (await res.json()).error === 'device_media_quota' &&
      !fat.objects.has('dev_mine/hd-3') &&
      resOther.status === 200 &&
      fat.objects.has('dev_other/hd-1'),
    `${res.status}/${resOther.status}`
  );
}

// 13. Round 2 fix (backend#1): the OBJECT-COUNT cap — 5000 pending objects
//     is refused even when each object is a single byte.
{
  const many = mockBucket();
  const envMany = {
    SERVICE_ACCOUNT: JSON.stringify(SA),
    MEDIA_R2: many,
    OWNER_EMAIL: 'owner@example.com',
  };
  for (let i = 0; i < 5000; i++) {
    many.objects.set('dev_mine/k' + String(i).padStart(5, '0'), {
      data: 'x',
      customMetadata: {},
      uploaded: new Date().toISOString(),
      size: 1,
    });
  }
  const res = await post(
    '/api/media/put',
    kidToken('dev_mine'),
    { key: 'dev_mine/one-more', data: 'enc3:x' },
    envMany
  );
  check(
    '5000 pending objects -> 429 device_media_quota',
    res.status === 429 && !many.objects.has('dev_mine/one-more'),
    'got ' + res.status
  );
}

// 14. Round 2 fix (backend#2): the cron sweep PAGINATES — with more than 100
//     objects in the bucket, ancient objects beyond the first lexicographic
//     page are still swept. The old single-page list never saw them, so the
//     7-day TTL silently stopped being enforced exactly when the bucket grew.
{
  const pagey = mockBucket();
  const envPagey = { SERVICE_ACCOUNT: JSON.stringify(SA), MEDIA_R2: pagey };
  for (let i = 0; i < 150; i++) {
    pagey.objects.set('dev_mine/old-' + String(i).padStart(4, '0'), {
      data: 'x',
      customMetadata: {},
      uploaded: new Date(Date.now() - 8 * 86400000).toISOString(),
      size: 1,
    });
  }
  await pagey.put('dev_mine/fresh', 'enc3:fresh', { customMetadata: { did: 'dev_mine' } });
  await worker.scheduled(
    { cron: '*/30 * * * *' },
    envPagey,
    { waitUntil: () => {} }
  );
  await new Promise((r) => setTimeout(r, 150));
  check(
    'sweep deletes all 150 ancient objects across pages (fresh stays)',
    pagey.deleted.filter((k) => k.startsWith('dev_mine/old-')).length === 150 &&
      pagey.objects.has('dev_mine/fresh'),
    'deleted=' + pagey.deleted.length
  );
}

console.log(failures === 0 ? '\nALL MEDIA-LANE TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
