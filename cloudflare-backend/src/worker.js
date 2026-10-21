/**
 * signal-alarm-app — Cloudflare Worker push + TURN backend (v1.18.0)
 * ====================================================================
 * Routes:
 *   POST /api/send   {"signalId": "..."}  — FCM push for a signal doc
 *   GET  /api/turn   (or /turn)           — short-lived TURN relay credentials
 *
 * v1.18.0 SECURITY (audit S5 + S6):
 *   • /api/send and /api/turn now REQUIRE a Firebase ID token
 *     (`Authorization: Bearer …`) from the shared OWNER account. The token
 *     is verified server-side against Google's public JWKS (WebCrypto RS256,
 *     zero npm deps) + issuer/audience/expiry + email match with the
 *     OWNER_EMAIL secret. Knowing a signalId alone no longer triggers a
 *     push; a static header no longer mints TURN credentials.
 *   • v1.19.11: the v1.18.0 GRACE WINDOW is REMOVED — both routes fail
 *     closed (401/403) for every unauthenticated caller. Both phones run
 *     v1.19.10 (Bearer on every call), so nothing legit is affected.
 *   • v1.19.11: OWNER_EMAIL is now REQUIRED at runtime — a missing secret
 *     is a hard 500 instead of silently accepting any project token
 *     (fail-closed, audit step 2). CI also fails the deploy when the
 *     GitHub secret is absent.
 *   • In-memory per-isolate rate limiting (audited abuse protection): the
 *     two real phones cannot come close; a flood gets dropped. KV-backed
 *     limiting would be stronger but needs a dashboard binding (documented).
 *
 * WHY THIS EXISTS: *.vercel.app is DNS-blocked by several ISPs (incl. several
 * in Bangladesh); *.workers.dev is currently NOT blocked there, Workers have
 * no cold start, and the free tier (100k req/day) dwarfs this app's traffic.
 *
 * WHY NO firebase-admin: the Admin SDK requires a full Node runtime (gRPC,
 * fs, dns, …) and does NOT run inside Workers' V8 isolates. This Worker talks
 * to Firestore and FCM through their public REST APIs with a service-account
 * OAuth token minted via WebCrypto — zero npm dependencies.
 *
 * Deploy (see ../cloudflare-backend/README.md):
 *   npx wrangler login
 *   npx wrangler secret put SERVICE_ACCOUNT    # the full service-account JSON
 *   npx wrangler secret put OWNER_EMAIL         # the shared account's email
 *   npx wrangler deploy
 */

// ---------------------------------------------------------------------------
// Service-account OAuth (RS256 JWT -> access token), cached per isolate
// ---------------------------------------------------------------------------

let cachedAccessToken = null;
let cachedTokenExpiresAt = 0; // epoch seconds

function b64UrlEncode(bytes) {
  let bin = '';
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return btoa(bin).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function pemToBinary(pem) {
  const b64 = String(pem)
    .replace('-----BEGIN PRIVATE KEY-----', '')
    .replace('-----END PRIVATE KEY-----', '')
    .replace(/\s+/g, '');
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function getAccessToken(sa) {
  const now = Math.floor(Date.now() / 1000);
  if (cachedAccessToken && cachedTokenExpiresAt > now + 60) return cachedAccessToken;

  const header = { alg: 'RS256', typ: 'JWT' };
  const claims = {
    iss: sa.client_email,
    // datastore = Firestore REST read/write, firebase.messaging = FCM v1 send
    scope: [
      'https://www.googleapis.com/auth/datastore',
      'https://www.googleapis.com/auth/firebase.messaging',
    ].join(' '),
    aud: 'https://oauth2.googleapis.com/token',
    iat: now - 60, // 60 s clock-skew tolerance
    exp: now + 3600,
  };
  const enc = new TextEncoder();
  const unsigned =
    b64UrlEncode(enc.encode(JSON.stringify(header))) +
    '.' +
    b64UrlEncode(enc.encode(JSON.stringify(claims)));

  const key = await crypto.subtle.importKey(
    'pkcs8',
    pemToBinary(sa.private_key),
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const signature = await crypto.subtle.sign(
    'RSASSA-PKCS1-v1_5',
    key,
    enc.encode(unsigned)
  );
  const jwt = unsigned + '.' + b64UrlEncode(signature);

  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: jwt,
    }),
  });
  if (!res.ok) {
    const text = (await res.text()).slice(0, 200);
    throw new Error('oauth_failed: ' + res.status + ' ' + text);
  }
  const tok = await res.json();
  if (!tok.access_token) throw new Error('oauth_failed: no access_token in response');
  cachedAccessToken = tok.access_token;
  cachedTokenExpiresAt = now + (tok.expires_in || 3600);
  return cachedAccessToken;
}

// ---------------------------------------------------------------------------
// v1.18.0 — Firebase ID token verification (audit S5/S6)
// ---------------------------------------------------------------------------
// Firebase ID tokens are RS256 JWTs signed with Google's rotating
// securetoken keys, published as a JWKS:
//   https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com
// WebCrypto imports a JWK natively, so verification needs no library.

// v1.19.11: the AUTH_GRACE_UNTIL_MS grace window that used to live here is
// REMOVED — /api/send and /api/turn now fail closed (401/403) for callers
// without a valid Firebase ID token. Both phones run v1.19.10+, which sends
// the Bearer token on every backend call.

let cachedJwks = null;
let cachedJwksAt = 0; // epoch ms
const JWKS_CACHE_MS = 60 * 60 * 1000; // 1 h

