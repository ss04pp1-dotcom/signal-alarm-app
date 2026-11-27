// Mock-based test for the v1.23.61 (audit idea 7) App Check telemetry:
// the per-verdict KV counters inside appCheckOk + the owner-only
// /api/appcheck-stats readout.
//
// Proves: every route's appCheckOk call counts its verdict (absent when
// the header is missing, observation mode), the counters are per-day KV
// keys, and the stats route is owner-only with the week's rows. Stubs
// global fetch + a Map-backed KV binding, exactly like the other suites.
// Run: node cloudflare-backend/test/appcheck-stats.mjs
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

// --- in-memory Firestore (empty — the read-bridge route only needs to
// reach appCheckOk; its 404s are fine) + the Map-backed KV.
const store = new Map();
const kvData = new Map();
const mockKV = {
  async get(k) {
    return kvData.has(k) ? kvData.get(k) : null;
  },
  async put(k, v, opts) {
    kvData.set(k, v);
  },
};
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

const env = {
  SERVICE_ACCOUNT: JSON.stringify(SA),
  OWNER_EMAIL: 'owner@example.com',
  RATE_LIMIT_KV: mockKV,
};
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

// 1. three appCheckOk-protected requests with NO App Check header
//    (observation mode) each count an 'absent' verdict for today.
{
  const day = Math.floor(Date.now() / 86400000);
  for (let i = 0; i < 3; i++) {
    await post('/api/read-bridge/get', kidToken('dev_mine'), { path: 'signals/none' });
  }
  const counted = parseInt(kvData.get('acstat/absent/' + day) || '0', 10);
  check(
    "every header-less request counts an 'absent' verdict (per-day KV key)",
    counted >= 3,
    'counted=' + counted
  );
}

// 2. a request WITH an App Check header that fails verification in
//    observation mode counts 'invalid_allowed' (and still succeeds).
{
  const day = Math.floor(Date.now() / 86400000);
  const res = await worker.fetch(
    new Request(BASE + '/api/read-bridge/get', {
      method: 'POST',
      headers: {
        Authorization: 'Bearer ' + kidToken('dev_mine'),
        'Content-Type': 'application/json',
        'X-Firebase-AppCheck': 'garbage.token.here',
      },
      body: JSON.stringify({ path: 'signals/none' }),
    }),
    env
  );
  const counted = parseInt(kvData.get('acstat/invalid_allowed/' + day) || '0', 10);
  check(
    "a bad token in observation mode counts 'invalid_allowed' + the route still runs",
    res.status === 404 && counted >= 1, // 404 = the doc is missing (honest), not an app-check 403
    `res=${res.status} counted=${counted}`
  );
}

// 3. /api/appcheck-stats is OWNER-ONLY: kid -> 403; a non-owner email -> 403
{
  const rKid = await post('/api/appcheck-stats', kidToken('dev_mine'), {});
  const rNoToken = await post('/api/appcheck-stats', null, {});
  check(
    'appcheck-stats auth gates (kid 403 / no-token 401)',
    rKid.status === 403 && rNoToken.status === 401,
    `${rKid.status}/${rNoToken.status}`
  );
}

// 4. the owner's readout: ok:true, the enforce flag, and TODAY's row
//    carries the counted verdicts from tests 1-2.
{
  const res = await post('/api/appcheck-stats', ownerToken(), {});
  const body = await res.json();
  const today = Math.floor(Date.now() / 86400000);
  const todayRow = body.days && body.days.find((d) => d.day === today);
  check(
    "owner readout: 7 day rows + today's verdicts",
    res.status === 200 && body.ok === true && body.enforce === false &&
      Array.isArray(body.days) && body.days.length === 7 &&
      todayRow && todayRow.absent >= 3 && todayRow.invalid_allowed >= 1,
    JSON.stringify(todayRow || {}).slice(0, 120)
  );
}

// 5. a token forged with a DIFFERENT email is not the owner -> 403
{
  const otherOwner = mintToken({ sub: 'x', user_id: 'x', email: 'someone-else@example.com' });
  const res = await post('/api/appcheck-stats', otherOwner, {});
  check('non-owner email -> 403', res.status === 403, 'got ' + res.status);
}

// 6. Round 2 fix (backend#6): the KV fixed-window BOUNDARY BURST. This is
//    the only suite with a mocked RATE_LIMIT_KV, so the limiter is probed
//    here: a caller that burned its whole per-identity budget in the
//    PREVIOUS window used to get a fresh full budget the instant the window
//    rolled over (2x burst within seconds across the boundary — the old
//    check read ONLY the current window's counter). The weighted
//    previous-window check must keep it blocked. The seeded previous count
//    is computed from the live clock so the assertion is deterministic at
//    any point inside the window.
{
  const WINDOW_MS = 5 * 60 * 1000;
  const READ_BRIDGE_LIMIT = 120;
  const now = Date.now();
  const winNo = Math.floor(now / WINDOW_MS);
  const intoWindow = now - winNo * WINDOW_MS;
  const prevWeight = Math.max(1 - intoWindow / WINDOW_MS, 0.01);
  // Enough previous-window usage that the weighted sum stays at the limit
  // at THIS moment (the old code would have allowed the request outright).
  const prevCount = String(Math.ceil(READ_BRIDGE_LIMIT / prevWeight));
  kvData.set('rl:readbridge/dev_burst:' + (winNo - 1), prevCount);
  kvData.set('rl:readbridge/dev_burst:' + winNo, '0');
  const res = await post('/api/read-bridge/get', kidToken('dev_burst'), { path: 'signals/none' });
  check(
    'previous window at budget -> still 429 after the rollover (no boundary burst)',
    res.status === 429,
    'got ' + res.status
  );
}

console.log(failures === 0 ? '\nALL APPCHECK-STATS TESTS PASS' : `\n${failures} FAILURES`);
process.exit(failures === 0 ? 0 : 1);