async function getJwks() {
  const now = Date.now();
  if (cachedJwks && now - cachedJwksAt < JWKS_CACHE_MS) return cachedJwks;
  const res = await fetch(
    'https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com'
  );
  if (!res.ok) throw new Error('jwks_fetch_failed: ' + res.status);
  const set = await res.json();
  if (!set || !Array.isArray(set.keys) || set.keys.length === 0) {
    throw new Error('jwks_empty');
  }
  cachedJwks = set;
  cachedJwksAt = now;
  return set;
}

function b64UrlDecodeToStr(s) {
  const b64 = s.replace(/-/g, '+').replace(/_/g, '/');
  const pad = b64.length % 4 === 0 ? '' : '='.repeat(4 - (b64.length % 4));
  const bin = atob(b64 + pad);
  const bytes = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
  return new TextDecoder().decode(bytes);
}

/**
 * Verify the caller's Firebase ID token.
 * Returns { ok: true, email, uid } or { ok: false, reason }.
 * Requires the service account (for the project id used in iss/aud).
 * v1.19.1: opts.requireEmail === false skips the email-claim requirement
 * for the PAIRING routes — anonymous tokens have no email but are still
 * valid, verified project identities (the routes bind polls to the uid).
 */
async function verifyIdToken(request, sa, opts) {
  const requireEmail = !opts || opts.requireEmail !== false;
  const header = request.headers.get('Authorization') || '';
  if (!header.toLowerCase().startsWith('bearer ')) {
    return { ok: false, reason: 'missing_token' };
  }
  const token = header.slice(7).trim();
  const parts = token.split('.');
  if (parts.length !== 3) return { ok: false, reason: 'malformed_token' };

  let h, p;
  try {
    h = JSON.parse(b64UrlDecodeToStr(parts[0]));
    p = JSON.parse(b64UrlDecodeToStr(parts[1]));
  } catch {
    return { ok: false, reason: 'malformed_token' };
  }
  if (!h || h.alg !== 'RS256' || !h.kid) return { ok: false, reason: 'bad_header' };
  if (!p || typeof p !== 'object') return { ok: false, reason: 'bad_claims' };

  const pid = sa.project_id;
  const issOk = p.iss === 'https://securetoken.google.com/' + pid ||
    p.iss === 'securetoken.google.com/' + pid;
  if (!issOk) return { ok: false, reason: 'bad_issuer' };
  if (p.aud !== pid) return { ok: false, reason: 'bad_audience' };
  const nowSec = Math.floor(Date.now() / 1000);
  if (typeof p.exp !== 'number' || p.exp < nowSec - 30) {
    return { ok: false, reason: 'expired' };
  }
  if (typeof p.iat !== 'number' || p.iat > nowSec + 300) {
    return { ok: false, reason: 'bad_iat' };
  }
  if (requireEmail && (!p.email || typeof p.email !== 'string')) {
    return { ok: false, reason: 'no_email_claim' };
  }
  if (!p.user_id && !p.sub) {
    return { ok: false, reason: 'no_subject' };
  }

  const set = await getJwks();
  const jwk = set.keys.find((k) => k.kid === h.kid);
  if (!jwk) {
    // Key rotated since our cache — force one refresh and retry once.
    cachedJwks = null;
    const fresh = await getJwks();
    const jwk2 = fresh.keys.find((k) => k.kid === h.kid);
    if (!jwk2) return { ok: false, reason: 'unknown_key' };
    return await finishVerify(jwk2, parts, p);
  }
  return await finishVerify(jwk, parts, p);
}

async function finishVerify(jwk, parts, payload) {
  const key = await crypto.subtle.importKey(
    'jwk',
    jwk,
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
    false,
    ['verify']
  );
  const enc = new TextEncoder();
  const dataBytes = enc.encode(parts[0] + '.' + parts[1]);
  const sigBytes = b64UrlToBytes(parts[2]);
  const valid = await crypto.subtle.verify(
    'RSASSA-PKCS1-v1_5',
    key,
    sigBytes,
    dataBytes
  );
  if (!valid) return { ok: false, reason: 'bad_signature' };
  return { ok: true, email: payload.email || null, uid: payload.user_id || payload.sub || null };
}

function b64UrlToBytes(s) {
  const b64 = s.replace(/-/g, '+').replace(/_/g, '/');
  const pad = b64.length % 4 === 0 ? '' : '='.repeat(4 - (b64.length % 4));
  const bin = atob(b64 + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

// ---------------------------------------------------------------------------
// v1.18.0 — in-memory rate limiting (per isolate, best-effort)
// ---------------------------------------------------------------------------

const rateBuckets = new Map(); // key -> array of epoch-ms timestamps

function allowRequest(key, limit, windowMs) {
  const now = Date.now();
  const arr = rateBuckets.get(key) || [];
  while (arr.length && now - arr[0] > windowMs) arr.shift();
  if (arr.length >= limit) return false;
  arr.push(now);
  rateBuckets.set(key, arr);
  // Opportunistic cleanup so the map cannot grow forever.
  if (rateBuckets.size > 500) {
    for (const [k, v] of rateBuckets) {
      if (!v.length || now - v[v.length - 1] > windowMs * 4) rateBuckets.delete(k);
    }
  }
  return true;
}

const SEND_LIMIT = 30;      // per 5 min per identity
const SEND_WINDOW_MS = 5 * 60 * 1000;
const TURN_LIMIT = 20;      // per 5 min per identity
// v1.19.11: ANON_LIMIT (the shared grace-window bucket) was removed together
// with the grace window — every caller is now an authenticated identity.

// ---------------------------------------------------------------------------
// Firestore REST helpers
// ---------------------------------------------------------------------------

function fsBase(projectId) {
  return (
    'https://firestore.googleapis.com/v1/projects/' +
    encodeURIComponent(projectId) +
    '/databases/(default)/documents'
  );
}

/** Firestore REST value wrapper -> plain JS value. */
function unwrapValue(v) {
  if (!v || typeof v !== 'object') return undefined;
  if ('nullValue' in v) return null;
  if ('stringValue' in v) return v.stringValue;
  if ('integerValue' in v) return Number(v.integerValue);
  if ('doubleValue' in v) return Number(v.doubleValue);
  if ('booleanValue' in v) return v.booleanValue;
  if ('timestampValue' in v) return v.timestampValue; // RFC3339 string
  if ('arrayValue' in v) return (v.arrayValue.values || []).map(unwrapValue);
  if ('mapValue' in v) {
    const out = {};
    for (const [k, vv] of Object.entries(v.mapValue.fields || {})) out[k] = unwrapValue(vv);
    return out;
  }
  return undefined;
}

/** GET a document's fields, or null when it does not exist. */
async function fsGetDoc(projectId, token, path) {
  const res = await fetch(fsBase(projectId) + '/' + path, {
    headers: { Authorization: 'Bearer ' + token },
  });
  if (res.status === 404) return null;
  if (!res.ok) {
    throw new Error('firestore_get_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
  const doc = await res.json();
  const fields = {};
  for (const [k, v] of Object.entries(doc.fields || {})) fields[k] = unwrapValue(v);
  return fields;
}

/** PATCH selected fields (raw REST-wrapped values: {stringValue: ...} etc). */
async function fsPatchFields(projectId, token, path, fields) {
  const mask = Object.keys(fields)
    .map((f) => 'updateMask.fieldPaths=' + encodeURIComponent(f))
    .join('&');
  const res = await fetch(fsBase(projectId) + '/' + path + '?' + mask, {
    method: 'PATCH',
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ fields }),
  });
  if (!res.ok) {
    throw new Error('firestore_patch_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
}

/**
 * v1.19.1 — run a Firestore structured query (equality filters only in our
 * usage, so the auto single-field indexes serve it — no composite index
 * needed). Returns [{ id, fields }].
 */
async function fsRunQuery(projectId, token, structuredQuery) {
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' +
      encodeURIComponent(projectId) +
      '/databases/(default)/documents:runQuery',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify({ structuredQuery }),
    }
  );
  if (!res.ok) {
    throw new Error('firestore_query_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
  const rows = await res.json();
  const out = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    if (row && row.document && row.document.name) {
      const fields = {};
      for (const [k, v] of Object.entries(row.document.fields || {})) {
        fields[k] = unwrapValue(v);
      }
      out.push({ id: row.document.name.split('/').pop(), fields });
    }
  }
  return out;
}

/**
 * v1.19.2 — DELETE a document (used by the TTL cron sweep). 404 counts as
 * success (already gone). Throws on anything else so the sweep can count it.
 */
async function fsDeleteDoc(projectId, token, path) {
  const res = await fetch(fsBase(projectId) + '/' + path, {
    method: 'DELETE',
    headers: { Authorization: 'Bearer ' + token },
  });
  if (!res.ok && res.status !== 404) {
    throw new Error('firestore_delete_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
  return res.ok;
}

// ---------------------------------------------------------------------------
// v1.19.2 CRON — TTL cleanup (moved from Firebase Functions; billing-free)
// ---------------------------------------------------------------------------
// The GCP project has NO billing account (no card), so Firebase Functions
// can never be deployed (Function builds need Artifact Registry + Cloud
// Build + Cloud Run, all Blaze-only). The scheduledTtlCleanup job moves
// HERE instead: a plain Worker Cron Trigger — free on the Workers free
// plan, uses the SAME service account the fetch handler already holds, and
// the SA path BYPASSES the Firestore rules (works before AND after the
// locked-rules deploy).
//
//   every 30 min: delete /signals docs with expiresAt < now (fallback:
//   createdAt < now-26h for docs without expiresAt) and /rt_sessions docs
//   older than 2 h — batched at 100 per run per collection so a burst can
//   never blow the 30 s CPU budget; the next run continues the sweep.
// ---------------------------------------------------------------------------

const TTL_SIGNAL_MS = 26 * 60 * 60 * 1000; // 24 h doc TTL + 2 h slack
const TTL_RT_SESSION_MS = 2 * 60 * 60 * 1000; // sessions live <= 10 min
const TTL_BATCH_LIMIT = 100;

async function ttlSweepCollection(pid, token, collection, primary, fallback) {
  // primary/fallback: { field, cutoffIso } — the fallback ONLY runs when the
  // primary QUERY itself errors (never when it merely returns empty), and it
  // carries its OWN cutoff so a "delete old docs" rule can never become
  // "delete everything". Mirrors the retired Functions job's behavior.
  const mkQuery = (q) => ({
    from: [{ collectionId: collection }],
    where: {
      fieldFilter: {
        field: { fieldPath: q.field },
        op: 'LESS_THAN',
        value: { timestampValue: q.cutoffIso },
      },
    },
    limit: TTL_BATCH_LIMIT,
  });
  let rows;
  try {
    rows = await fsRunQuery(pid, token, mkQuery(primary));
  } catch (e) {
    console.warn('ttl(' + collection + ') primary sweep failed:', e && e.message);
    if (!fallback) return 0;
    rows = await fsRunQuery(pid, token, mkQuery(fallback));
  }
  let deleted = 0;
  for (const r of rows) {
    try {
      if (await fsDeleteDoc(pid, token, collection + '/' + encodeURIComponent(r.id))) deleted++;
    } catch (e) {
      console.warn('ttl delete ' + collection + '/' + r.id + ' failed:', e && e.message);
    }
  }
  return deleted;
}

async function ttlSweep(env) {
  const sa = serviceAccount(env);
  if (!sa) {
    console.warn('ttl: SERVICE_ACCOUNT not configured — sweep skipped');
    return;
  }
  const token = await getAccessToken(sa);
  const pid = sa.project_id;
  const now = Date.now();
  let signalsDeleted = 0;
  let sessionsDeleted = 0;
  try {
    // signals: createdAt older than 26 h (24 h doc TTL + 2 h slack);
    // fallback expiresAt < now for old docs that lack createdAt.
    signalsDeleted = await ttlSweepCollection(
      pid, token, 'signals',
      { field: 'createdAt', cutoffIso: new Date(now - TTL_SIGNAL_MS).toISOString() },
      { field: 'expiresAt', cutoffIso: new Date(now).toISOString() }
    );
  } catch (e) {
    console.warn('ttl signals sweep failed:', e && e.message);
  }
  try {
    // rt_sessions: a session lives <= 10 min; 2 h covers every clock skew +
    // the kid's delete-on-end path. updatedAt is the same cutoff fallback.
    sessionsDeleted = await ttlSweepCollection(
      pid, token, 'rt_sessions',
      { field: 'createdAt', cutoffIso: new Date(now - TTL_RT_SESSION_MS).toISOString() },
      { field: 'updatedAt', cutoffIso: new Date(now - TTL_RT_SESSION_MS).toISOString() }
    );
  } catch (e) {
    console.warn('ttl rt_sessions sweep failed:', e && e.message);
  }
  if (signalsDeleted || sessionsDeleted) {
    console.log(
      'TTL cleanup: ' + signalsDeleted + ' signal(s), ' +
        sessionsDeleted + ' rt_session(s) removed'
    );
  }
}

// ---------------------------------------------------------------------------
// Handler
// ---------------------------------------------------------------------------

function json(obj, status) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function extractFcmError(text) {
  try {
    const parsed = JSON.parse(text);
    return (parsed.error && parsed.error.message) || null;
  } catch {
    return null;
  }
}

/** Parse env.SERVICE_ACCOUNT once per call (string or object). */
function serviceAccount(env) {
  const sa =
    typeof env.SERVICE_ACCOUNT === 'string'
      ? safeJsonParse(env.SERVICE_ACCOUNT)
      : env.SERVICE_ACCOUNT;
  if (!sa || !sa.project_id || !sa.client_email || !sa.private_key) return null;
  return sa;
}

function safeJsonParse(s) {
  try {
    return JSON.parse(s);
  } catch {
    return null;
  }
}

// ---------------------------------------------------------------------------
// /api/turn — short-lived Cloudflare Realtime TURN credentials
// ---------------------------------------------------------------------------

let cachedTurnBody = null;
let cachedTurnExpiresAt = 0; // epoch ms
const TURN_CRED_TTL_SEC = 43200; // 12 h
// 10 h isolate window (>= 2 h of life in every served credential; the
// response carries expiresAt so honest clients cache by REAL remaining life).
const TURN_CACHE_MS = 10 * 3600 * 1000;

async function handleTurn(request, env) {
  if (request.method !== 'GET' && request.method !== 'POST') {
    return json({ error: 'Method not allowed' }, 405);
  }
  // Compat header (v1.10.7-1.17.4 clients). v1.18.0+ clients also send the
  // Bearer token; that is the real gate — the header alone stops scanners.
  if (request.headers.get('x-turn-client') !== 'signal-alarm') {
    return json({ error: 'forbidden' }, 403);
  }

  const sa = serviceAccount(env);
  if (!sa) {
    return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  }
  if (!env.TURN_KEY_ID || !env.CF_API_TOKEN) {
    return json({ error: 'turn_not_configured' }, 503);
  }

  // v1.18.0 (audit S5): verify the caller. v1.19.11: the grace window is
  // GONE — every caller without a valid token is refused (both phones run
  // v1.19.10+, which always sends the Bearer token).
  const verdict = await verifyIdToken(request, sa).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) {
    return json({ error: 'unauthorized: ' + verdict.reason }, 403);
  }
  // v1.19.11: OWNER_EMAIL is REQUIRED — a missing secret FAILS CLOSED with
  // 500 instead of silently accepting any token of this Firebase project.
  if (!env.OWNER_EMAIL) {
    return json({ error: 'owner_email_not_configured' }, 500);
  }
  if (String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
    return json({ error: 'forbidden: not the owner account' }, 403);
  }
  const identity = 'id:' + verdict.email;
  if (!allowRequest('turn/' + identity, TURN_LIMIT, SEND_WINDOW_MS)) {
    return json({ error: 'rate_limited' }, 429);
  }

  const now = Date.now();
  if (cachedTurnBody && cachedTurnExpiresAt > now) {
    return new Response(cachedTurnBody, {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    });
  }
  let res;
  try {
    res = await fetch(
      'https://rtc.live.cloudflare.com/v1/turn/keys/' +
        encodeURIComponent(env.TURN_KEY_ID) +
        '/credentials/generate-ice-servers',
      {
        method: 'POST',
        headers: {
          Authorization: 'Bearer ' + env.CF_API_TOKEN,
          'Content-Type': 'application/json',
        },
        body: JSON.stringify({ ttl: TURN_CRED_TTL_SEC }),
      }
    );
  } catch (e) {
    return json({ error: 'turn_generate_failed: ' + (e && e.message) }, 502);
  }
  if (!res.ok) {
    const text = (await res.text()).slice(0, 200);
    return json({ error: 'turn_generate_failed: ' + res.status + ' ' + text }, 502);
  }
  let data;
  try {
    data = await res.json();
  } catch {
    return json({ error: 'turn_bad_response' }, 502);
  }
  if (!data || !Array.isArray(data.iceServers) || data.iceServers.length === 0) {
    return json({ error: 'turn_bad_response' }, 502);
  }
  // expiresAt (epoch ms) = the mint timestamp + the credential TTL. Clients
  // (app v1.15.2+) cache by REAL remaining life — never past its death.
  cachedTurnBody = JSON.stringify({
    iceServers: data.iceServers,
    expiresAt: now + TURN_CRED_TTL_SEC * 1000,
  });
  cachedTurnExpiresAt = now + TURN_CACHE_MS;
  return new Response(cachedTurnBody, {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  });
}

// ---------------------------------------------------------------------------
// v1.19.1 /api/pair/* — DEVICE PAIRING CHANNEL
// ---------------------------------------------------------------------------
// With the locked Firestore rules live, a freshly installed kid phone
// (anonymous, unlinked) can neither write its devices/{id} registration nor
// read the account_link signal the owner sends it — Firestore is
// owner-account-only. These two routes are the ONLY things an unlinked
// phone can do, and they are exactly enough to get linked:
//   POST /api/pair/register — publish/refresh this device's registration
//        (incl. its RSA linkPublicKey) through the service account.
//   POST /api/pair/poll — fetch the pending account_link ciphertext
//        targeted at this device.
// Security model:
//   • Any VALID Firebase ID token of THIS project (anonymous included) —
//     verified against Google's JWKS like /api/send. No grace window:
//     these routes did not exist for old clients, so they fail closed.
//   • Polls are bound to the anonymous uid that last registered the device
//     doc (pairAnonUid) — a different session cannot fetch another phone's
//     link payload.
//   • The credentials never travel in the clear: the payload is
//     RSA-2048/OAEP ciphertext the OWNER encrypted to the device's
//     published public key. This worker relays ciphertext only.
//   • Register validates every field against a strict whitelist + size
//     caps (the write happens with the service account, which BYPASSES the
//     Firestore rules — so this code IS the rules for this path).
//   • A link payload is served at most PAIR_SERVE_MAX times, then marked
//     failed; the 24 h signal TTL is the final backstop.

const PAIR_REG_LIMIT = 30;   // per 5 min per uid
const PAIR_POLL_LIMIT = 90;  // per 5 min per uid (client polls ~every 45 s)
// v1.19.4: raised 3 -> 10. The old budget of 3 was designed for a clean
// consume, but on an aggressive OEM (Vivo force-stop semantics) + a slow
// link the client's apply can die mid-sign-in AFTER a serve was counted —
// three killed attempts retired the link silently and the owner's phone
// showed "sent" forever with no feedback. The v1.19.4 client also spaces
// failed re-serves 5 minutes apart, so 10 serves = ~50 min of retry
// runway per send; the 24 h TTL remains the final backstop.
const PAIR_SERVE_MAX = 10;
const pairServeCounts = new Map(); // signalId -> serves (per isolate)
// v1.19.5: a linked device doc whose lastSeen is older than this may be
// REBOUND by a fresh anonymous registration (self-healing reinstall /
// cleared-data / revoked-session recovery). A linked phone that is alive
// on the account refreshes lastSeen every <=15 min through its DIRECT
// heartbeat (allowed by the rules), so a doc this stale means the linked
// session is truly gone and the phone asking to register is the real one.
// Freshly-linked docs are still refused exactly as before, so an attacker
// who somehow knows a deviceId cannot use this channel to take over a
// HEALTHY linked phone.
const PAIR_REBIND_STALE_MS = 30 * 60 * 1000;
// v1.19.5: pair/poll stamps devices.lastPollAt at most this often per doc
// (write amplification guard; the client polls every 45-55 s).
const PAIR_POLL_STAMP_MS = 5 * 60 * 1000;
const pairPollStamps = new Map(); // deviceId -> last stamp epoch ms (per isolate)

/** Verify a pairing-route caller: valid project token, any provider. */
async function pairIdentity(request, env) {
  const sa = serviceAccount(env);
  if (!sa) return { error: json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500) };
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok || !verdict.uid) {
    return { error: json({ error: 'unauthorized: ' + (verdict.reason || 'no_uid') }, 401) };
  }
  return { sa, uid: verdict.uid };
}

/** Valid timestamp string (RFC3339) or null. */
function parseTs(v) {
  if (typeof v !== 'string' || v.length > 40) return null;
  const t = Date.parse(v);
  return Number.isFinite(t) ? new Date(t).toISOString() : null;
}

async function handlePairRegister(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const id = await pairIdentity(request, env);
  if (id.error) return id.error;
  if (!allowRequest('pairreg/' + id.uid, PAIR_REG_LIMIT, SEND_WINDOW_MS)) {
    return json({ error: 'rate_limited' }, 429);
  }

  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  if (!body || typeof body !== 'object') return json({ error: 'Invalid body' }, 400);

  // ---- strict whitelist validation (this code is the rule set) ----
  const deviceId = body.deviceId;
  if (!deviceId || typeof deviceId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(deviceId)) {
    return json({ error: 'Invalid deviceId' }, 400);
  }
  const str = (v, max) => (typeof v === 'string' && v.length <= max ? v : null);
  const deviceName = str(body.deviceName, 120) ?? '';
  const fcmToken = str(body.fcmToken, 4096) ?? '';
  const ownerUid = str(body.ownerUid, 128) ?? '';
  const platform = str(body.platform, 40) ?? 'android';
  const appVersion = str(body.appVersion, 40) ?? '';
  const appType = body.appType === 'kid' || body.appType === 'full' ? body.appType : null;
  const net = str(body.net, 20) ?? '';
  const wifi = str(body.wifi, 64) ?? '';
  const linkPublicKey = str(body.linkPublicKey, 1000) ?? '';
  if (linkPublicKey && !/^[A-Za-z0-9+/=\r\n]+$/.test(linkPublicKey)) {
    return json({ error: 'Invalid linkPublicKey' }, 400);
  }
  let perm = null;
  if (body.perm != null) {
    if (typeof body.perm !== 'object' || Array.isArray(body.perm)) {
      return json({ error: 'Invalid perm' }, 400);
    }
    const keys = Object.keys(body.perm);
    if (keys.length > 24) return json({ error: 'Invalid perm' }, 400);
    const clean = {};
    for (const k of keys) {
      if (k.length > 24 || typeof body.perm[k] !== 'boolean') {
        return json({ error: 'Invalid perm' }, 400);
      }
      clean[k] = body.perm[k];
    }
    perm = clean;
  }
  let batt = null;
  if (body.batt != null) {
    if (typeof body.batt !== 'number' || !Number.isInteger(body.batt) || body.batt < -1 || body.batt > 100) {
      return json({ error: 'Invalid batt' }, 400);
    }
    batt = body.batt;
  }
  const chg = typeof body.chg === 'boolean' ? body.chg : null;

  try {
    const token = await getAccessToken(id.sa);
    const pid = id.sa.project_id;
    const path = 'devices/' + encodeURIComponent(deviceId);
    const existing = await fsGetDoc(pid, token, path);
    // v1.19.11 REBIND MARKER: true when this registration takes over a
    // STALE LINKED doc (the self-healing rebind path). The doc then carries
    // `rebindAt` so the OWNER app can show a warning card ("this device was
    // re-registered from a different install — was that you?"). This is the
    // chosen mitigation for the rebind window: it does NOT block anything
    // (a block would re-brick legitimate reinstalls), it just makes every
    // takeover VISIBLE to the only person who can judge it. The kid app
    // never reads or shows this field — the warning is owner-side only.
    let rebind = false;
    // GUARD: an ALREADY-LINKED device doc must not be overwritten through
    // the anonymous pairing channel — otherwise an attacker who knows a
    // deviceId could swap its linkPublicKey/fcmToken and wait for the owner
    // to re-link (credential theft) or silently kill its push channel
    // (DoS). A linked phone that is ALIVE refreshes lastSeen every <=15 min
    // through its direct heartbeat, so a fresh linked doc is refused.
    //
    // v1.19.5 SELF-HEALING REBIND: the old hard 409 bricked a phone whose
    // link once succeeded and whose session later died (reinstall, data
    // clear, password change revoking the kid session): register refused
    // -> pairAnonUid + linkPublicKey froze on the OLD anonymous session ->
    // every poll 409'd forever -> the owner could send links all day and
    // the phone could never pick one up (the "app open, latest version,
    // still not linking" trap). Now: when the linked doc has gone STALE
    // (lastSeen older than PAIR_REBIND_STALE_MS), the registration is
    // accepted and the doc rebinds to the caller (fresh pairAnonUid, fresh
    // linkPublicKey, accountLinked=false) — the phone becomes linkable
    // again with zero manual steps. The owner-side Link button + password
    // re-auth remains the only way credentials ever leave this project.
    if (existing && existing.accountLinked === true) {
      const seenMs = existing.lastSeen ? Date.parse(existing.lastSeen) : NaN;
      const stale = !Number.isFinite(seenMs) || Date.now() - seenMs >= PAIR_REBIND_STALE_MS;
      if (!stale) {
        return json({ error: 'device_linked' }, 409);
      }
      console.log('pair/register: rebinding stale linked doc', deviceId);
      rebind = true;
    } else if (existing && existing.pairAnonUid && existing.pairAnonUid !== id.uid) {
      // v1.19.14 (audit M1): an UNLINKED doc re-registered by a DIFFERENT
      // anonymous session used to leave no marker at all — the linked+stale
      // path above stamps rebindAt, this path did not, so a takeover of a
      // still-pending entry was invisible to the owner. Stamp rebindAt for
      // parity: the owner's red card + "It was me" ack already handle the
      // flow, and the card shows on the pending entry itself (the owner's
      // device list includes not-yet-linked docs). A SAME-session
      // re-registration (the normal pending refresh — app restart while
      // still unlinked) keeps the same pairAnonUid and stamps nothing.
      // Needs the deviceId, so this is visibility for a knowledge holder,
      // not a new attack surface.
      console.log('pair/register: unlinked doc re-registered by a different session', deviceId);
      rebind = true;
    }
    const nowIso = new Date().toISOString();

    const fields = {
      deviceId: { stringValue: deviceId },
      deviceName: { stringValue: deviceName },
      fcmToken: { stringValue: fcmToken },
      ownerUid: { stringValue: ownerUid || id.uid },
      platform: { stringValue: platform },
      appVersion: { stringValue: appVersion },
      updatedAt: { timestampValue: nowIso },
      lastSeen: { timestampValue: nowIso },
      // Pairing identity + state are SERVER-DECIDED, never client-supplied:
      // the caller uid binds the doc, and a worker registration always
      // means "not on the account yet" (the owner re-links after reinstall
      // or password change — both need a fresh encrypted delivery anyway).
      pairAnonUid: { stringValue: id.uid },
      accountLinked: { booleanValue: false },
      linkedEmail: { stringValue: '' },
      linkedAt: { nullValue: null },
    };
    if (appType) fields.appType = { stringValue: appType };
    if (perm) {
      const pf = {};
      for (const [k, v] of Object.entries(perm)) pf[k] = { booleanValue: v };
      fields.perm = { mapValue: { fields: pf } };
    }
    if (batt != null) fields.batt = { integerValue: String(batt) };
    if (chg != null) fields.chg = { booleanValue: chg };
    if (net) fields.net = { stringValue: net };
    if (wifi) fields.wifi = { stringValue: wifi };
    if (linkPublicKey) fields.linkPublicKey = { stringValue: linkPublicKey };
    if (rebind) fields.rebindAt = { timestampValue: nowIso };
    if (!existing) {
      fields.createdAt = { timestampValue: parseTs(body.createdAt) || nowIso };
    }
    await fsPatchFields(pid, token, path, fields);
    return json({ success: true }, 200);
  } catch (error) {
    console.error('pair/register error:', error && error.message);
    return json({ error: (error && error.message) || 'internal_error' }, 500);
  }
}

async function handlePairPoll(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const id = await pairIdentity(request, env);
  if (id.error) return id.error;
  if (!allowRequest('pairpoll/' + id.uid, PAIR_POLL_LIMIT, SEND_WINDOW_MS)) {
    return json({ error: 'rate_limited' }, 429);
  }

  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const deviceId = body && body.deviceId;
  if (!deviceId || typeof deviceId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(deviceId)) {
    return json({ error: 'Invalid deviceId' }, 400);
  }

  try {
    const token = await getAccessToken(id.sa);
    const pid = id.sa.project_id;
    const device = await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(deviceId));
    if (!device) return json({ error: 'pair_not_registered' }, 404);
    if (device.pairAnonUid !== id.uid) {
      // Only the session that registered this device may fetch its link.
      return json({ error: 'pair_not_registered' }, 409);
    }

    // v1.19.5: OWNER-VISIBLE LIVENESS. Stamp devices.lastPollAt (throttled
    // to once per PAIR_POLL_STAMP_MS per doc) so the owner's Manage-devices
    // list can show "that phone IS asking for the account" vs a silent/
    // stale entry. Service-account write; the binding check above already
    // proved the caller owns this doc. Best-effort: a failed stamp must
    // never fail the poll itself.
    const lastStamp = pairPollStamps.get(deviceId) || 0;
    if (Date.now() - lastStamp > PAIR_POLL_STAMP_MS) {
      pairPollStamps.set(deviceId, Date.now());
      await fsPatchFields(pid, token, 'devices/' + encodeURIComponent(deviceId), {
        lastPollAt: { timestampValue: new Date().toISOString() },
      }).catch(() => {});
    }

    // Equality-only query -> served by auto single-field indexes (no
    // composite index needed). Newest of up to 5 candidates is picked in
    // JS below (a pending link is rare — retries after a failed consume).
    const rows = await fsRunQuery(pid, token, {
      from: [{ collectionId: 'signals' }],
      where: {
        compositeFilter: {
          op: 'AND',
          filters: [
            { fieldFilter: { field: { fieldPath: 'targetDeviceId' }, op: 'EQUAL', value: { stringValue: deviceId } } },
            { fieldFilter: { field: { fieldPath: 'type' }, op: 'EQUAL', value: { stringValue: 'account_link' } } },
            { fieldFilter: { field: { fieldPath: 'status' }, op: 'EQUAL', value: { stringValue: 'sent' } } },
          ],
        },
      },
      limit: 5,
    });
    const now = Date.now();
    let best = null;
    for (const r of rows) {
      if (!r.fields.payload || typeof r.fields.payload !== 'string' || !r.fields.payload) continue;
      if (r.fields.expiresAt && Date.parse(r.fields.expiresAt) < now) continue;
      const created = r.fields.createdAt ? Date.parse(r.fields.createdAt) : 0;
      if (!best || created > best.created) best = { id: r.id, payload: r.fields.payload, created };
    }
    if (!best) return json({ pending: false }, 200);

    const serves = (pairServeCounts.get(best.id) || 0) + 1;
    if (serves > PAIR_SERVE_MAX) {
      // Consumed too many times without the doc being deleted — the link
      // keeps failing client-side (e.g. password rotated between send and
      // consume, or the phone's apply keeps dying). Retire it so the owner's
      // list shows accountLinked=false and they can send a fresh one.
      pairServeCounts.delete(best.id);
      await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(best.id), {
        status: { stringValue: 'failed' },
        reason: { stringValue: 'link_serve_limit' },
        payload: { stringValue: '' },
      });
      return json({ pending: false, reason: 'serve_limit' }, 200);
    }
    pairServeCounts.set(best.id, serves);
    return json({ signalId: best.id, payload: best.payload, serve: serves }, 200);
  } catch (error) {
    console.error('pair/poll error:', error && error.message);
    return json({ error: (error && error.message) || 'internal_error' }, 500);
  }
}

// ---------------------------------------------------------------------------
// /api/send — FCM push for a signal doc
// ---------------------------------------------------------------------------

export default {
  // Cron Trigger (wrangler.toml [triggers]) — the TTL cleanup that used to
  // be a paid-plan Firebase Function. Fires every 30 min.
  async scheduled(controller, env, ctx) {
    ctx.waitUntil(
      ttlSweep(env).catch((e) => console.error('ttl sweep crashed:', e && e.message))
    );
  },

  async fetch(request, env) {
    const path = new URL(request.url).pathname.toLowerCase();
    if (path === '/api/turn' || path.endsWith('/turn')) {
      return handleTurn(request, env);
    }
    if (path === '/api/pair/register') {
      return handlePairRegister(request, env);
    }
    if (path === '/api/pair/poll') {
      return handlePairPoll(request, env);
    }
    if (request.method !== 'POST') {
      return json({ error: 'Method not allowed' }, 405);
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return json({ error: 'Missing signalId' }, 400);
    }
    const signalId = body && body.signalId;
    if (!signalId || typeof signalId !== 'string' || signalId.length > 128) {
      return json({ error: 'Missing signalId' }, 400);
    }
    // Basic shape guard (audit S6: request validation).
    if (!/^[A-Za-z0-9_-]{1,128}$/.test(signalId)) {
      return json({ error: 'Invalid signalId' }, 400);
    }

    const sa = serviceAccount(env);
    if (!sa) {
      return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
    }

    try {
      // v1.18.0 (audit S6): verify the caller's ID token BEFORE doing any
      // Firestore work. Knowing a signalId must not be enough. v1.19.11:
      // the grace window is GONE — fail closed for every bad/missing token.
      const verdict = await verifyIdToken(request, sa).catch((e) => ({
        ok: false,
        reason: 'verify_error: ' + (e && e.message),
      }));
      if (!verdict.ok) {
        return json({ error: 'unauthorized: ' + verdict.reason }, 401);
      }
      // v1.19.11: OWNER_EMAIL is REQUIRED — a missing secret FAILS CLOSED
      // with 500 instead of silently accepting any project token.
      if (!env.OWNER_EMAIL) {
        return json({ error: 'owner_email_not_configured' }, 500);
      }
      if (String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
        return json({ error: 'forbidden: not the owner account' }, 403);
      }
      const identity = 'id:' + verdict.email;
      if (!allowRequest('send/' + identity, SEND_LIMIT, SEND_WINDOW_MS)) {
        return json({ error: 'rate_limited' }, 429);
      }

      const token = await getAccessToken(sa);
      const pid = sa.project_id;

      const signal = await fsGetDoc(pid, token, 'signals/' + encodeURIComponent(signalId));
      if (!signal) return json({ error: 'Signal not found' }, 404);

      const targetDeviceId = signal.targetDeviceId;
      const device = targetDeviceId
        ? await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(targetDeviceId))
        : null;
      if (!device) {
        await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(signalId), {
          status: { stringValue: 'expired' },
          reason: { stringValue: 'device_not_found' },
        });
        return json({ error: 'Device not found' }, 404);
      }

      const fcmToken = device.fcmToken;
      if (!fcmToken) {
        // No token yet (fresh install mid-registration). Do NOT write
        // "failed" — the receiver's v1.10.1 catch-up still delivers this
        // signal on its next wake; a "failed" status would make the
        // catch-up skip it forever.
        return json({ success: false, deferred: true }, 202);
      }

      const createdAtMs = signal.createdAt ? Date.parse(signal.createdAt) : NaN;
      const fcmRes = await fetch(
        'https://fcm.googleapis.com/v1/projects/' + encodeURIComponent(pid) + '/messages:send',
        {
          method: 'POST',
          headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
          body: JSON.stringify({
            message: {
              token: fcmToken,
              android: {
                priority: 'HIGH',
                ttl: '86400s', // 24 h, matches the signal TTL (Duration JSON form)
              },
              data: {
                signalId: String(signalId),
                type: String(signal.type || 'message'),
                title: String(signal.title || ''),
                message: String(signal.message || ''),
                sender: String(signal.senderName || signal.senderUid || ''),
                ts: String(Number.isFinite(createdAtMs) ? createdAtMs : Date.now()),
              },
            },
          }),
        }
      );

      if (!fcmRes.ok) {
        const errText = await fcmRes.text();
        // Push-CHANNEL failure (invalid/rotated token, FCM hiccup) is NOT a
        // kid-side failure. Leave the status "sent" so the receiver's
        // catch-up can still deliver. Never write "failed" here.
        console.error('FCM send failed:', fcmRes.status, errText.slice(0, 300));
        // A permanently DEAD token (UNREGISTERED) failed every push forever
        // while the device doc kept advertising it. Clear the stored token —
        // the phone's next heartbeat registers a FRESH one. Transient errors
        // (quota, 5xx) leave the token alone.
        if (/UNREGISTERED/i.test(errText) ||
            (/INVALID_ARGUMENT/i.test(errText) && /token/i.test(errText))) {
          try {
            await fsPatchFields(pid, token, 'devices/' + encodeURIComponent(targetDeviceId), {
              fcmToken: { stringValue: '' },
            });
            console.warn('Cleared dead FCM token for device', targetDeviceId);
          } catch (e) {
            console.warn('token clear failed:', e && e.message);
          }
        }
        return json({ error: extractFcmError(errText) || 'fcm_send_failed: ' + fcmRes.status }, 500);
      }

      // v1.19.6 HONEST-STATUS FIX. This write used to say status='delivered'
      // the moment FCM ACCEPTED the message — but FCM accepting is not the
      // phone processing it (a force-stopped / frozen phone accepts and
      // queues the push for minutes to hours; ttl is 24 h). The premature
      // 'delivered' caused three measured bugs:
      //   1. account_link DEADLOCK: /api/pair/poll only serves
      //      status='sent' docs, so the instant 'delivered' made the link
      //      payload INVISIBLE to the very poll built to deliver it — the
      //      "app open, latest version, still not linking" trap.
      //   2. LIVE / LOCK / snapshot owner UI: "Phone picked it up…" while
      //      the phone was dead, and the v1.13.0 cold-wake retry loop
      //      stopped on the lie (phase left "sent"), defeating its whole
      //      purpose on frozen ROMs.
      // Now: ordinary signals get status='pushed' (unknown statuses map to
      // 'sent' in every client generation, so old apps are unaffected) and
      // the RECEIVER's own markSignalDelivered — written after actual
      // dispatch — is the only honest 'delivered'. account_link docs keep
      // status='sent' untouched (only a diagnostic pushedAt is stamped) so
      // the pairing poll can serve them.
      const pushPatch = { pushedAt: { timestampValue: new Date().toISOString() } };
      if (String(signal.type || '') !== 'account_link') {
        pushPatch.status = { stringValue: 'pushed' };
      }
      await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(signalId), pushPatch);

      return json({ success: true }, 200);
    } catch (error) {
      console.error('Error:', error && error.message);
      return json({ error: (error && error.message) || 'internal_error' }, 500);
    }
  },
};
