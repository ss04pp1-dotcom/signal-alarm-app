/**
 * signal-alarm-app — Cloudflare Worker push + TURN backend (v1.18.0)
 * ====================================================================
 * Routes:
 *   POST /api/send   {"signalId": "..."}  — FCM push for a signal doc
 *   GET  /api/turn   (or /turn)           — short-lived TURN relay credentials
 *   POST /api/pair/register               — (v1.19.1) pairing channel: publish
 *   POST /api/pair/poll                    — pairing channel: fetch account_link
 *   POST /api/pair/token  (v1.21.0)      — mint a role:"kid" custom token
 *   GET  /api/key?did=<deviceId>|all      — (v1.21.0) per-device media key
 *
 * v1.21.0 SECURITY ROLLOUT (fixes 1..4, ALL OBSERVATION MODE by default):
 *   • /api/pair/token mints a Firebase CUSTOM TOKEN {role:'kid', did} so a
 *     kid (sold-device) phone no longer needs to hold the shared owner
 *     account session. GATED: returns 503 until the operator flips the
 *     RULES_KID_READY wrangler var to '1' — swapping a session before the
 *     kid-aware Firestore rules are live would lock that phone out. It can
 *     only ever mint role:'kid' (devices with appType!='kid' are refused),
 *     never an owner-level token.
 *   • /api/key get-or-creates a 32-byte AES-256 media key PER DEVICE under
 *     config/media_key_{did} docs (atomic create via a Firestore commit
 *     exists:false precondition — two racing isolates converge on ONE key).
 *     A kid session may only fetch its OWN device's key; the owner session
 *     may fetch any / all. From v1.21.0 every NEW payload is "enc3:<keyId>:…"
 *     under that device's key, so a compromised kid phone can never decrypt
 *     another device's stored media even though the (already-deployed-shape)
 *     rules let kid sessions LIST the signals collection.
 *   • App Check: X-Firebase-AppCheck is verified when PRESENT on every
 *     route (invalid present token = 403). It becomes REQUIRED only when the
 *     ENFORCE_APP_CHECK wrangler var is '1' — flip that in rollout step 3,
 *     after every phone runs v1.21.0+.
 *     v1.23.33 (audit M-64): "every route" is finally TRUE — /api/send,
 *     /api/pair/register, /api/pair/poll and /api/pair/report used to skip
 *     the check entirely (only turn/pair-token/key had it).
 *   • /api/turn additionally accepts paired kid sessions (role:'kid' + did);
 *     /api/send stays owner-email-only (only the owner app ever calls it).
 *   • v1.21.2: /api/turn now verifies with requireEmail:false. The v1.21.0
 *     kid-acceptance branch was UNREACHABLE as written: verifyIdToken
 *     defaulted to requiring an email claim, so a kid ID token WITHOUT one
 *     (custom-token sessions may omit it) was 403'd as 'no_email_claim'
 *     BEFORE the role/did branch could run — realtime would have silently
 *     lost its TURN relay after the RULES_KID_READY swap. Now verification
 *     only checks signature/issuer/audience/expiry; the ownerOk/kidOk gate
 *     below decides identity. /api/send additionally hard-rejects kid
 *     sessions (a kid token that DOES carry the shared account's email
 *     must not pass the owner-email check on the push trigger).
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
// v1.23.11 SINGLE-FLIGHT: the cron pass now runs TWO jobs concurrently
// (ttlSweep + silenceWatchdog), and both mint a token on a cold isolate.
// The old check-then-fetch raced: both saw an empty cache, both signed a
// JWT, both hit oauth2.googleapis.com — a harmless but wasteful double
// mint (and it made the ttl-cron test's token-count assertion flaky).
// Memoizing the in-flight PROMISE collapses any number of concurrent
// callers into exactly one token fetch; the .finally keeps a failed mint
// retryable on the next call.
let inFlightTokenPromise = null;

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
  if (inFlightTokenPromise) return inFlightTokenPromise;
  inFlightTokenPromise = mintAccessToken(sa).finally(() => {
    inFlightTokenPromise = null;
  });
  return inFlightTokenPromise;
}

async function mintAccessToken(sa) {
  const now = Math.floor(Date.now() / 1000);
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
  // v1.21.0: surface the custom claims (if any) — /api/turn accepts paired
  // kid sessions, /api/key scopes kid requests to the did claim, and
  // /api/pair/token is bound to the calling uid. Custom-token claims land at
  // the TOP LEVEL of the ID token payload.
  return {
    ok: true,
    email: payload.email || null,
    uid: payload.user_id || payload.sub || null,
    role: payload.role || null,
    did: payload.did || null,
  };
}

function b64UrlToBytes(s) {
  const b64 = s.replace(/-/g, '+').replace(/_/g, '/');
  const pad = b64.length % 4 === 0 ? '' : '='.repeat(4 - (b64.length % 4));
  const bin = atob(b64 + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

/** v1.23.73 (audit BE-02/BE-03): the OWNER PROOF the read/media lanes were
 *  missing. verifyIdToken accepts ANY valid project identity — including
 *  ANONYMOUS ones that anyone holding the Firebase API key (baked into
 *  every APK) can mint — and the `role` custom claim exists only on
 *  paired-kid tokens, so "not a kid" used to slide straight into the
 *  owner branch of /api/read-bridge/get, /api/media/get and
 *  /api/media/delete (the exact /api/pair/token v1.21.4 audit-F4 bug
 *  class, reborn on the lanes that shipped later). The rules' model is
 *  the authority: owner == the ONE account whose email equals the
 *  OWNER_EMAIL secret. A missing secret fails CLOSED (the /api/send
 *  v1.19.11 discipline). */
function ownerEmailOk(verdict, env) {
  if (!env.OWNER_EMAIL) return false;
  return verdict.role !== 'kid' &&
    typeof verdict.email === 'string' && verdict.email !== '' &&
    verdict.email.toLowerCase() === String(env.OWNER_EMAIL).toLowerCase();
}

// ---------------------------------------------------------------------------
// v1.22.5 (audit) — rate limiting: cross-isolate KV counter + per-isolate map
// ---------------------------------------------------------------------------
// v1.18.0 shipped an in-memory sliding window (Map). Cloudflare Workers run
// many isolates per region, so the window was PER-ISOLATE: an attacker
// spraying requests could multiply the effective limit by the isolate count.
// The fix is a TWO-layer limiter:
//   1. Global fixed-window counter in Workers KV (env.RATE_LIMIT_KV), shared
//      by every isolate. KV is eventually consistent and the read-increment
//      is not atomic, so a short burst can still overshoot SLIGHTLY — but the
//      window is now global instead of per-isolate, which is what the audit
//      asked for. The key embeds the window number and expires after two
//      windows, so KV garbage-collects itself (no cron work).
//   2. The original per-isolate sliding window, still applied on top: it
//      tightens bursts within a single isolate and keeps the Worker fully
//      functional when the KV binding is absent (rate limits then degrade to
//      the old per-isolate behavior instead of erroring out).
// The KV binding is OPTIONAL on purpose: a wrangler.toml binding pointing at
// a namespace that does not exist would fail `wrangler deploy`, so the
// binding block ships commented out in wrangler.toml with the exact
// create+bind commands. Enable it by creating the namespace and uncommenting.

const rateBuckets = new Map(); // key -> array of epoch-ms timestamps (per isolate)

/** v1.23.33 (audit I-19): the RATE_LIMIT_KV failure is logged LOUDLY once
 *  per isolate, then quiet — the wrangler.toml binding ships with the
 *  __RATE_LIMIT_KV_ID__ placeholder and a manual deploy that skips the
 *  substitution silently ships a dead namespace (every KV op fails,
 *  rate limiting silently degrades to per-isolate). One loud line makes
 *  the dead binding visible in `wrangler tail` without per-request spam. */
let kvDeadLogged = false;

/** KV fixed-window gate. Returns true when the binding is absent.
 *
 *  v1.22.14 (audit C3): every KV operation is wrapped — a KV error (quota
 *  exhaustion, 429/500 from the KV edge, transient namespace issue) used to
 *  throw straight out of allowRequest and 500 EVERY route that rate-limits,
 *  turning a best-effort limiter into a hard full outage. Rate limiting is
 *  best-effort by design: on a KV failure we now FAIL OPEN (log + allow)
 *  and keep serving; the per-isolate in-memory bucket below still applies.
 *
 *  Round 2 fix (backend#6): the fixed window admitted a 2x BURST at the
 *  window boundary — a client could spend its whole budget in the last
 *  seconds of window N and a fresh whole budget in the first seconds of
 *  N+1. The check now also reads the PREVIOUS window's counter and weighs
 *  it by its remaining overlap (1 -> 0 across the current window), the
 *  standard sliding-window-over-fixed-windows approximation: right after
 *  the boundary the previous budget still counts (almost) in full, and it
 *  decays linearly as the window advances. The previous window's key is
 *  still inside its 2-window TTL, so the read is cheap and consistent. */
async function kvAllowRequest(env, key, limit, windowMs) {
  const kv = env && env.RATE_LIMIT_KV;
  if (!kv) return true;
  try {
    const now = Date.now();
    const windowNo = Math.floor(now / windowMs);
    const kvKey = 'rl:' + key + ':' + windowNo;
    const current = parseInt((await kv.get(kvKey)) || '0', 10);
    const intoWindow = now - windowNo * windowMs; // 0 .. windowMs-1
    const prevWeight = 1 - intoWindow / windowMs; // 1 -> 0 across the window
    const prev = parseInt(
      (await kv.get('rl:' + key + ':' + (windowNo - 1))) || '0',
      10
    );
    if (current + prev * prevWeight >= limit) return false;
    // KV TTL minimum is 60 s; expire the counter one full window after it closes.
    const ttl = Math.max(60, Math.ceil((windowMs * 2) / 1000));
    await kv.put(kvKey, String(current + 1), { expirationTtl: ttl });
    return true;
  } catch (e) {
    if (!kvDeadLogged) {
      kvDeadLogged = true;
      console.error(
        'RATE_LIMIT_KV unusable — failing open. If this repeats, wrangler.toml ' +
          'still ships the __RATE_LIMIT_KV_ID__ placeholder (manual deploy skipped ' +
          'the substitution): create the namespace and paste the real id. (' +
          (e && e.message) + ')'
      );
    }
    return true;
  }
}

async function allowRequest(env, key, limit, windowMs) {
  // v1.23.33 (audit L-74): a route-GLOBAL ceiling now rides on top of the
  // per-identity buckets. The per-uid keys meant an attacker minting fresh
  // anonymous uids got a FRESH budget every time (the KV counter is keyed
  // by uid, and uid rotation is free). The two real phones cannot come
  // near 1000 req/5 min on any route; a flood hits the ceiling no matter
  // how many identities it rotates through. Still best-effort KV (no
  // atomic increment exists in KV — a Durable Object would be the strong
  // fix, documented as overkill for this deployment), and the in-memory
  // twin applies when the KV binding is absent.
  const route = key.split('/')[0];
  const globalKey = 'global/' + route;
  if (!(await kvAllowRequest(env, globalKey, ROUTE_GLOBAL_CEILING, windowMs))) return false;
  if (!memAllow(globalKey, ROUTE_GLOBAL_CEILING, windowMs)) return false;
  if (!(await kvAllowRequest(env, key, limit, windowMs))) return false;
  return memAllow(key, limit, windowMs);
}

/** Per-isolate sliding window (the in-memory half of [allowRequest]). */
function memAllow(key, limit, windowMs) {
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
// v1.23.33 (audit L-74): per-ROUTE global ceiling (see allowRequest).
const ROUTE_GLOBAL_CEILING = 1000; // per 5 min, cross-identity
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

/** GET a document's fields, or null when it does not exist.
 * [txnId] (v1.23.70, audit #4): when supplied, the read joins that
 * Firestore TRANSACTION's read-set (?transaction=) — the commit then
 * 409-conflicts if the doc moved between this read and the commit, which
 * is the entire point of the rt-bridge candidate-cap transaction. Without
 * it the read sat OUTSIDE the txn, the 409 could never fire, and the
 * < RT_BRIDGE_CAND_MAX check ran against a snapshot the commit never
 * validated (TOCTOU: only a hostile concurrent writer could exploit it,
 * but the transaction was theatre). */
async function fsGetDoc(projectId, token, path, txnId) {
  const q = txnId ? '?transaction=' + encodeURIComponent(txnId) : '';
  const res = await fetch(fsBase(projectId) + '/' + path + q, {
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

/** v1.23.55: create-or-replace a document (the SDK set() semantics — no
 *  updateMask, the given fields become the WHOLE doc; creates when the
 *  doc is absent). Used by /api/rec-bridge for the kid's idempotent
 *  recording chunk + meta writes. */
async function fsSetDoc(projectId, token, path, fields) {
  const res = await fetch(fsBase(projectId) + '/' + path, {
    method: 'PATCH',
    headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ fields }),
  });
  if (!res.ok) {
    throw new Error('firestore_set_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
}

/** v1.23.57 (full audit B-1): CREATE-ONLY document write — the commit
 *  carries currentDocument{exists:false} (the exact getOrCreateMediaKey
 *  pattern), so an EXISTING doc can never be replaced through this path.
 *  Returns true when the doc was created; false on 409 ALREADY_EXISTS
 *  (the caller decides whether that is an idempotent retry or an error).
 *  fsSetDoc above stays for genuinely replace-safe writes. */
async function fsCreateDocOnly(projectId, token, path, fields) {
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' +
      encodeURIComponent(projectId) + '/databases/(default)/documents:commit',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify({
        writes: [
          {
            update: {
              name: 'projects/' + encodeURIComponent(projectId) +
                '/databases/(default)/documents/' + path,
              fields,
            },
            currentDocument: { exists: false },
          },
        ],
      }),
    }
  );
  if (res.ok) return true;
  if (res.status === 409) return false; // ALREADY_EXISTS — never a replace
  throw new Error('firestore_create_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
}

/** v1.23.59 (RT-D): raw Firestore :commit — carries one or more Write
 * objects verbatim (update + updateMask + transform + currentDocument).
 * This is the only primitive that can express appendMissingElements (the
 * server-side arrayUnion the kid's candidate flush needs), and the only
 * one that can combine a field update with a transform in ONE atomic
 * write. Throws on any non-2xx (the caller maps to 500).
 * v1.23.61 (audit DA-4): optional [txnId] — a commit inside a
 * read-write transaction. Firestore rejects it with 409 when the doc
 * changed since the transaction's read, which is exactly the race the
 * merged-cap check used to lose (two concurrent batches both passed
 * < 128 against the same stale snapshot). */
async function fsCommitWrites(projectId, token, writes, txnId) {
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' +
      encodeURIComponent(projectId) + '/databases/(default)/documents:commit',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify(txnId ? { writes, transaction: txnId } : { writes }),
    }
  );
  if (!res.ok) {
    throw new Error('firestore_commit_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
}

/** v1.23.61 (audit DA-4): begin a Firestore read-write transaction and
 * return its id. Combined with [fsCommitWrites]'s txnId parameter this
 * makes read-then-write CAP decisions race-free: the commit only lands
 * when the doc is unchanged since the in-transaction read. Contention
 * surfaces as a 409 from :commit (the caller's catch maps it to the
 * honest 500 — the honest app, one writer per session doc, never
 * contends). */
async function fsBeginTransaction(projectId, token) {
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' +
      encodeURIComponent(projectId) + '/databases/(default)/documents:beginTransaction',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify({ options: { readWrite: {} } }),
    }
  );
  if (!res.ok) {
    throw new Error('firestore_begin_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  }
  const out = await res.json();
  if (!out || typeof out.transaction !== 'string' || !out.transaction) {
    throw new Error('firestore_begin_failed: no transaction id');
  }
  return out.transaction;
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
// v1.23.81 (the 2026-11-20 "Screenshot Snapshot 2 tar i upload problem"
// field round) — THE QUOTA-EXHAUSTED VERDICT.
//
// THE FIELD STATE (proven live with wrangler tail on the production Worker,
// 2026-11-20 04:09-04:20 UTC): EVERY Firestore operation the Worker attempted
// answered 429 RESOURCE_EXHAUSTED "Quota exceeded." — sig-bridge/pending
// queries, read-bridge/get document reads, sig-bridge/write's read-then-patch
// — while the phones sat on a "perfect network". The GCP project has NO
// billing account (documented in the cron header above), so Firestore rides
// the free Spark plan: 50K document READS per day, project-wide. The kid
// phone's always-on safety nets burn that budget by themselves:
//
//   * the degraded-channel 15 s pending poll — up to 50 docs returned per
//     pull (the query has no status filter), 5,760 polls/day at the
//     permanent-degraded cadence the BD-NAT phone lives in;
//   * the fallback LISTENER with NO limit() — every re-attach's initial
//     snapshot re-reads the whole day's doc set (Firestore bills the reads
//     even though the app skips the snapshot as history), and a flapping
//     channel re-attaches every ~30 s;
//   * the attach sweeps / heartbeat catch-ups riding the same 50-doc query.
//
// Once the daily read quota dies, EVERYTHING the field reported for days
// falls out: photo/screenshot uploads die inside the Worker's fsGetDoc (the
// write handler reads the doc first), delivered marks fail both lanes (the
// 2026-11-20 alarm re-ring disease), the owner's read-bridge rescue ladders
// hammer 429s, and commands survive only because FCM carries the full
// payload out-of-band. The old error mapping folded all of this into
// internal_error 500 — the app then told the owner "the relay's storage
// write failed … wait a few minutes", which for a DAILY quota is a lie: it
// heals at the quota reset (midnight US Pacific), not in minutes.
//
// THE MAP: a Firestore 429 (the fs helpers embed " 429 " + the body, which
// carries RESOURCE_EXHAUSTED / "Quota exceeded.") now answers as its own
// verdict — 429 { error: 'quota_exhausted' } — on every lane below, so the
// app can (a) back its polling off hard instead of hammering a dead quota,
// (b) skip doomed capture retries, and (c) tell the owner the truth. The
// read-amplification itself is cut app-side (the since-gated pending poll
// below + the listener/catch-up limits in SignalsListener) so the budget
// survives the day.
// ---------------------------------------------------------------------------
function fsQuotaExceeded(error) {
  const m = String((error && error.message) || '');
  return (
    m.includes(' 429 ') ||
    m.includes('RESOURCE_EXHAUSTED') ||
    m.includes('Quota exceeded')
  );
}

/** The honest catch-body for every fs-backed lane: quota → its own verdict,
 * anything else → the opaque internal_error the lane always answered. */
function fsErrorJson(error, lane) {
  if (fsQuotaExceeded(error)) {
    console.error(lane + ' error: Firestore daily quota exhausted (free plan) — reads refused until the Pacific-midnight reset');
    return json({ error: 'quota_exhausted' }, 429);
  }
  console.error(lane + ' error:', error && error.message);
  return json({ error: 'internal_error' }, 500);
}

// ---------------------------------------------------------------------------
// v1.23.82 (the D1 round) — THE SIGNAL INBOX ON D1.
//
// THE SPLIT ("kisu firestore kisu d1 e" — the owner's exact ask): the kid's
// HOT lanes move to a Cloudflare D1 database (free tier: 5M rows read /
// 100K rows written per day) while Firestore keeps the full documents —
// payloads (screenshots / photos / audio / reports), the owner's reads, the
// pairing channel and the Vercel backup all keep reading Firestore exactly
// as before. What moves:
//
//   * /api/sig-bridge/pending's query surface — the single biggest read
//     burner of the 2026-11-20 quota death (5,760 polls/day x up to 50
//     reads each on the BD-NAT phone). D1 rows are tiny (< ~3 KB): the
//     pending response NEVER echoes payload fields, so the inbox row only
//     ever carries dispatch-relevant meta.
//   * /api/signal/put (NEW, owner lane): one call = D1 inbox insert +
//     Firestore mirror + FCM HIGH-priority push with the full payload —
//     the "ami signal pathano matro app jegbe" path. The send path reads
//     the push token from the D1 devices mirror FIRST, so a dead Firestore
//     read quota can no longer kill command delivery.
//   * /api/sig-bridge/write + /api/send + /api/pair/register +
//     /api/dev-bridge/write mirror their meta into D1 so the inbox and the
//     token mirror stay current for every app generation.
//
// FALLBACK DOCTRINE (the RATE_LIMIT_KV / MEDIA_R2 rule): the SIGNAL_DB
// binding is OPTIONAL at runtime. Missing binding, missing table, or a D1
// error -> the caller falls back to the exact v1.23.81 Firestore behavior,
// so a permission gap or a D1 outage can never take a lane down.
// ---------------------------------------------------------------------------

/** True when the D1 binding exists (and the schema has been applied). */
function d1Available(env) {
  return !!(env && env.SIGNAL_DB);
}

/** INSERT a signal meta row (idempotent on signalId). Never throws —
 *  callers treat D1 as the optional fast lane. */
async function d1InsertSignal(env, s) {
  try {
    await env.SIGNAL_DB
      .prepare(
        'INSERT OR IGNORE INTO signals ' +
          '(signalId, targetDeviceId, type, title, message, senderName, status, createdAt, updatedAt, expiresAt) ' +
          'VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)'
      )
      .bind(
        s.signalId, s.targetDeviceId, s.type || '', s.title || '', s.message || '',
        s.senderName || null, s.status || null,
        s.createdAt || 0, s.updatedAt || s.createdAt || 0, s.expiresAt || null
      )
      .run();
    return true;
  } catch (e) {
    console.warn('d1InsertSignal failed (falling back to Firestore-only):', e && e.message);
    return false;
  }
}

/** Update a signal's meta (status / deliveredAt). Never throws. */
async function d1UpdateSignal(env, signalId, fields) {
  try {
    const sets = [];
    const vals = [];
    if (fields.status !== undefined) { sets.push('status = ?'); vals.push(fields.status); }
    if (fields.deliveredAt !== undefined) { sets.push('deliveredAt = ?'); vals.push(fields.deliveredAt); }
    if (fields.title !== undefined) { sets.push('title = ?'); vals.push(fields.title); }
    if (fields.message !== undefined) { sets.push('message = ?'); vals.push(fields.message); }
    if (fields.senderName !== undefined) { sets.push('senderName = ?'); vals.push(fields.senderName); }
    if (fields.type !== undefined) { sets.push('type = ?'); vals.push(fields.type); }
    if (!sets.length) return false;
    sets.push('updatedAt = ?');
    vals.push(Date.now());
    vals.push(signalId);
    await env.SIGNAL_DB
      .prepare('UPDATE signals SET ' + sets.join(', ') + ' WHERE signalId = ?')
      .bind(...vals)
      .run();
    return true;
  } catch (e) {
    console.warn('d1UpdateSignal failed:', e && e.message);
    return false;
  }
}

/** The pending poll's LIMIT-1 probe: the newest row's createdAt for the did
 *  (null when the inbox has no row for it). Never throws. */
async function d1NewestCreatedAt(env, did) {
  try {
    const res = await env.SIGNAL_DB
      .prepare('SELECT createdAt FROM signals WHERE targetDeviceId = ? ORDER BY createdAt DESC LIMIT 1')
      .bind(did)
      .first();
    return res ? Number(res.createdAt) || 0 : null;
  } catch (e) {
    console.warn('d1NewestCreatedAt failed:', e && e.message);
    return null;
  }
}

/** The pending poll's page: newest-first meta rows for the did. The shape
 *  EXACTLY matches the Firestore lane's response projection (createdAt is
 *  an ISO string — parsePendingList on the app side is shared). Never
 *  throws; null means "D1 unusable, use Firestore". */
async function d1PendingRows(env, did, limit) {
  try {
    const res = await env.SIGNAL_DB
      .prepare('SELECT signalId, type, title, message, senderName, createdAt, status FROM signals WHERE targetDeviceId = ? ORDER BY createdAt DESC LIMIT ?')
      .bind(did, limit)
      .all();
    const rows = (res && res.results) || [];
    return rows.map((r) => ({
      signalId: r.signalId,
      type: typeof r.type === 'string' ? r.type : '',
      title: typeof r.title === 'string' ? r.title : '',
      message: typeof r.message === 'string' ? r.message : '',
      senderName: typeof r.senderName === 'string' ? r.senderName : null,
      createdAt: r.createdAt ? new Date(Number(r.createdAt)).toISOString() : null,
      status: typeof r.status === 'string' ? r.status : null,
    }));
  } catch (e) {
    console.warn('d1PendingRows failed (falling back to Firestore):', e && e.message);
    return null;
  }
}

/** Upsert the devices mirror (the push-token source for /api/signal/put).
 *  Never throws; fcmToken null/undefined keeps the stored one. */
async function d1UpsertDevice(env, d) {
  try {
    await env.SIGNAL_DB
      .prepare(
        'INSERT INTO devices (deviceId, fcmToken, appType, deviceName, ownerUid, updatedAt) ' +
          'VALUES (?, ?, ?, ?, ?, ?) ' +
          'ON CONFLICT(deviceId) DO UPDATE SET ' +
          'fcmToken = COALESCE(excluded.fcmToken, devices.fcmToken), ' +
          'appType = COALESCE(excluded.appType, devices.appType), ' +
          'deviceName = COALESCE(excluded.deviceName, devices.deviceName), ' +
          'ownerUid = COALESCE(excluded.ownerUid, devices.ownerUid), ' +
          'updatedAt = excluded.updatedAt'
      )
      .bind(
        d.deviceId,
        d.fcmToken !== undefined ? d.fcmToken : null,
        d.appType !== undefined ? d.appType : null,
        d.deviceName !== undefined ? d.deviceName : null,
        d.ownerUid !== undefined ? d.ownerUid : null,
        Date.now()
      )
      .run();
    return true;
  } catch (e) {
    console.warn('d1UpsertDevice failed:', e && e.message);
    return false;
  }
}

/** Read the device's push token from the D1 mirror. Null = miss/absent
 *  (the caller falls to the Firestore devices doc). Never throws. */
async function d1GetDeviceToken(env, deviceId) {
  try {
    const res = await env.SIGNAL_DB
      .prepare('SELECT fcmToken FROM devices WHERE deviceId = ?')
      .bind(deviceId)
      .first();
    if (!res) return null;
    const t = res.fcmToken;
    return typeof t === 'string' && t.length > 0 ? t : null;
  } catch (e) {
    console.warn('d1GetDeviceToken failed:', e && e.message);
    return null;
  }
}

/** Round 2 fix (backend#4): drop a device row from the D1 mirror — the
 *  zombie sweep's Firestore-doc twin. Without this the mirror row (and its
 *  dead fcmToken, which /api/signal/put reads FIRST) outlived the doc
 *  forever. Never throws. */
async function d1DeleteDevice(env, deviceId) {
  try {
    await env.SIGNAL_DB
      .prepare('DELETE FROM devices WHERE deviceId = ?')
      .bind(deviceId)
      .run();
    return true;
  } catch (e) {
    console.warn('d1DeleteDevice failed:', e && e.message);
    return false;
  }
}

/** Map an unwrapped Firestore signal doc (fsGetDoc's product) to the D1
 *  inbox meta row — the /api/send mirror path (old-owner apps write
 *  Firestore directly; mirroring their signals keeps the kid's D1 pending
 *  complete during the upgrade window). */
function d1SignalMetaFromDoc(signalId, doc) {
  const createdAtMs = doc.createdAt ? Date.parse(doc.createdAt) || 0 : 0;
  const expiresAtMs = doc.expiresAt ? Date.parse(doc.expiresAt) || 0 : 0;
  return {
    signalId,
    targetDeviceId: String(doc.targetDeviceId || ''),
    type: typeof doc.type === 'string' ? doc.type : '',
    title: typeof doc.title === 'string' ? doc.title : '',
    message: typeof doc.message === 'string' ? doc.message : '',
    senderName: typeof doc.senderName === 'string' ? doc.senderName : null,
    status: typeof doc.status === 'string' ? doc.status : null,
    createdAt: createdAtMs,
    expiresAt: expiresAtMs || null,
  };
}

/** The TTL cron's D1 half: delete inbox rows older than the cutoff.
 *  Never throws.
 *  Round 2 fix (backend#3): the old `createdAt > 0 AND` guard exempted
 *  every row mirrored from a createdAt-less (hostile/legacy) Firestore doc
 *  from /api/send — such rows outlived their 26 h retention FOREVER
 *  (unbounded inbox growth; the same docs' FS twins are swept by the
 *  tiers below). createdAt=0 means "age unknown"; the mirror row is
 *  best-effort metadata (honest rows always carry a real stamp), so
 *  pruning it with the rest is safe. The DELETE is also index-served now
 *  — see idx_signals_created in migrations/0001_init.sql (the composite
 *  (targetDeviceId, createdAt) index cannot serve a createdAt-only
 *  predicate, so the sweep used to full-scan the table every 30 min). */
async function d1SweepSignals(env, cutoffMs) {
  try {
    const res = await env.SIGNAL_DB
      .prepare('DELETE FROM signals WHERE createdAt < ?')
      .bind(cutoffMs)
      .run();
    return (res && res.meta && res.meta.changes) || 0;
  } catch (e) {
    console.warn('d1SweepSignals failed:', e && e.message);
    return 0;
  }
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
//   every 30 min: delete /signals docs older than 26 h by createdAt
//   (primary), or by expiresAt < now when that query ERRORS (docs whose
//   createdAt index is broken), or by updatedAt < now-26h as the last tier
//   (v1.23.33, audit L-75) — and /rt_sessions docs older than 2 h (createdAt
//   primary, updatedAt fallback). Batched at 100 per run per collection so
//   a burst can never blow the 30 s CPU budget; the next run continues the
//   sweep. A doc carrying NONE of the timestamps a tier queries is not
//   caught by any tier — the app always stamps createdAt on signal docs,
//   so only hostile writes could produce one (and the rules bound those).
// ---------------------------------------------------------------------------

const TTL_SIGNAL_MS = 26 * 60 * 60 * 1000; // 24 h doc TTL + 2 h slack
const TTL_RT_SESSION_MS = 2 * 60 * 60 * 1000; // sessions live <= 10 min
const TTL_BATCH_LIMIT = 100;

async function ttlSweepCollection(pid, token, collection, tiers) {
  // tiers: [{ field, cutoffIso }, ...] — each tier ONLY runs when the
  // PREVIOUS query itself ERRORED (never when it merely returns empty),
  // and every tier carries its OWN cutoff so a "delete old docs" rule can
  // never become "delete everything". Mirrors the retired Functions job's
  // behavior. v1.23.33 (audit L-75): generalized from the two-tier
  // primary/fallback pair to a chain, so signals can try
  // createdAt -> expiresAt -> updatedAt (a doc missing the first two used
  // to land in NO queue at all).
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
  let rows = null;
  for (const tier of tiers) {
    try {
      rows = await fsRunQuery(pid, token, mkQuery(tier));
      break;
    } catch (e) {
      console.warn('ttl(' + collection + ') ' + tier.field + ' sweep failed:', e && e.message);
    }
  }
  if (!rows) return 0;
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
  let zombiesDeleted = 0;
  try {
    // signals: createdAt older than 26 h (24 h doc TTL + 2 h slack);
    // fallback expiresAt < now for old docs that lack createdAt;
    // last resort updatedAt (v1.23.33, audit L-75).
    signalsDeleted = await ttlSweepCollection(
      pid, token, 'signals',
      [
        { field: 'createdAt', cutoffIso: new Date(now - TTL_SIGNAL_MS).toISOString() },
        { field: 'expiresAt', cutoffIso: new Date(now).toISOString() },
        { field: 'updatedAt', cutoffIso: new Date(now - TTL_SIGNAL_MS).toISOString() },
      ]
    );
  } catch (e) {
    console.warn('ttl signals sweep failed:', e && e.message);
  }
  try {
    // rt_sessions: a session lives <= 10 min; 2 h covers every clock skew +
    // the kid's delete-on-end path. updatedAt is the cutoff fallback.
    sessionsDeleted = await ttlSweepCollection(
      pid, token, 'rt_sessions',
      [
        { field: 'createdAt', cutoffIso: new Date(now - TTL_RT_SESSION_MS).toISOString() },
        { field: 'updatedAt', cutoffIso: new Date(now - TTL_RT_SESSION_MS).toISOString() },
      ]
    );
  } catch (e) {
    console.warn('ttl rt_sessions sweep failed:', e && e.message);
  }
  try {
    // v1.23.61 (audit DA-6): the zombie-device sweep — see
    // [zombieDeviceSweep] for the full rationale.
    zombiesDeleted = await zombieDeviceSweep(pid, token, now, env);
  } catch (e) {
    console.warn('zombie device sweep failed:', e && e.message);
  }
  // v1.23.61 (idea 5): the R2 media lane's TTL — R2 has no native
  // expiry, so the same cron pass lists and deletes objects older than
  // 7 days (bounded per run). No-op when the MEDIA_R2 binding is absent.
  try {
    await mediaR2Sweep(env);
  } catch (e) {
    console.warn('media r2 sweep failed:', e && e.message);
  }
  // v1.23.82 (the D1 round): the D1 inbox's TTL — same 26 h rule as the
  // Firestore signals sweep, one DELETE. No-op when SIGNAL_DB is absent.
  let d1Deleted = 0;
  if (d1Available(env)) {
    d1Deleted = await d1SweepSignals(env, now - TTL_SIGNAL_MS);
  }
  if (signalsDeleted || sessionsDeleted || zombiesDeleted || d1Deleted) {
    console.log(
      'TTL cleanup: ' + signalsDeleted + ' signal(s), ' +
        sessionsDeleted + ' rt_session(s), ' +
        zombiesDeleted + ' zombie device(s), ' +
        d1Deleted + ' D1 inbox row(s) removed'
    );
  }
}

/** v1.23.61 (audit DA-6) — THE ZOMBIE-DEVICE SWEEP.
 *
 * THE PROBLEM (live rollout data, 2026-11-16): the devices collection
 * carried a doc from the old I2302-as-kid era (v1.23.6, lastSeen 10 days
 * stale, accountLinked, a dead fcmToken) — it still appeared as a send
 * target in the owner's picker, and every signal aimed at it burned its
 * full push/queue lifecycle into a phone that no longer exists.
 *
 * THE RULES (both must hold — each alone is NOT enough):
 *   * lastSeen older than 30 DAYS: the kid heartbeat refreshes every
 *     ~15 min; the silence watchdog has naged the owner daily for the
 *     whole month before this sweep can touch the doc. A phone in a
 *     drawer for a vacation keeps its doc; a decommissioned one does not.
 *   * appType == 'kid': owner/full docs are NEVER swept — the owner
 *     phone is the control plane (its empty fcmToken is BY DESIGN: the
 *     owner sends, never receives; that is the audit's hygiene note, not
 *     a deletion criterion).
 *   * fcmToken missing or empty: /api/send's UNREGISTERED handler clears
 *     a dead token on the first push attempt after death, so a 30-day
 *     stale doc with an empty token has been confirmed unreachable by
 *     FCM ITSELF. A doc that still carries a token is left alone (a
 *     future send will clear it, and the next sweep catches it).
 *
 * A phone that returns after its doc was swept simply re-registers and
 * re-pairs (the same flow as a fresh install) — the 30-day gate makes
 * that a non-event for any monitored phone. */
const TTL_ZOMBIE_DEVICE_MS = 30 * 24 * 60 * 60 * 1000; // 30 days
const TTL_ZOMBIE_BATCH = 50;

async function zombieDeviceSweep(pid, token, now, env) {
  // Single-field auto-indexed query (the same discipline as the TTL
  // sweep — no composite index): devices with lastSeen < cutoff.
  const cutoffIso = new Date(now - TTL_ZOMBIE_DEVICE_MS).toISOString();
  const rows = await fsRunQuery(pid, token, {
    from: [{ collectionId: 'devices' }],
    where: {
      fieldFilter: {
        field: { fieldPath: 'lastSeen' },
        op: 'LESS_THAN',
        value: { timestampValue: cutoffIso },
      },
    },
    limit: TTL_ZOMBIE_BATCH,
  });
  let deleted = 0;
  for (const r of rows) {
    const f = r.fields || {};
    if (f.appType !== 'kid') continue;
    const tok = f.fcmToken;
    if (typeof tok === 'string' && tok.length > 0) continue;
    try {
      if (await fsDeleteDoc(pid, token, 'devices/' + encodeURIComponent(r.id))) {
        deleted++;
        console.warn('zombie sweep: removed 30-day-stale tokenless kid device doc', r.id);
        // Round 2 fix (backend#4): the D1 devices mirror row outlived the
        // doc — and /api/signal/put + /api/send read the mirror FIRST, so
        // the swept zombie's (dead) fcmToken kept being served to the push
        // lane forever. Drop the mirror row with the doc.
        if (d1Available(env)) await d1DeleteDevice(env, r.id);
      }
    } catch (e) {
      console.warn('zombie delete ' + r.id + ' failed:', e && e.message);
    }
  }
  return deleted;
}

// ---------------------------------------------------------------------------
// v1.23.11 SILENCE WATCHDOG — "the kid phone went quiet and nobody noticed"
// ---------------------------------------------------------------------------
// Owner request (2026-11-05): the pain was never Play Protect itself, it was
// FORGETTING to re-check the kid phone — a silently killed / disabled app
// looks exactly like a working one until the owner happens to open their
// app and sees "Offline". The kid app heartbeats every 15 min
// (devices.lastSeen — refreshed through the worker pairing channel too, so
// it stays fresh even under the locked rules). This cron — already firing
// every 30 min for the TTL sweep — now ALSO watches those heartbeats and
// pushes an alert to the owner phone when one goes stale.
//
// Rules:
//   * SILENT = appType 'kid' AND lastSeen older than 4 h. Any cause counts:
//     Play Protect disable, Vivo/EMUI battery kill, kid force-stop, phone
//     off, no network — exactly the "I forgot to check" scenarios.
//   * ONE alert per silence episode: the alert stamps silentAlertAt on the
//     device doc; the guard below skips while silentAlertAt >= lastSeen
//     (a fresh heartbeat moves lastSeen forward and re-arms the alert).
//   * While a phone STAYS silent, a re-alert at most every 24 h — a dead
//     phone nags daily until fixed instead of being forgotten again.
//   * The alert is an ordinary type:'message' FCM data push (the same
//     payload shape /api/send uses) to every full-flavor device holding an
//     fcmToken — the owner app already renders it (notification + History)
//     with ZERO app-side code. signalId is unique per alert so the owner's
//     dedupe ring always admits it.
//   * Single-field queries ONLY (lastSeen < cutoff, appType == 'full') so
//     the auto single-field indexes serve them — no composite index, same
//     discipline as the TTL sweep. Docs missing lastSeen are never matched
//     by the index (right: no data, no verdict). A device the owner removed
//     via "Manage devices" has no doc left, so it can never nag.
// ---------------------------------------------------------------------------

/** v1.23.75 (audit BE-04): how far AHEAD of the server clock a lastSeen
 * stamp may sit before it is treated as a BROKEN DEVICE CLOCK instead of
 * liveness (app <= v1.23.74 wrote the field with the phone's own wall
 * clock; auto-time-off phones stamped futures). Generous vs the ~15-min
 * heartbeat cadence + normal NTP skew. Used by the silence watchdog's
 * future-clock pass and the pairing rebind guard. */
const LASTSEEN_FUTURE_TOLERANCE_MS = 60 * 60 * 1000; // 1 h

const WATCHDOG_SILENCE_MS = 4 * 60 * 60 * 1000; // 4 h without a heartbeat
const WATCHDOG_REALERT_MS = 24 * 60 * 60 * 1000; // re-nag at most daily while dead
const WATCHDOG_STALE_LIMIT = 50;
const WATCHDOG_OWNER_LIMIT = 20;

/** v1.23.75 (audit BE-04): the push+stamp half of BOTH watchdog passes —
 *  mechanical extraction of the original inline block (behavior for the
 *  silence pass unchanged): FCM data push to every owner device, the
 *  v1.23.70 terminal-404 dead-owner-token clear, and the L-82
 *  two-attempt silentAlertAt stamp that only lands after at least one
 *  owner was reached. */
async function watchdogPushAndStamp(pid, token, owners, now, device, title, msg, logSuffix) {
  let pushed = 0;
  for (const o of owners) {
    const res = await fetch(
      'https://fcm.googleapis.com/v1/projects/' + encodeURIComponent(pid) + '/messages:send',
      {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
        body: JSON.stringify({
          message: {
            token: o.fields.fcmToken,
            android: { priority: 'HIGH', ttl: '86400s' },
            data: {
              // Unique per alert → the owner app's dedupe ring admits it.
              signalId: 'wd-' + device.id + '-' + now,
              type: 'message',
              title: title,
              message: msg,
              sender: 'Watchdog',
              ts: String(now),
            },
          },
        }),
      }
    );
    if (res.ok) {
      pushed++;
    } else {
      const errBody = (await res.text()).slice(0, 200);
      console.error('watchdog: FCM send failed:', res.status, errBody);
      // v1.23.70 (audit #23): a 404 from FCM v1 means the token is
      // GONE (app uninstalled / data wiped / token rotated without a
      // new registration). The old code only logged — the dead token
      // stayed in the doc, matched every future owner query, and
      // burned a doomed send + error line on every 30-min pass (log
      // spam, and an owner whose ONLY phone died was permanently
      // unalertable with no trace). Delete the field (updateMask
      // without the value = field delete); the phone's next
      // FcmTokenRegistrar run re-stamps a live token, and the next
      // owner query skips the corpse. A transient 5xx NEVER lands
      // here — only the terminal 404 does.
      if (res.status === 404) {
        try {
          await fsCommitWrites(pid, token, [
            {
              update: {
                name:
                  'projects/' + encodeURIComponent(pid) +
                  '/databases/(default)/documents/devices/' +
                  encodeURIComponent(o.id),
                fields: {},
              },
              updateMask: { fieldPaths: ['fcmToken'] },
            },
          ]);
          console.warn(
            'watchdog: cleared a dead owner fcmToken (404 from FCM) on device ' + o.id
          );
        } catch (e) {
          console.error(
            'watchdog: dead-token clear failed for ' + o.id + ':',
            e && e.message
          );
        }
      }
    }
  }

  if (pushed > 0) {
    // Stamp the episode marker ONLY after at least one owner was reached —
    // a total push failure retries on the next cron pass instead of
    // silently swallowing the alert. v1.23.33 (audit L-82): the stamp now
    // RETRIES once — a single transient PATCH failure used to leave the
    // episode unrecorded, and the very next 30-min pass re-alerted the
    // owner for the SAME silence (double-alert).
    let stamped = false;
    for (let attempt = 1; attempt <= 2 && !stamped; attempt++) {
      try {
        await fsPatchFields(pid, token, 'devices/' + encodeURIComponent(device.id), {
          silentAlertAt: { timestampValue: new Date(now).toISOString() },
        });
        stamped = true;
      } catch (e) {
        console.warn(
          'watchdog: silentAlertAt stamp failed (attempt ' + attempt + ') for ' + device.id + ':',
          e && e.message
        );
      }
    }
    if (stamped) {
      console.log('watchdog: alerted owner for ' + device.id + ' (' + logSuffix + ')');
    }
  }
}

async function silenceWatchdog(env) {
  const sa = serviceAccount(env);
  if (!sa) {
    console.warn('watchdog: SERVICE_ACCOUNT not configured — skipped');
    return;
  }
  const token = await getAccessToken(sa);
  const pid = sa.project_id;
  const now = Date.now();

  // 1) Stale device docs (single-field, auto-indexed).
  let staleRows;
  try {
    staleRows = await fsRunQuery(pid, token, {
      from: [{ collectionId: 'devices' }],
      where: {
        fieldFilter: {
          field: { fieldPath: 'lastSeen' },
          op: 'LESS_THAN',
          value: { timestampValue: new Date(now - WATCHDOG_SILENCE_MS).toISOString() },
        },
      },
      limit: WATCHDOG_STALE_LIMIT,
    });
  } catch (e) {
    console.warn('watchdog: stale query failed:', e && e.message);
    return;
  }
  // v1.23.57 (full audit B-7): the caps above have no continuation — say
  // LOUDLY when one is hit so a growing fleet knows the alert pass was
  // partial (nondeterministic subset) instead of silently trusting it.
  if (staleRows.length >= WATCHDOG_STALE_LIMIT) {
    console.warn(
      'watchdog: stale-device query hit its ' + WATCHDOG_STALE_LIMIT +
        '-doc cap — this pass covered a PARTIAL set; raise the cap or page'
    );
  }
  const silentKids = staleRows.filter(
    (r) => r.fields && r.fields.appType === 'kid' && r.fields.lastSeen
  );

  // v1.23.75 (audit BE-04): the FUTURE-CLOCK pass. lastSeen rode the
  // phone's DEVICE clock until the v1.23.75 app (serverTimestamp() now);
  // a kid with auto-time off stamped dates AHEAD of the server, and such
  // docs can never match the stale query above — a dead phone with a fast
  // clock looked permanently fresh and this watchdog never fired. A
  // stamp beyond the tolerance is not liveness, it is a broken clock:
  // alert the owner to fix the phone's date & time (once the phone runs
  // the v1.23.75+ app, its next heartbeat re-stamps server time and the
  // doc drops out of this pass on its own).
  let futureKids = [];
  try {
    futureKids = (
      await fsRunQuery(pid, token, {
        from: [{ collectionId: 'devices' }],
        where: {
          fieldFilter: {
            field: { fieldPath: 'lastSeen' },
            op: 'GREATER_THAN',
            value: { timestampValue: new Date(now + LASTSEEN_FUTURE_TOLERANCE_MS).toISOString() },
          },
        },
        limit: WATCHDOG_STALE_LIMIT,
      })
    ).filter((r) => r.fields && r.fields.appType === 'kid' && r.fields.lastSeen);
  } catch (e) {
    console.warn('watchdog: future-clock query failed:', e && e.message);
  }

  if (!silentKids.length && !futureKids.length) return;

  // 2) The alert targets: full-flavor (owner) devices with a live token.
  let owners;
  try {
    owners = (
      await fsRunQuery(pid, token, {
        from: [{ collectionId: 'devices' }],
        where: {
          fieldFilter: {
            field: { fieldPath: 'appType' },
            op: 'EQUAL',
            value: { stringValue: 'full' },
          },
        },
        limit: WATCHDOG_OWNER_LIMIT,
      })
    ).filter((r) => r.fields && r.fields.fcmToken);
    if (owners.length >= WATCHDOG_OWNER_LIMIT) {
      console.warn(
        'watchdog: owner query hit its ' + WATCHDOG_OWNER_LIMIT +
          '-device cap — alerts went to a PARTIAL owner set'
      );
    }
  } catch (e) {
    console.warn('watchdog: owner query failed:', e && e.message);
    return;
  }
  if (!owners.length) {
    console.warn(
      'watchdog: ' + silentKids.length + ' silent / ' + futureKids.length +
        ' clock-broken kid device(s) but no owner phone with an FCM token — cannot alert'
    );
    return;
  }

  // 3) Alert each due silence exactly once per episode (+ daily re-nag).
  for (const r of silentKids) {
    const lastSeenMs = Date.parse(r.fields.lastSeen);
    if (!Number.isFinite(lastSeenMs)) continue;
    const alertedMs = r.fields.silentAlertAt ? Date.parse(r.fields.silentAlertAt) : 0;
    const alreadyAlertedThisEpisode =
      Number.isFinite(alertedMs) && alertedMs >= lastSeenMs;
    const reNagDue = Number.isFinite(alertedMs) && now - alertedMs >= WATCHDOG_REALERT_MS;
    if (alreadyAlertedThisEpisode && !reNagDue) continue;

    const label = String(r.fields.ownerLabel || r.fields.deviceName || r.id || 'Kid phone')
      .trim()
      .slice(0, 40) || 'Kid phone';
    const hours = Math.max(4, Math.round((now - lastSeenMs) / 3_600_000));
    const msg =
      label + ' silent for ' + hours + ' h — phone off / app killed / offline. Check the phone.';

    await watchdogPushAndStamp(
      pid, token, owners, now, r,
      'Kid phone silent', msg, 'silent ' + hours + ' h'
    );
  }

  // 4) v1.23.75 (audit BE-04): the FUTURE-CLOCK kids. A stamp ahead of the
  //    server clock beyond the tolerance carries no episode semantics (it
  //    never "moves forward" when the phone heartbeats — the clock itself
  //    is broken), so the daily re-nag budget alone applies.
  for (const r of futureKids) {
    const alertedMs = r.fields.silentAlertAt ? Date.parse(r.fields.silentAlertAt) : 0;
    if (Number.isFinite(alertedMs) && now - alertedMs < WATCHDOG_REALERT_MS) continue;
    const label = String(r.fields.ownerLabel || r.fields.deviceName || r.id || 'Kid phone')
      .trim()
      .slice(0, 40) || 'Kid phone';
    const aheadMin = Math.max(1, Math.round((Date.parse(r.fields.lastSeen) - now) / 60_000));
    const ahead = aheadMin >= 60 ? Math.round(aheadMin / 60) + ' h' : aheadMin + ' min';
    const msg =
      label + "'s clock is set AHEAD of real time by ~" + ahead +
      " — its 'last seen' time cannot be trusted and the silence alarm cannot " +
      'watch it. Check the phone (Settings, date & time, turn automatic date & ' +
      'time ON) or update the app on it.';
    await watchdogPushAndStamp(
      pid, token, owners, now, r,
      'Kid phone clock wrong', msg, 'clock ahead ~' + aheadMin + ' min'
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

/** Parse env.SERVICE_ACCOUNT once per ISOLATE (v1.23.33, audit L-78): the
 *  secret is immutable for the isolate's lifetime, so the old per-request
 *  JSON.parse of a multi-KB blob was pure waste on every route + cron tick. */
let cachedServiceAccount = null;
function serviceAccount(env) {
  if (cachedServiceAccount) return cachedServiceAccount;
  const sa =
    typeof env.SERVICE_ACCOUNT === 'string'
      ? safeJsonParse(env.SERVICE_ACCOUNT)
      : env.SERVICE_ACCOUNT;
  if (!sa || !sa.project_id || !sa.client_email || !sa.private_key) return null;
  cachedServiceAccount = sa;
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
let cachedTurnExpiresAt = 0; // epoch ms — the credential's REAL death
// v1.23.17 (realtime post-mortem): the cache window is anchored to the
// MINT, never to the latest serve — see the mint block in handleTurn.
// (v1.23.33, audit L-78: the write-only cachedTurnMintedAt global that
// used to "track" this is gone; the local mintedAt already anchors both
// the served expiry and the cache window.)
const TURN_CRED_TTL_SEC = 43200; // 12 h
// 10 h isolate window counted FROM THE MINT (>= 2 h of true life in every
// served credential; the response carries the REAL expiresAt so honest
// clients cache by true remaining life).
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
  // v1.21.2: requireEmail:false — a paired kid session's ID token may carry
  // no email claim (custom-token sessions are not guaranteed one), and the
  // email requirement used to 403 those tokens HERE, before the kidOk
  // branch below could accept them. Realtime would have silently regressed
  // to STUN-only on carrier NATs after the pairing swap. Identity is still
  // decided strictly below: owner email match OR { role:'kid', did }.
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) {
    // v1.23.33 (audit L-76): 401 for a BAD/MISSING token (this is a
    // verification failure, not an identity refusal — matches /api/send,
    // /api/key and the pairing routes; 403 stays for valid-token-wrong-
    // identity below).
    return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  }
  // v1.19.11: OWNER_EMAIL is REQUIRED — a missing secret FAILS CLOSED with
  // 500 instead of silently accepting any token of this Firebase project.
  if (!env.OWNER_EMAIL) {
    return json({ error: 'owner_email_not_configured' }, 500);
  }
  // v1.21.0: accept the shared owner account OR a PAIRED KID session
  // (role:'kid' + did, minted by /api/pair/token). After pairing, a kid
  // phone has no email claim — without this branch its realtime sessions
  // would lose the TURN relay and silently regress to STUN-only.
  const kidOk = verdict.role === 'kid' && !!verdict.did;
  const ownerOk = verdict.email &&
    String(verdict.email).toLowerCase() === String(env.OWNER_EMAIL).toLowerCase() &&
    // v1.21.4 (audit F2): kid sessions never count as the owner here — a
    // swapped kid token can carry the account's email claim (see /api/send
    // and /api/key). kidOk above is the only legitimate kid entry; both
    // paths grant the same TURN credentials anyway, this is consistency +
    // defense in depth.
    verdict.role !== 'kid';
  if (!ownerOk && !kidOk) {
    return json({ error: 'forbidden: not the owner account' }, 403);
  }
  // v1.21.4 (audit H): App Check is verified on /api/turn as well —
  // SECURITY.md already promised it ("a minted ID token alone no longer
  // gets TURN credentials") but this route never actually checked the
  // header. Verified when present, required once ENFORCE_APP_CHECK='1'.
  if (!(await appCheckOk(request, env))) {
    return json({ error: 'app_check_failed' }, 403);
  }
  const identity = kidOk ? 'did:' + verdict.did : 'id:' + verdict.email;
  if (!(await allowRequest(env, 'turn/' + identity, TURN_LIMIT, SEND_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }

  const now = Date.now();
  if (cachedTurnBody && cachedTurnExpiresAt > now) {
    return new Response(cachedTurnBody, {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    });
  }
  // v1.23.17: mintedAt anchors BOTH the served expiry and the cache window.
  const mintedAt = Date.now();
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
    // Round 2 fix (backend#8): the L-76 doctrine the Firestore lanes got
    // in v1.23.33 — the upstream fetch error text (URLs, transport detail)
    // used to ride straight to the caller. The detail goes to the log; the
    // caller gets the same opaque class as every other lane.
    console.error('turn generate failed:', e && e.message);
    return json({ error: 'turn_generate_failed' }, 502);
  }
  if (!res.ok) {
    const text = (await res.text()).slice(0, 200);
    // Round 2 fix (backend#8): same doctrine on the non-2xx body — the
    // Cloudflare API error text (account/credential detail) stays in the
    // log, never in the response.
    console.error('turn generate failed:', res.status, text);
    return json({ error: 'turn_generate_failed' }, 502);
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
  // expiresAt (epoch ms) = the MINT timestamp + the credential TTL — the
  // credential's REAL death, unchanged no matter how late in the cache
  // window this body is served. Clients (app v1.15.2+) cache by true
  // remaining life — never past its death.
  cachedTurnBody = JSON.stringify({
    iceServers: data.iceServers,
    expiresAt: mintedAt + TURN_CRED_TTL_SEC * 1000,
  });
  // v1.23.17: the cache dies 10 h after the MINT (not after the latest
  // serve): a credential is never served past mint+10h, so every holder
  // sees >= 2 h of true life, and the next request after that re-mints.
  cachedTurnExpiresAt = mintedAt + TURN_CACHE_MS;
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
// v1.22.6: link-apply failure reports (see handlePairReport). One report
// per failed apply; 30/5 min is generous headroom over the 45 s poll loop.
const PAIR_REPORT_LIMIT = 30; // per 5 min per uid
// v1.22.6: machine-readable failure codes the client may report. STRICT
// whitelist — nothing attacker-controlled ever lands in the signal doc.
const PAIR_REPORT_REASONS = new Set([
  'decrypt_failed', 'signin_failed', 'signin_rate_limited', 'signin_terminal',
  'apply_crash', 'anonymous_refused', 'foreign_origin', 'unknown',
]);
// v1.19.4: raised 3 -> 10. The old budget of 3 was designed for a clean
// consume, but on an aggressive OEM (Vivo force-stop semantics) + a slow
// link the client's apply can die mid-sign-in AFTER a serve was counted —
// three killed attempts retired the link silently and the owner's phone
// showed "sent" forever with no feedback. The v1.19.4 client also spaces
// failed re-serves 5 minutes apart, so 10 serves = ~50 min of retry
// runway per send; the 24 h TTL remains the final backstop.
// v1.23.57 (full audit B-5, documented limitation): this counter is
// PER-ISOLATE (the same class the v1.22.5 KV limiter fixed for
// allowRequest) — a kid's polls land on many isolates, so the effective
// serve budget is 10 x isolate count. NOT moved to KV: KV reads are
// eventually-consistent (>= 60 s propagation), so a KV counter would be
// approximate in exactly the same way while adding a binding dependency
// to the serve path. The 24 h TTL cron (createdAt tier) retires a
// stuck-failing link within 26 h regardless — the limit is a
// convenience retirement, not a security barrier.
const PAIR_SERVE_MAX = 10;
const pairServeCounts = new Map(); // signalId -> { n: serves, at: epoch ms } (per isolate)
// v1.19.5: a linked device doc whose lastSeen is older than this may be
// REBOUND by a fresh anonymous registration (self-healing reinstall /
// cleared-data / revoked-session recovery). A linked phone that is alive
// on the account refreshes lastSeen every <=15 min through its DIRECT
// heartbeat (allowed by the rules), so a doc this stale means the linked
// session is truly gone and the phone asking to register is the real one.
// Freshly-linked docs are still refused exactly as before, so an attacker
// who somehow knows a deviceId cannot use this channel to take over a
// HEALTHY linked phone.
//
// v1.23.32 (audit H-02): 30 min was only TWO missed 15-min heartbeats — a
// kid phone in Doze overnight or one school day was trivially "stale",
// and anyone who knew the deviceId could take the pending link over the
// rebind path (the owner's next Link delivers the credentials to the
// attacker's key — credential theft). The default is now 6 h: still far
// beyond any heartbeat cadence, and an overnight-dead phone recovers the
// next morning. Per-deployment override: PAIR_REBIND_STALE_MS env var (ms).
const PAIR_REBIND_STALE_MS = 6 * 60 * 60 * 1000;
// v1.23.32 (audit H-02): the freshly-linked guard the v1.19.5 comment
// always described but the code never implemented — a doc linked within
// this window is NEVER rebound, however stale lastSeen looks. The
// highest-value theft window is right after the owner links a phone: a
// Doze gap there must not hand the pending slot to a knowledge holder.
// The owner's Manage-devices delete stays the manual recovery for a
// genuinely bricked fast reinstall.
const PAIR_REBIND_MIN_LINK_AGE_MS = 2 * 60 * 60 * 1000;
// v1.23.77 (deep-audit P1-1): the UNLINKED-pending takeover gate. Until now
// an unlinked pending doc could be taken over by ANY other anonymous session
// the instant it existed — while the real phone was still alive and
// heartbeating — so an attacker who knew the deviceId could swap the
// pairAnonUid + linkPublicKey and the owner's next Link tap delivered the
// account credentials to the attacker's key (the advisory rebindAt card
// only showed it afterwards). Now: a pending doc whose holder stamped
// liveness (lastSeen, falling back to createdAt) inside this window is
// NEVER taken over by a different session. The pending holder re-registers
// every <=15 min, so a LIVING phone keeps its doc inside the window; a
// genuinely dead/reinstalled one ages out and the next register (its own
// presence tick, ~15 min) heals the doc. Per-deployment override:
// PAIR_PENDING_TAKEOVER_MIN_AGE_MS env var (ms).
const PAIR_PENDING_TAKEOVER_MIN_AGE_MS = 10 * 60 * 1000;
// v1.23.77 (deep-audit P1-1): after ANY pending-doc takeover, a FURTHER
// different-session takeover inside this window is refused — no rapid
// flip-flop between competing sessions. Per-deployment override:
// PAIR_PENDING_REBIND_COOLDOWN_MS env var (ms).
const PAIR_PENDING_REBIND_COOLDOWN_MS = 30 * 60 * 1000;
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
  // v1.21.4 (audits F4/M11): surface role/did/email so route handlers can
  // bind decisions to WHO is calling (account session vs paired kid vs
  // anonymous), not just to a valid uid.
  return {
    sa,
    uid: verdict.uid,
    role: verdict.role || null,
    did: verdict.did || null,
    email: verdict.email || null,
  };
}

/** Valid timestamp string (RFC3339) or null. */
function parseTs(v) {
  if (typeof v !== 'string' || v.length > 40) return null;
  const t = Date.parse(v);
  return Number.isFinite(t) ? new Date(t).toISOString() : null;
}

/** v1.23.32 (audit H-04, app-parity): "owner@gmail.com" -> "o•••@•••.com".
 *  The devices doc is a diagnostic hint, not a credential — enough to tell
 *  WHICH account, not enough to BE the account. Mirrors the Kotlin
 *  FirestoreRepository.maskEmail. */
function maskEmail(email) {
  if (typeof email !== 'string' || !email) return '';
  const at = email.indexOf('@');
  if (at <= 0) return '•';
  const local = email.slice(0, at);
  const domain = email.slice(at + 1);
  const localMasked = local.length <= 1 ? '•' : local.slice(0, 1) + '•••';
  const dot = domain.indexOf('.');
  const domainMasked = dot <= 0 ? '•••' : '•••' + domain.slice(dot);
  return localMasked + '@' + domainMasked;
}

async function handlePairRegister(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const id = await pairIdentity(request, env);
  if (id.error) return id.error;
  // v1.23.33 (audit M-63/M-64): App Check on the pairing channel too —
  // the header comment always claimed it; now register/poll/report all
  // actually check it (observation mode until ENFORCE_APP_CHECK='1').
  if (!(await appCheckOk(request, env))) {
    return json({ error: 'app_check_failed' }, 403);
  }
  if (!(await allowRequest(env, 'pairreg/' + id.uid, PAIR_REG_LIMIT, SEND_WINDOW_MS))) {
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

  // v1.23.33 (audit M-63): appType is SERVER-DECIDED for ANONYMOUS callers.
  // The full/owner flavor NEVER registers through this channel — its
  // direct Firestore write is rules-allowed — so an anonymous session
  // claiming 'full' is a spoof whose doc would become a fake watchdog-alert
  // target, a phantom dropdown entry and did=all sweep growth. Account-
  // sessions and paired kid sessions keep their client-declared type
  // (kid self-heal forces 'kid' further below regardless).
  const anonymous = !id.email && id.role !== 'kid';
  // v1.23.57 (full audit B-4): 'full' is reserved for the OWNER EMAIL.
  // The Firebase Web API key is public in every APK and sign-up is open
  // unless restricted in console, so ANY attacker can hold a valid email
  // session — the old gate only forced 'kid' for ANONYMOUS sessions, let
  // an attacker's account register appType:'full', and the silence
  // watchdog then pushed kid labels + absence patterns to that fake
  // "owner" device. Non-owner email sessions are server-decided 'kid'
  // exactly like anonymous ones. (The real owner flavor never registers
  // through this channel — its direct Firestore write is rules-allowed —
  // so nothing legitimate changes.)
  const ownerEmail = String(env.OWNER_EMAIL || '').trim().toLowerCase();
  const isOwnerEmail = !!id.email && !!ownerEmail &&
    String(id.email).trim().toLowerCase() === ownerEmail;
  const effectiveAppType = (anonymous || !isOwnerEmail) ? 'kid' : appType;

  // v1.23.33 (audit M-63): the fcmToken is validated with an FCM
  // validate_only dry-run BEFORE the doc is written — a junk token can no
  // longer plant a device doc (fake watchdog target / dropdown entry /
  // did=all sweep growth). Best-effort by design: only an explicit
  // token-invalid verdict rejects; an FCM 5xx or network hiccup allows
  // (a legitimate registration must never brick on a Google hiccup).
  if (fcmToken && (await fcmTokenLooksValid(id.sa, fcmToken)) === false) {
    return json({ error: 'invalid_fcm_token' }, 400);
  }

  try {
    const token = await getAccessToken(id.sa);
    const pid = id.sa.project_id;
    const path = 'devices/' + encodeURIComponent(deviceId);
    const existing = await fsGetDoc(pid, token, path);
    // v1.21.4 (audit M11): KID-SESSION SELF-HEAL. Under the v1.21.0 rules
    // the devices CREATE is owner-only, so when the owner deletes a paired
    // kid's doc from "Manage devices" the kid's heartbeat could NEVER
    // re-create it (the v1.19.1 fallback below only fired for anonymous
    // sessions) — the phone went permanently invisible: every send ended
    // "device_not_found" and only a full reinstall could recover it. A
    // paired kid session (role:'kid' custom token, same uid as the account)
    // may now re-register — but ONLY its OWN did, and ONLY when the doc is
    // actually missing (an existing doc is refreshed by the rules-allowed
    // direct UPDATE; a worker register would race it and reset identity).
    // The doc is written in its PAIRED state (see the fields override
    // below) so the pairing bindings survive the round-trip.
    //
    // v1.22.9 (rules audit B1) IDENTITY HEAL: one more existing-doc case
    // is now accepted — a doc that predates the pairing channel (direct-
    // registered while the phone still held the shared ACCOUNT session)
    // carries NO pairAnonUid, and the rules' kid-update freeze compares
    // identity fields by EQUALITY, which ERRORS on a missing key. After
    // such a phone swaps for the kid token, every direct heartbeat update
    // is denied (rules error, not a clean mismatch), and the old blanket
    // 409 here was its last stop: lastSeen froze (owner sees the phone
    // offline forever), fcmToken could never rotate. Heal it: accept the
    // registration and stamp the missing identity fields (below). Safe
    // because the caller's did claim already matched the doc id above and
    // a kid token is only ever minted from the owner account session.
    let kidHeal = false;
    if (id.role === 'kid') {
      if (id.did !== deviceId) {
        return json({ error: 'forbidden: kid session may only register its own device' }, 403);
      }
      if (existing) {
        if (existing.pairAnonUid === undefined) {
          console.log('pair/register: identity-healing legacy kid doc', deviceId);
          kidHeal = true;
        } else {
          return json({ error: 'device_exists' }, 409);
        }
      }
    }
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
    // v1.22.9 (rules audit B1): the identity-heal path skips the linked-doc
    // guard — the doc being healed IS the caller's own (did checked) and its
    // lastSeen may still be fresh (the swap just happened), but the direct
    // heartbeat is what is BROKEN here; refusing with device_linked would
    // make the deadlock permanent.
    // v1.23.33 (audit L-73): a same-session re-register of its OWN linked
    // doc skips this guard entirely — keep the link state, refresh the
    // liveness fields, stamp nothing (a rebindAt here would be a false
    // "different install" alarm for the owner).
    const sameSession = !!existing && existing.pairAnonUid === id.uid;
    if (existing && existing.accountLinked === true && !kidHeal && !sameSession) {
      const seenMs = existing.lastSeen ? Date.parse(existing.lastSeen) : NaN;
      // v1.23.32 (audit H-02): env-tunable stale window — see the constant.
      const staleMs = Number(env.PAIR_REBIND_STALE_MS) || PAIR_REBIND_STALE_MS;
      // v1.23.75 (audit BE-04): FUTURE-DATE CLAMP. lastSeen rode the DEVICE
      // clock until the v1.23.75 app (serverTimestamp() now), and a phone
      // with auto-time off stamped dates in the FUTURE — this guard read
      // them raw, so a "fresh" stamp years ahead could never go stale and
      // a phone whose link session died answered device_linked (409)
      // FOREVER: the exact "app open, latest version, still not linking"
      // trap the v1.19.5 rebind was built to cure. A stamp further ahead
      // than LASTSEEN_FUTURE_TOLERANCE_MS is not liveness — it is a broken
      // clock; treat it as stale and let the rebind heal the doc.
      const stale =
        !Number.isFinite(seenMs) ||
        Date.now() - seenMs >= staleMs ||
        seenMs - Date.now() > LASTSEEN_FUTURE_TOLERANCE_MS;
      if (!stale) {
        return json({ error: 'device_linked' }, 409);
      }
      // v1.23.32 (audit H-02): the freshly-linked guard — a doc that was
      // linked moments ago is never rebound, however stale its lastSeen
      // looks (the phone is in a Doze gap, not dead; the owner just
      // delivered credentials and a takeover here is exactly the theft the
      // rebindAt card cannot undo).
      const linkedMs = existing.linkedAt ? Date.parse(existing.linkedAt) : NaN;
      if (Number.isFinite(linkedMs) && Date.now() - linkedMs < PAIR_REBIND_MIN_LINK_AGE_MS) {
        return json({ error: 'device_linked_recently' }, 409);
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
      //
      // v1.23.77 (deep-audit P1-1): visibility alone was not enough — the
      // takeover was INSTANT, so it fired while the real holder was still
      // alive. Two temporal gates now close the credential-theft window:
      //   1. YOUNG-DOC REFUSAL: the holder stamped liveness inside
      //      PAIR_PENDING_TAKEOVER_MIN_AGE_MS (lastSeen, falling back to
      //      createdAt) -> 409. While the real phone lives it re-registers
      //      every <=15 min, so a different-session register in that window
      //      is attack-shaped. A legit reinstall heals on its NEXT presence
      //      tick once the old install's last stamp ages past the window.
      //   2. REBIND COOLDOWN: a rebindAt newer than
      //      PAIR_PENDING_REBIND_COOLDOWN_MS -> 409 (no rapid flip-flop).
      // A doc with NO parseable liveness stamp (legacy) is treated as aged —
      // the gate must never brick a doc the old app versions wrote.
      const envTakeoverMin = Number(env.PAIR_PENDING_TAKEOVER_MIN_AGE_MS);
      const takeoverMinMs = Number.isFinite(envTakeoverMin)
        ? envTakeoverMin
        : PAIR_PENDING_TAKEOVER_MIN_AGE_MS;
      const holderStampMs =
        Date.parse(existing.lastSeen || '') || Date.parse(existing.createdAt || '');
      if (Number.isFinite(holderStampMs) && Date.now() - holderStampMs < takeoverMinMs) {
        return json({ error: 'device_pending_recently' }, 409);
      }
      const envCooldown = Number(env.PAIR_PENDING_REBIND_COOLDOWN_MS);
      const rebindCooldownMs = Number.isFinite(envCooldown)
        ? envCooldown
        : PAIR_PENDING_REBIND_COOLDOWN_MS;
      const lastRebindMs = Date.parse(existing.rebindAt || '');
      if (Number.isFinite(lastRebindMs) && Date.now() - lastRebindMs < rebindCooldownMs) {
        return json({ error: 'device_rebind_cooldown' }, 409);
      }
      console.log('pair/register: unlinked doc re-registered by a different session', deviceId);
      rebind = true;
    } else if (existing && !existing.pairAnonUid && existing.accountLinked !== true) {
      // Audit round (high, backend#16): THE LEGACY-DOC GAP. A doc with NO
      // pairAnonUid and not linked (written by pre-pairing-channel app
      // versions, or by the direct-Firestore register lane — the v1.22.9
      // note says they exist in production) skipped BOTH gates above: a
      // different anonymous session rebound it INSTANTLY with no cooldown
      // and no rebindAt marker, so the owner never even got the advisory
      // card while the attacker's linkPublicKey captured the next LINK
      // ACCOUNT ciphertext.
      //
      // Same temporal gates as the unlinked branch, EXCEPT deliberately
      // NO young-doc refusal: a legacy doc carries NO session marker to
      // match a same-session caller against, and the TRUE holder keeps
      // lastSeen fresh through its direct heartbeat — refusing "recently
      // stamped" legacy docs would brick the holder's own self-heal
      // rebind forever. Cooldown + the rebindAt card (owner visibility)
      // are the maximum prevention that cannot brick a live phone.
      const envCooldownL = Number(env.PAIR_PENDING_REBIND_COOLDOWN_MS);
      const rebindCooldownMsL = Number.isFinite(envCooldownL)
        ? envCooldownL
        : PAIR_PENDING_REBIND_COOLDOWN_MS;
      const lastRebindMsL = Date.parse(existing.rebindAt || '');
      if (Number.isFinite(lastRebindMsL) && Date.now() - lastRebindMsL < rebindCooldownMsL) {
        return json({ error: 'device_rebind_cooldown' }, 409);
      }
      console.log(
        'pair/register: LEGACY no-pairAnonUid doc re-registered by a different session',
        deviceId
      );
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
      // v1.23.33 (audit L-73): EXCEPT when this very session already owns
      // the doc AND it is linked — then the link fields are OMITTED from
      // the PATCH (preserved server-side), so a mid-pairing restart cannot
      // un-link the phone out from under the token swap.
      pairAnonUid: { stringValue: id.uid },
    };
    if (!sameSession) {
      fields.accountLinked = { booleanValue: false };
      fields.linkedEmail = { stringValue: '' };
      fields.linkedAt = { nullValue: null };
    }
    // v1.21.4 (audit M11): a kid-session self-heal writes the doc in its
    // PAIRED state — the phone just recovered from an owner-side delete,
    // not from a reinstall; un-pairing it here would lock it out of every
    // kid-scoped rule (its live session IS the paired kid token).
    // pairAnonUid = id.uid is correct: the custom token keeps the account
    // uid, so a later /api/pair/poll binding still matches this session.
    if (id.role === 'kid') {
      fields.accountLinked = { booleanValue: true };
      // v1.23.32 (audit H-04, app-parity): the kid self-heal used to stamp
      // the FULL owner email into the devices doc (plaintext PII in the
      // database — same finding as the Android side). Masked form only.
      fields.linkedEmail = { stringValue: maskEmail(env.OWNER_EMAIL || '') };
      fields.linkedAt = { timestampValue: nowIso };
      // v1.21.5: appType is SERVER-DECIDED on the kid self-heal — a client
      // could otherwise stamp 'full' on its own doc (cosmetic spoofing in
      // the owner's device list, plus a self-lockout: a later
      // /api/pair/token mint would 403 not_a_kid_device after session loss).
      fields.appType = { stringValue: 'kid' };
    }
    // Client-supplied appType only for NON-kid registrations — the kid
    // self-heal branch above forces 'kid' and must not be overwritten.
    // v1.23.33 (audit M-63): anonymous callers get the SERVER-decided
    // 'kid' (see effectiveAppType above), never their claimed type.
    if (effectiveAppType && id.role !== 'kid') fields.appType = { stringValue: effectiveAppType };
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
    // v1.23.82 (the D1 round): mirror the registration into the D1 devices
    // table — /api/signal/put's push-token lookup reads THIS first, so the
    // mirror must carry every registration (fresh install, self-heal,
    // rebind) or the push lane would fall to the Firestore doc every time.
    // Best-effort: a failed mirror only costs one Firestore read per send.
    if (d1Available(env)) {
      await d1UpsertDevice(env, {
        deviceId,
        fcmToken: fcmToken || '',
        appType: effectiveAppType || 'kid',
        deviceName,
        ownerUid: ownerUid || id.uid,
      });
    }
    return json({ success: true }, 200);
  } catch (error) {
    // v1.23.33 (audit L-76): opaque 500 — the old body echoed the upstream
    // Firestore error (project id and all) to an anonymous caller.
    // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted).
    return fsErrorJson(error, 'pair/register');
  }
}

// v1.23.33 (audit M-63): best-effort FCM token validation via a
// validate_only dry-run (no message is ever delivered). Returns:
//   true  — token usable (or the check was inconclusive)
//   false — FCM explicitly rejected the token for THIS project
// (UNREGISTERED / SENDER_ID_MISMATCH / INVALID_ARGUMENT verdicts).
async function fcmTokenLooksValid(sa, fcmToken) {
  try {
    const token = await getAccessToken(sa);
    const res = await fetch(
      'https://fcm.googleapis.com/v1/projects/' +
        encodeURIComponent(sa.project_id) + '/messages:send',
      {
        method: 'POST',
        headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
        body: JSON.stringify({
          message: { token: fcmToken, data: { probe: '1' } },
          validate_only: true,
        }),
      }
    );
    if (res.ok) return true;
    const text = (await res.text()).slice(0, 300);
    if (res.status === 400 || res.status === 403 || res.status === 404) {
      if (/UNREGISTERED|SENDER_ID_MISMATCH|INVALID_ARGUMENT|NOT_FOUND/i.test(text)) {
        console.warn('pair/register: FCM dry-run rejected the token:', text.slice(0, 160));
        return false;
      }
    }
    console.warn('pair/register: FCM dry-run inconclusive (' + res.status + '), allowing');
    return true;
  } catch (e) {
    console.warn('pair/register: FCM dry-run failed, allowing —', e && e.message);
    return true;
  }
}

// ---------------------------------------------------------------------------
// v1.21.1 — App Check verification (observation mode / ENFORCE_APP_CHECK)
// ---------------------------------------------------------------------------
// The Android app attaches "X-Firebase-AppCheck: <token>" to its Worker calls
// (Play Integrity on release builds). Verification rules:
//   header PRESENT  -> verified LOCALLY against Firebase's PUBLIC App Check
//                      JWKS (https://firebaseappcheck.googleapis.com/v1/jwks —
//                      the same public Google keys the Admin SDK verifies
//                      with). Signature/claims invalid + ENFORCE_APP_CHECK
//                      = 403; invalid while NOT enforcing = logged + allowed
//                      (v1.22.23 — see appCheckOk).
//   header ABSENT   -> allowed, EXCEPT when env.ENFORCE_APP_CHECK === '1'
//                      (the post-rollout switch — flip it only after every
//                      phone runs v1.21.0+, else old versions get locked out).
// v1.21.1 REWRITE: the v1.21.0 version called the verifyAppCheckToken REST
// API, which needs an IAM role this service account does NOT hold (403) —
// every PRESENT header would have been rejected as unverified, 403-ing
// /api/pair/token and /api/key the moment phones started sending tokens.
// Local JWKS verification needs no permission at all; "already consumed"
// no longer applies (a property of the REST call, not of the token).

let appCheckKeySet = null;
let appCheckKeySetAt = 0;
const APPCHECK_KEYS_TTL_MS = 60 * 60 * 1000; // 1 h

async function appCheckKeys() {
  if (appCheckKeySet && Date.now() - appCheckKeySetAt < APPCHECK_KEYS_TTL_MS) {
    return appCheckKeySet;
  }
  const res = await fetch('https://firebaseappcheck.googleapis.com/v1/jwks');
  if (!res.ok) throw new Error('jwks_failed: ' + res.status);
  const set = await res.json();
  if (!set || !Array.isArray(set.keys) || set.keys.length === 0) {
    throw new Error('jwks_failed: no keys');
  }
  appCheckKeySet = set;
  appCheckKeySetAt = Date.now();
  return set;
}

/**
 * v1.23.70 (audit #23): the HONEST App Check stamp value for the rollout
 * telemetry (pair mint stamp + config/rollout_watch). Distinct from
 * [appCheckOk] — this never counts into the KV stats (those routes
 * already ran the full gate) and never blocks anything; it only labels
 * what THIS request actually carried:
 *   'no-header'        — no X-Firebase-AppCheck header at all;
 *   'header-verified'  — header present AND the token verifies locally;
 *   'header-invalid'   — header present but the token fails verification;
 *   'header-unverified'— verification could not run (JWKS unavailable).
 * The old stamp wrote 'header-verified' for any PRESENT header — a
 * garbage token fabricated a green light for the ENFORCE flip.
 */
async function appCheckStamp(request, env) {
  const appToken = request.headers.get('x-firebase-appcheck');
  if (!appToken) return 'no-header';
  try {
    return (await verifyAppCheckToken(appToken, env)) ? 'header-verified' : 'header-invalid';
  } catch (_e) {
    return 'header-unverified';
  }
}

async function appCheckOk(request, env) {
  const appToken = request.headers.get('x-firebase-appcheck');
  // v1.23.61 (idea 7): every verdict is COUNTED (best-effort KV, never
  // blocking — a telemetry failure must never 500 a route). The
  // owner-only /api/appcheck-stats route reads these back so the
  // ENFORCE_APP_CHECK flip becomes a data decision instead of a guess:
  // 'absent' / 'absent_blocked' = honest phones with no token (the
  // sideloaded fleet — the flip must wait for ~zero of these);
  // 'invalid_allowed' = a present-but-bad token in observation mode;
  // 'ok' = verified tokens.
  if (!appToken) {
    const enforcing = env.ENFORCE_APP_CHECK === '1';
    await appCheckCount(env, enforcing ? 'absent_blocked' : 'absent');
    return !enforcing;
  }
  if (await verifyAppCheckToken(appToken, env)) {
    await appCheckCount(env, 'ok');
    return true;
  }
  // v1.22.23 (audit bug 2): observation mode must OBSERVE, not block. The
  // old code 403'd any request whose (present) token failed verification
  // even with ENFORCE_APP_CHECK off — and since the aud check below could
  // never match an ARRAY audience, that meant ANY honest client sending a
  // token got locked out of every API. The only clients that ever attach
  // the header are our own APKs (a stale cached token past its exp, or a
  // Play Integrity hiccup on a sideloaded install); an attacker gains
  // nothing from this allowance — omitting the header was always allowed
  // in this mode. Logged so the rollout stats still see failures.
  if (env.ENFORCE_APP_CHECK !== '1') {
    await appCheckCount(env, 'invalid_allowed');
    console.warn('appcheck observation-mode: token failed verification, allowing (ENFORCE_APP_CHECK off)');
    return true;
  }
  await appCheckCount(env, 'invalid_blocked');
  return false;
}

async function verifyAppCheckToken(appToken, env) {
  try {
    const parts = appToken.split('.');
    if (parts.length !== 3) return false;
    const header = JSON.parse(new TextDecoder().decode(b64UrlToBytes(parts[0])));
    const payload = JSON.parse(new TextDecoder().decode(b64UrlToBytes(parts[1])));
    if (header.alg !== 'RS256') return false;
    const now = Math.floor(Date.now() / 1000);
    // v1.22.23 (audit bug 3): fail CLOSED — a missing or non-numeric exp
    // used to slip through (the typeof check was &&, not ||).
    if (typeof payload.exp !== 'number' || payload.exp < now - 30) return false;
    // Project binding: iss must be this project's App Check issuer, aud the
    // project number. PROJECT_NUMBER is a [vars] entry (public value — it
    // is embedded in every APK anyway).
    // v1.23.33 (audit L-80): a MISSING var used to degrade to
    // signature+exp only — i.e. any Google-signed App Check token from ANY
    // project passed verification. Now it fails CLOSED (observation mode
    // still allows, with the loud warn below; ENFORCE_APP_CHECK=1 plus a
    // missing var locks the API — the honest failure, and the deploy log
    // makes it obvious).
    const pn = env.PROJECT_NUMBER || '';
    if (!pn) {
      console.warn(
        'appcheck: PROJECT_NUMBER var missing — cannot project-bind the token; failing verification'
      );
      return false;
    }
    if (payload.iss !== 'https://firebaseappcheck.googleapis.com/' + pn) return false;
    // v1.22.23 (audit bug 1): App Check's aud claim is a JSON ARRAY
    // (["projects/1042705255107", "projects/signalalarm"]) —
    // String(payload.aud) glued it into
    // "projects/1042705255107,projects/signalalarm", which could NEVER
    // equal the bare project number, so every honest token failed here.
    const aud = Array.isArray(payload.aud) ? payload.aud : [payload.aud];
    if (!aud.includes('projects/' + pn) && !aud.includes(pn)) return false;
    let set = await appCheckKeys();
    let jwk = set.keys.find((k) => k.kid === header.kid);
    if (!jwk) {
      // kid rotation: one forced refetch, then give up.
      appCheckKeySet = null;
      set = await appCheckKeys();
      jwk = set.keys.find((k) => k.kid === header.kid);
    }
    if (!jwk) return false;
    const key = await crypto.subtle.importKey(
      'jwk', jwk, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
    const ok = await crypto.subtle.verify(
      'RSASSA-PKCS1-v1_5',
      key,
      b64UrlToBytes(parts[2]),
      new TextEncoder().encode(parts[0] + '.' + parts[1])
    );
    return ok;
  } catch (e) {
    console.warn('appcheck verify error:', e && e.message);
    return false;
  }
}

// ---------------------------------------------------------------------------
// v1.21.0 — /api/pair/token: mint a role:"kid" custom token
// ---------------------------------------------------------------------------
// The kid phone signs in as today (shared account, delivered encrypted via
// /api/pair/poll), then swaps that session for this custom token — same uid,
// new claims { role: "kid", did: <deviceId> }. From then on the Firestore
// rules bound that phone to its OWN device/signal/chunk docs and it no
// longer holds the credentials of the shared owner account.
//
// A Firebase custom token is just an RS256 JWT signed with the service
// account's private key (exactly what the Admin SDK does) — the Worker
// already holds that key, so minting is a WebCrypto signature, zero deps.

const PAIR_TOKEN_LIMIT = 12; // per 5 min per uid (a stuck loop retries <=4/h)

async function mintCustomToken(sa, uid, claims) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'RS256', typ: 'JWT' };
  const payload = {
    iss: sa.client_email,
    sub: sa.client_email,
    aud: 'https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit',
    iat: now,
    exp: now + 3600,
    uid: uid,
    claims: claims,
  };
  const enc = new TextEncoder();
  const unsigned =
    b64UrlEncode(enc.encode(JSON.stringify(header))) +
    '.' +
    b64UrlEncode(enc.encode(JSON.stringify(payload)));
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
  return unsigned + '.' + b64UrlEncode(signature);
}

async function handlePairToken(request, env, ctx) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  // ROLLOUT GATE (docs/SECURITY.md step 3): a swapped session is only legal
  // under the kid-aware Firestore rules. Until the operator confirms those
  // rules are live (wrangler var RULES_KID_READY='1'), pairing must defer —
  // an early swap under the still-deployed owner-only rules would lock the
  // kid phone out of its own database. The app treats 503 as "try again on
  // the next presence tick" and behaves exactly like v1.20.4 meanwhile.
  if (env.RULES_KID_READY !== '1') {
    return json({ deferred: true, reason: 'rules_kid_not_ready' }, 503);
  }
  const id = await pairIdentity(request, env); // any valid project token (anonymous or account)
  if (id.error) return id.error;
  // v1.21.4 (audit F4): BIND THE MINT TO THE ACCOUNT SESSION. pairIdentity
  // accepts ANY valid project token — including anonymous ones that anyone
  // holding the Firebase API key (baked into every APK) can mint. The
  // checks below prove the DEVICE is linkable (exists, appType kid,
  // accountLinked) but never proved the CALLER is the account that linked
  // it: anyone knowing a deviceId could mint a kid token for that device
  // and then rewrite its fcmToken (hijacking or DoS-ing its push channel)
  // or inject chunks into its streams. The v1.21.1 comment assumed
  // "accountLinked implies the account uid is calling" — this makes it
  // TRUE instead of assumed. Only the shared owner account session (the
  // one /api/pair/poll delivered the credentials to) may swap a phone.
  if (id.role === 'kid' || !id.email ||
      String(id.email).toLowerCase() !== String(env.OWNER_EMAIL || '').toLowerCase()) {
    return json({ error: 'forbidden: only the owner account session may pair this device' }, 403);
  }
  if (!(await allowRequest(env, 'pairtoken/' + id.uid, PAIR_TOKEN_LIMIT, SEND_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try { body = await request.json(); } catch { return json({ error: 'Invalid JSON body' }, 400); }
  const deviceId = body && body.deviceId;
  if (!deviceId || typeof deviceId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(deviceId)) {
    return json({ error: 'Invalid deviceId' }, 400);
  }

  try {
    const token = await getAccessToken(id.sa);
    const pid = id.sa.project_id;
    if (!(await appCheckOk(request, env))) {
      return json({ error: 'app_check_failed' }, 403);
    }
    const device = await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(deviceId));
    if (!device) return json({ error: 'device_not_registered' }, 404);
    // Owner / full phones never downgrade themselves; a "full" device id
    // minted here would hand an owner session kid-scoped power for nothing.
    if (device.appType !== 'kid') return json({ error: 'not_a_kid_device' }, 403);
    // v1.21.1 (rollout sequencing): mint ONLY for linked devices. A
    // fresh-install kid phone still on its ANONYMOUS pre-link session
    // would otherwise swap that session for a kid token minted from the
    // ANON uid; when the account_link then arrives, the apply replaces it
    // with the shared account session and the stale local paired flag
    // would keep that phone on the owner-power session forever. Requiring
    // accountLinked makes every mint happen from the ACCOUNT uid (same
    // uid as the swap keeps the pairing bindings intact).
    if (device.accountLinked !== true) return json({ error: 'not_linked' }, 403);
    // Same uid in, same uid out — the swap keeps every pairing binding
    // (pairAnonUid, devices doc ownerUid) intact.
    const jwt = await mintCustomToken(id.sa, id.uid, { role: 'kid', did: deviceId });
    // v1.21.1: best-effort operator-visible stamp (the lastPollAt pattern)
    // so the rollout can be VERIFIED from the devices collection — pairedAt
    // on the doc = this phone really did swap its session for the kid
    // token. pairAppCheck records whether the minting call carried a
    // VERIFIED App Check header (the ENFORCE_APP_CHECK pre-flight signal).
    // A failed stamp never fails the mint.
    // v1.22.9 (rules audit B1): the stamp also carries the pairing identity
    // when the doc predates the pairing channel (no pairAnonUid — direct-
    // registered under the old shared-account model). The rules' kid-update
    // freeze ERRORS on the missing field, so a swapped phone with a legacy
    // doc would be denied every heartbeat from the first tick; stamping
    // here (server write bypasses rules) makes the swap safe BEFORE the
    // phone ever needs the heal path in /api/pair/register. Docs that
    // already carry pairAnonUid are untouched.
    const mintStamp = {
      pairedAt: { timestampValue: new Date().toISOString() },
      // v1.23.70 (audit #23): the stamp is HONEST now. It used to read
      // 'header-verified' for ANY present X-Firebase-AppCheck header — a
      // garbage token also stamped 'verified' and the rollout dashboard
      // could green-light the ENFORCE flip on fabricated evidence. The
      // value now reflects an actual local verification (JWKS is cached
      // 1 h; a verification infrastructure failure stamps
      // 'header-unverified' rather than lying).
      pairAppCheck: {
        stringValue: await appCheckStamp(request, env),
      },
    };
    if (device.pairAnonUid === undefined) {
      mintStamp.pairAnonUid = { stringValue: id.uid };
    }
    // v1.22.24 hotfix (audit C4 — CONFIRMED LIVE 2026-10-27): the twin
    // rollout_watch stamp in handleKey's did=all branch has NEVER landed
    // since v1.21.1 despite did=all provably working (the Oct 23–25
    // media_key creation batches ran on the v1.21.1+ worker) — a
    // fire-and-forget fsPatchFields promise is CANCELLED by the Workers
    // runtime once the response returns. This mint stamp is the SAME
    // pattern, so successful kid swaps left NO pairedAt behind and the
    // whole RULES_KID_READY rollout verification read a dead signal
    // ("pairedAt stamped: 0" while the phones may already be swapped).
    // Route the write through ctx.waitUntil so the runtime keeps it alive
    // past the response. Still best-effort: a failed stamp never fails
    // the mint (the .catch stays).
    const stampP = fsPatchFields(pid, token, 'devices/' + encodeURIComponent(deviceId), mintStamp)
      .catch((e) => console.error('pair/token: mint stamp failed:', e && e.message));
    if (ctx && typeof ctx.waitUntil === 'function') {
      ctx.waitUntil(stampP);
    }
    // Round 2 fix (backend#7): the mint log used to print the caller's uid
    // too — the account uid IS the devices docs' pairAnonUid binding value,
    // and request logs must carry identifiers no further than the operation
    // needs (the deviceId names the minted pair unambiguously).
    console.log('pair/token: minted kid token for', deviceId);
    return json({ token: jwt }, 200);
  } catch (error) {
    // v1.23.33 (audit L-76): opaque 500 — the mint path used to leak the
    // upstream Firestore/FCM error text (project id included).
    // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted).
    return fsErrorJson(error, 'pair/token');
  }
}

// ---------------------------------------------------------------------------
// v1.21.0 — /api/key: per-device media encryption keys
// ---------------------------------------------------------------------------
// GET /api/key?did=<deviceId>  -> { keyId, key }
// GET /api/key?did=all         -> { keys: { <deviceId>: { keyId, key }, ... } }
//   (did=all is OWNER-only; it get-or-creates a key for EVERY device doc so
//    the owner phone can decode every kid's "enc3:" payloads in one call.)
//
// Storage: config/media_key_{deviceId} (one doc per device) — a collection the security rules
// give clients NO access to; only this Worker (service account) touches it.
// keyId format "<deviceId>#<hex8>" travels inside every "enc3:" blob, so the
// owner knows WHICH device's key a blob needs without any lookup table.
//
// ATOMIC CREATE: two isolates racing on a fresh device both generate a key;
// the commit carries currentDocument{exists:false}, so exactly one write
// wins and the loser re-reads the winner's key — both phones converge on the
// SAME key. Without this, a kid could encrypt under a key the owner never
// sees (media permanently unreadable — the one unrecoverable failure).

async function getOrCreateMediaKey(pid, token, did) {
  // NOTE: Firestore document paths alternate collection/doc — this must
  // stay TWO segments (config/media_key_<did>), never config/media_keys/<did>
  // (three segments is an invalid doc path and the REST call fails).
  const path = 'config/media_key_' + encodeURIComponent(did);
  const existing = await fsGetDoc(pid, token, path);
  if (existing && existing.keyB64 && existing.keyId) {
    return { keyId: existing.keyId, key: existing.keyB64 };
  }
  const raw = crypto.getRandomValues(new Uint8Array(32));
  let bin = '';
  for (let i = 0; i < raw.length; i++) bin += String.fromCharCode(raw[i]);
  const keyB64 = btoa(bin);
  const rid = crypto.getRandomValues(new Uint8Array(4));
  const hex8 = Array.from(rid).map((b) => b.toString(16).padStart(2, '0')).join('');
  const keyId = did + '#' + hex8;
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' +
      encodeURIComponent(pid) + '/databases/(default)/documents:commit',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify({
        writes: [
          {
            update: {
              name: 'projects/' + encodeURIComponent(pid) +
                '/databases/(default)/documents/' + path,
              fields: {
                keyB64: { stringValue: keyB64 },
                keyId: { stringValue: keyId },
                createdAt: { timestampValue: new Date().toISOString() },
              },
            },
            currentDocument: { exists: false },
          },
        ],
      }),
    }
  );
  if (!res.ok) {
    // 409/ALREADY_EXISTS: another isolate won the race — serve ITS key.
    const winner = await fsGetDoc(pid, token, path);
    if (winner && winner.keyB64 && winner.keyId) {
      return { keyId: winner.keyId, key: winner.keyB64 };
    }
    throw new Error('media_key_create_failed: ' + res.status);
  }
  return { keyId, key: keyB64 };
}

const KEY_LIMIT = 30; // per 5 min per identity

async function handleKey(request, env, ctx) {
  if (request.method !== 'GET' && request.method !== 'POST') {
    return json({ error: 'Method not allowed' }, 405);
  }
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  if (!env.OWNER_EMAIL) return json({ error: 'owner_email_not_configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);

  const ownerOk = verdict.email &&
    String(verdict.email).toLowerCase() === String(env.OWNER_EMAIL).toLowerCase() &&
    // v1.21.4 (audit F2): a custom-token session for the shared account's
    // uid CAN carry the account's email claim (the securetoken backend
    // copies it from the user record) — without this role guard a paired
    // kid session passed the owner check and could fetch did=all, i.e.
    // EVERY device's media key, defeating the per-device key model.
    // kidOk below remains the only legitimate kid entry; a kid may only
    // ever ask for its OWN did (enforced further down).
    verdict.role !== 'kid';
  const kidOk = verdict.role === 'kid' && !!verdict.did;
  if (!ownerOk && !kidOk) return json({ error: 'forbidden' }, 403);

  let wantDid = null;
  const q = new URL(request.url).searchParams.get('did');
  if (q && /^[A-Za-z0-9_-]{1,128}$/.test(q)) wantDid = q;
  if (!wantDid && request.method === 'POST') {
    try {
      const b = await request.json();
      if (b && typeof b.did === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(b.did)) wantDid = b.did;
    } catch { /* GET without ?did and unparseable POST body: fall through */ }
  }
  // A kid session may only ever ask for its OWN device's key.
  if (kidOk && wantDid && wantDid !== 'all' && wantDid !== verdict.did) {
    return json({ error: 'forbidden' }, 403);
  }

  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    if (!(await appCheckOk(request, env))) {
      return json({ error: 'app_check_failed' }, 403);
    }
    const identity = kidOk ? 'did:' + verdict.did : 'id:' + verdict.email;
    if (!(await allowRequest(env, 'key/' + identity, KEY_LIMIT, SEND_WINDOW_MS))) {
      return json({ error: 'rate_limited' }, 429);
    }

    if (wantDid === 'all') {
      if (!ownerOk) return json({ error: 'forbidden' }, 403);
      const devices = await fsRunQuery(pid, token, {
        from: [{ collectionId: 'devices' }],
        limit: 500,
      });
      // v1.23.33 (audit L-77): ONE query for every existing media_key_* doc
      // instead of an N+1 sequential read per device (the owner's presence
      // tick used to pay ~500 round-trips EVERY sweep). Only genuinely
      // missing keys go through the atomic create below. A device whose
      // key doc is missing but which has fallen out of the devices list is
      // NOT resurrected — junk key docs can no longer grow.
      const existingKeyRows = await fsRunQuery(pid, token, {
        from: [{ collectionId: 'config' }],
        limit: 500,
      });
      const existingKeys = {};
      for (const row of existingKeyRows) {
        if (!row.id.startsWith('media_key_')) continue;
        const did = row.id.slice('media_key_'.length);
        if (row.fields && row.fields.keyB64 && row.fields.keyId) {
          existingKeys[did] = { keyId: row.fields.keyId, key: row.fields.keyB64 };
        }
      }
      const keys = {};
      for (const d of devices) {
        keys[d.id] = existingKeys[d.id] || (await getOrCreateMediaKey(pid, token, d.id));
      }
      // v1.21.1: rollout observability (docs/SECURITY.md step 3.4
      // pre-flight). The owner phone calls did=all on every presence tick,
      // which makes this the natural App Check heartbeat: record whether
      // this call carried a VERIFIED X-Firebase-AppCheck header. Read by
      // scripts/rollout-status.mjs; the operator flips ENFORCE_APP_CHECK
      // only while this shows header-verified. Best-effort only.
      // v1.22.24 hotfix (audit C4 — CONFIRMED LIVE 2026-10-27): this stamp
      // never landed once since v1.21.1 (see handlePairToken for the full
      // post-mortem) because a fire-and-forget promise is cancelled when
      // the response returns. ctx.waitUntil keeps it alive.
      const watchP = fsPatchFields(pid, token, 'config/rollout_watch', {
        keyAllAt: { timestampValue: new Date().toISOString() },
        // v1.23.70 (audit #23): the honest verdict, same as the pair mint
        // stamp — see [appCheckStamp].
        keyAllAppCheck: {
          stringValue: await appCheckStamp(request, env),
        },
      }).catch((e) => console.error('key: rollout_watch stamp failed:', e && e.message));
      if (ctx && typeof ctx.waitUntil === 'function') {
        ctx.waitUntil(watchP);
      }
      return json({ keys }, 200);
    }
    const did = kidOk ? verdict.did : (wantDid || '');
    if (!did) return json({ error: 'Missing did' }, 400);
    // v1.23.33 (audit L-77): a key doc is only ever minted for a REAL
    // device — the owner asking for did=<junk> used to plant
    // config/media_key_<junk> forever (which the did=all sweep then fed
    // back into every future owner response).
    const deviceDoc = await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(did));
    if (!deviceDoc) return json({ error: 'device_not_found' }, 404);
    const k = await getOrCreateMediaKey(pid, token, did);
    return json(k, 200);
  } catch (error) {
    // v1.23.33 (audit L-76): opaque 500 (no upstream Firestore detail).
    // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted).
    return fsErrorJson(error, 'key');
  }
}

async function handlePairPoll(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const id = await pairIdentity(request, env);
  if (id.error) return id.error;
  // v1.23.33 (audit M-63/M-64): App Check on the poll channel too.
  if (!(await appCheckOk(request, env))) {
    return json({ error: 'app_check_failed' }, 403);
  }
  if (!(await allowRequest(env, 'pairpoll/' + id.uid, PAIR_POLL_LIMIT, SEND_WINDOW_MS))) {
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
      // v1.23.33 (audit L-76): same code + body as the missing-doc branch —
      // the old 409/404 split was a free "is this deviceId registered?"
      // oracle for anyone probing ids.
      return json({ error: 'pair_not_registered' }, 404);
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
      // v1.23.57 (full audit F-2): SKEW-SAFE expiry. expiresAt is derived
      // from the OWNER's wall clock (the SNR-4 fix moved createdAt to
      // serverTimestamp but expiresAt still rides the client clock) — an
      // owner phone >= 24 h behind stamps a FRESH link as already expired
      // and the poll used to skip it, so pairing silently never worked
      // until the clock was fixed. The server-stamped createdAt is the
      // tie-breaker: a doc still young by the SERVER clock stays servable
      // regardless of what the owner's clock claimed.
      const expiredByClientClock = r.fields.expiresAt &&
        Date.parse(r.fields.expiresAt) < now;
      const created = r.fields.createdAt ? Date.parse(r.fields.createdAt) : 0;
      const youngByServerClock = created && now - created < 24 * 60 * 60 * 1000;
      if (expiredByClientClock && !youngByServerClock) continue;
      if (!best || created > best.created) best = { id: r.id, payload: r.fields.payload, created };
    }
    if (!best) return json({ pending: false }, 200);

    const serves = ((pairServeCounts.get(best.id) || { n: 0 }).n) + 1;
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
    pairServeCounts.set(best.id, { n: serves, at: now });
    // v1.22.3 (audit): opportunistic cleanup — a CONSUMED link (the kid
    // deletes its doc) used to leave its counter in this map for the
    // isolate's whole lifetime; a long-lived isolate grew it without bound.
    // Same hygiene the rateBuckets map already had. 6 h comfortably outlives
    // the ~50-min serve window and stays under the 24 h signal TTL.
    if (pairServeCounts.size > 64) {
      for (const [k, v] of pairServeCounts) {
        if (now - v.at > 6 * 60 * 60 * 1000) pairServeCounts.delete(k);
      }
    }
    return json({ signalId: best.id, payload: best.payload, serve: serves }, 200);
  } catch (error) {
    // v1.23.33 (audit L-76): opaque 500 (no upstream Firestore detail).
    // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted).
    return fsErrorJson(error, 'pair/poll');
  }
}

// ---------------------------------------------------------------------------
// /api/pair/report — link-apply diagnostics (v1.22.6)
// ---------------------------------------------------------------------------
// The V2556 lesson: an unlinked phone whose apply fails (decrypt / sign-in /
// crash) could never write that failure back — the locked rules deny
// signals writes to anonymous sessions — so the owner's 4-minute watcher saw
// an eternal status:'sent' and the link died with NOTHING to debug (the
// "Account sent… waiting" forever experience). This route is the missing
// feedback path: the kid client POSTs its failure code right after a failed
// apply, and the service-account write (which bypasses rules, exactly like
// the serve-limit retirement) stamps status=failed + reason onto the
// signal doc so the owner's phone shows the real cause within seconds.
//
// Security model (mirrors /api/pair/poll exactly):
//  • any VALID project ID token (anonymous included);
//  • rate limited per uid;
//  • the caller must be the session bound to the device doc (pairAnonUid)
//    — a random session cannot poison another phone's signal docs;
//  • the reason must be one of the whitelisted machine codes above;
//  • the signal must still be a pending (status:'sent') account_link
//    targeting that device — anything else is ignored (200, not_applicable);
//  • the payload is wiped in the same write — a failed link's ciphertext
//    must not linger either.

async function handlePairReport(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const id = await pairIdentity(request, env);
  if (id.error) return id.error;
  // v1.23.33 (audit M-63/M-64): App Check on the report channel too.
  if (!(await appCheckOk(request, env))) {
    return json({ error: 'app_check_failed' }, 403);
  }
  if (!(await allowRequest(env, 'pairreport/' + id.uid, PAIR_REPORT_LIMIT, SEND_WINDOW_MS))) {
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
  const signalId = body && body.signalId;
  if (!signalId || typeof signalId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(signalId)) {
    return json({ error: 'Invalid signalId' }, 400);
  }
  const code = PAIR_REPORT_REASONS.has(body && body.reason) ? body.reason : 'unknown';

  try {
    const token = await getAccessToken(id.sa);
    const pid = id.sa.project_id;
    const device = await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(deviceId));
    if (!device) return json({ error: 'pair_not_registered' }, 404);
    if (device.pairAnonUid !== id.uid) {
      // Only the session that registered this device may report on its docs.
      // v1.23.33 (audit L-76): same body + code as missing — no oracle.
      return json({ error: 'pair_not_registered' }, 404);
    }
    const signal = await fsGetDoc(pid, token, 'signals/' + encodeURIComponent(signalId));
    if (!signal || signal.targetDeviceId !== deviceId ||
        signal.type !== 'account_link' || signal.status !== 'sent') {
      // Already consumed / retired / never targeted here — nothing to stamp.
      return json({ success: false, error: 'not_applicable' }, 200);
    }
    await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(signalId), {
      status: { stringValue: 'failed' },
      reason: { stringValue: 'link_' + code },
      payload: { stringValue: '' },
    });
    console.log('pair/report:', deviceId, '->', code);
    return json({ success: true, reason: code }, 200);
  } catch (error) {
    // v1.23.33 (audit L-76): opaque 500 (no upstream detail).
    // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted).
    return fsErrorJson(error, 'pair/report');
  }
}

// ---------------------------------------------------------------------------
// v1.23.54 (RT-C) — /api/rt-bridge/session + /api/rt-bridge/write: the
// HTTPS SIGNALING BRIDGE for the kid's realtime sessions.
//
// THE FIELD PROBLEM THIS SOLVES (2026-11-12, the CLK-LX2 owner reports on
// v1.23.48 AND v1.23.53): every realtime session died as "the other phone
// never received this phone's connection answer" with kidDiag frozen at
// its first line while the kid's WRITES were demonstrably alive (27 relay
// candidates delivered on the wire). The kid's Firestore gRPC channel —
// the ONE AND ONLY transport for the session doc — died mid-handshake on
// the BD carrier NAT: reads never complete (the cache-lie was closed by
// v1.23.53's Source.SERVER, so they now time out), the kick ladder's
// re-dial rides the same doomed NAT path, and worst of all the kid's own
// HONEST failure diag ("session-doc reads are timing out") has to travel
// over the very channel that just died — so the owner never learns the
// kid was alive at all. Every prior fix (bounded RPCs, kick ladder,
// wire-only reads) correctly DETECTS the stall but cannot CURE it, because
// the cure and the disease share a transport.
//
// THE BRIDGE: plain HTTPS out-of-band. The kid polls its session doc
// through /api/rt-bridge/session and writes its honest kidDiag / terminal
// status through /api/rt-bridge/write whenever the direct Firestore read
// fails — a fresh HTTPS request per call, no gRPC stream, no SDK channel,
// so a NAT that murdered the long-lived gRPC connection cannot touch it.
//
// SECURITY (the same binding the Firestore rules enforce, re-implemented
// because the service account bypasses rules):
//   • caller MUST be a paired kid session (custom-token role:"kid") with a
//     did claim; the owner app keeps using Firestore directly (its channel
//     is the healthy one — /api/send's owner gate stays untouched).
//   • the session doc's targetDid MUST equal the caller's did — a kid can
//     only ever read/write ITS OWN session, exactly like the rules.
//   • missing doc and wrong-did answer with the SAME 404 (no is-this-
//     session-id-registered oracle — the pair-report pattern).
//   • kid WRITES are capped to kidDiag < 2000 / status < 40 /
//     stopReason < 600 (the rules' kid-aware-9 bounds) and ONLY those
//     three fields — answerSdp, ownerCandidates, targetDid and every
//     other owner-owned field are not even accepted by the schema, so the
//     bridge can never become a signaling-forgery lane.
//   • App Check + per-did rate limit, same as the pairing routes.
// ---------------------------------------------------------------------------

// v1.23.59 (RT-D): 60 -> 150 per 5 min. The bridge is now the FULL
// rescue lane, not just the death report: a dead-channel 10-min realtime
// session rides it for ~40 A3-poll reads + ~20 candidate flushes + the
// diag/status/offer/ice writes ≈ 70 calls — the old 60 cap would have
// rate-limited the rescue MID-SESSION, killing the cure with the very
// mechanism built to deliver it. 150 covers the session plus the
// sig-bridge-independent recovery traffic with headroom (the sig-bridge
// and dev-bridge routes keep their OWN per-did limiters).
const RT_BRIDGE_LIMIT = 150; // per 5 min per did
const RT_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
/** The kid-writable STRING fields, with their kid-aware-9 rules caps
 * (strictly less-than, mirroring the rules). v1.23.59 (RT-D) adds
 * offerSdp + kidIce — the two signaling payloads whose direct-only
 * writes were the reason a gRPC-dead kid could report its own death but
 * never deliver its offer (the bridge carried the death report, not the
 * rescue). kidCandidates is handled separately below (array append). */
const RT_BRIDGE_WRITABLE = {
  kidDiag: 2000,
  status: 40,
  stopReason: 600,
  offerSdp: 24000,
  kidIce: 4000,
};
/** v1.23.59 (RT-D): the candidate-append contract — mirrors the rules'
 * kidCandidates list bound (< 128 entries AFTER the merge, exactly the
 * arrayUnion semantics appendMissingElements applies) with a per-entry
 * size the honest app stays far under (a real ICE candidate line is
 * < 300 chars) and a per-call batch bound (the flush loop batches ~8-16). */
const RT_BRIDGE_CAND_MAX = 128; // rules: merged list size < 128
const RT_BRIDGE_CAND_ENTRY_MAX = 2048;
const RT_BRIDGE_CAND_BATCH_MAX = 64;

async function handleRtBridgeSession(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'rtbridge/' + verdict.did, RT_BRIDGE_LIMIT, RT_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const sessionId = body && body.sessionId;
  if (!sessionId || typeof sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(sessionId)) {
    return json({ error: 'Invalid sessionId' }, 400);
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const doc = await fsGetDoc(pid, token, 'rt_sessions/' + encodeURIComponent(sessionId));
    // Same-shape 404 for "gone" and "not yours" — no registration oracle.
    if (!doc || doc.targetDid !== verdict.did) {
      return json({ error: 'not_found' }, 404);
    }
    return json(
      {
        ok: true,
        session: {
          kind: typeof doc.kind === 'string' ? doc.kind : '',
          status: typeof doc.status === 'string' ? doc.status : 'pending',
          offerSdp: typeof doc.offerSdp === 'string' ? doc.offerSdp : null,
          answerSdp: typeof doc.answerSdp === 'string' ? doc.answerSdp : null,
          kidCandidates: Array.isArray(doc.kidCandidates) ? doc.kidCandidates : [],
          ownerCandidates: Array.isArray(doc.ownerCandidates) ? doc.ownerCandidates : [],
          kidDiag: typeof doc.kidDiag === 'string' ? doc.kidDiag : null,
          ownerIce: typeof doc.ownerIce === 'string' ? doc.ownerIce : null,
          kidIce: typeof doc.kidIce === 'string' ? doc.kidIce : null,
          stopReason: typeof doc.stopReason === 'string' ? doc.stopReason : null,
        },
      },
      200
    );
  } catch (error) {
    return fsErrorJson(error, 'rt-bridge/session');
  }
}

async function handleRtBridgeWrite(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'rtbridge/' + verdict.did, RT_BRIDGE_LIMIT, RT_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const sessionId = body && body.sessionId;
  if (!sessionId || typeof sessionId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(sessionId)) {
    return json({ error: 'Invalid sessionId' }, 400);
  }
  // ONLY the kid-owned report/signaling fields are accepted; anything else
  // in the body (answerSdp, ownerCandidates, ...) is ignored — the schema
  // below is the whole write surface, so the bridge cannot forge signaling.
  // v1.23.59 (RT-D): the surface now includes the kid's OWN signaling
  // payloads (offerSdp / kidIce / kidCandidates) — the rules let a kid
  // write exactly these fields on ITS session doc (targetDid-bound,
  // owner-owned fields frozen), so the bridge stays at the SAME security
  // level as the direct path it rescues. The offer/ice writes are plain
  // field PATCHes; the candidate append is an atomic :commit with
  // appendMissingElements (the server-side arrayUnion — dedup included)
  // plus the merged-size bound the rules enforce.
  const fields = {};
  for (const key of Object.keys(RT_BRIDGE_WRITABLE)) {
    if (body[key] !== undefined && body[key] !== null) {
      const cap = RT_BRIDGE_WRITABLE[key];
      if (typeof body[key] !== 'string' || body[key].length >= cap) {
        return json({ error: 'bad_field: ' + key }, 400);
      }
      fields[key] = body[key];
    }
  }
  // kidCandidates: an ARRAY of strings, appended atomically.
  let candBatch = null;
  if (body.kidCandidates !== undefined && body.kidCandidates !== null) {
    if (!Array.isArray(body.kidCandidates) || body.kidCandidates.length === 0) {
      return json({ error: 'bad_field: kidCandidates' }, 400);
    }
    if (body.kidCandidates.length > RT_BRIDGE_CAND_BATCH_MAX) {
      return json({ error: 'bad_field: kidCandidates (batch too large)' }, 400);
    }
    for (const c of body.kidCandidates) {
      if (typeof c !== 'string' || c.length === 0 || c.length >= RT_BRIDGE_CAND_ENTRY_MAX) {
        return json({ error: 'bad_field: kidCandidates' }, 400);
      }
    }
    candBatch = body.kidCandidates;
  }
  if (Object.keys(fields).length === 0 && candBatch === null) {
    return json({ error: 'nothing_to_write' }, 400);
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const doc = await fsGetDoc(pid, token, 'rt_sessions/' + encodeURIComponent(sessionId));
    if (!doc || doc.targetDid !== verdict.did) {
      return json({ error: 'not_found' }, 404);
    }
    if (candBatch !== null) {
      // v1.23.61 (audit DA-4): the candidate append now runs inside a
      // Firestore READ-WRITE TRANSACTION. The old shape read the doc,
      // computed the merged size, and committed separately — a TOCTOU
      // window in which two concurrent batches could BOTH pass the
      // < 128 check against the same stale snapshot and push the merged
      // list past the cap the rules enforce on the direct path (the
      // honest app, one writer per session, never hits it; a hostile
      // kid COULD). The transaction re-reads INSIDE, re-checks against
      // the fresh state, and the commit is rejected (409) if the doc
      // moved — the cap is now enforced atomically.
      const txnId = await fsBeginTransaction(pid, token);
      // v1.23.70 (audit #4): the fresh read now joins the transaction's
      // read-set (?transaction=) — see fsGetDoc. This is what makes the
      // 409-on-conflict and the cap check below REAL instead of theatre.
      const fresh = await fsGetDoc(pid, token, 'rt_sessions/' + encodeURIComponent(sessionId), txnId);
      if (!fresh || fresh.targetDid !== verdict.did) {
        return json({ error: 'not_found' }, 404);
      }
      const existing = Array.isArray(fresh.kidCandidates) ? fresh.kidCandidates : [];
      const merged = new Set(existing);
      for (const c of candBatch) merged.add(c);
      if (merged.size >= RT_BRIDGE_CAND_MAX) {
        return json({ error: 'bad_field: kidCandidates (merged list at cap)' }, 400);
      }
      if (Object.keys(fields).length > 0) {
        // ONE atomic write: the plain fields + the candidate append together
        // (the exact Write the Android SDK produces for update(map + arrayUnion)).
        const docName = 'projects/' + encodeURIComponent(pid) +
          '/databases/(default)/documents/rt_sessions/' + encodeURIComponent(sessionId);
        const wrapped = {};
        for (const [k, v] of Object.entries(fields)) wrapped[k] = { stringValue: v };
        await fsCommitWrites(pid, token, [
          {
            update: { name: docName, fields: wrapped },
            updateMask: { fieldPaths: Object.keys(fields) },
            transform: {
              document: docName,
              fieldTransforms: [
                {
                  fieldPath: 'kidCandidates',
                  appendMissingElements: {
                    values: candBatch.map((c) => ({ stringValue: c })),
                  },
                },
              ],
            },
            currentDocument: { exists: true },
          },
        ], txnId);
        return json({ ok: true }, 200);
      }
      // Pure candidate append — transform-only write (no updateMask means
      // no field can be clobbered; the doc name is pinned inside transform).
      const docName = 'projects/' + encodeURIComponent(pid) +
        '/databases/(default)/documents/rt_sessions/' + encodeURIComponent(sessionId);
      await fsCommitWrites(pid, token, [
        {
          transform: {
            document: docName,
            fieldTransforms: [
              {
                fieldPath: 'kidCandidates',
                appendMissingElements: {
                  values: candBatch.map((c) => ({ stringValue: c })),
                },
              },
            ],
          },
          currentDocument: { exists: true },
        },
      ], txnId);
      return json({ ok: true }, 200);
    }
    const wrapped = {};
    for (const [k, v] of Object.entries(fields)) wrapped[k] = { stringValue: v };
    await fsPatchFields(pid, token, 'rt_sessions/' + encodeURIComponent(sessionId), wrapped);
    return json({ ok: true }, 200);
  } catch (error) {
    return fsErrorJson(error, 'rt-bridge/write');
  }
}

// ---------------------------------------------------------------------------
// v1.23.55 — /api/rec-bridge/write: THE RECORDINGS UPLOAD BRIDGE (the
// RT-C cure, applied to the call-recording queue).
//
// THE FIELD PROBLEM (2026-11-12, CLK-LX2): the owner's MONITOR card froze
// at "2 recordings still on that phone, waiting for network" while
// earlier recordings synced fine. The kid's chunk / meta / badge writes
// all ride the shared Firestore gRPC channel — the same channel the
// realtime post-mortems proved dies silently mid-flow on this carrier's
// NAT. A dead channel turns each write into a 60 s timeout -> infinite
// backoff, the CONNECTED constraint never re-arms (the carrier link is
// up; only the long-lived gRPC flow is black-holed), and the honest
// badge write dies with it, so the owner's line stays stale forever.
//
// THE CURE: plain HTTPS out-of-band, one fresh request per call. The kid
// calls this ONLY after the direct write failed (the healthy path pays
// nothing).
//
// SECURITY (the rules re-implemented, because the service account
// bypasses them — exactly the rt-bridge discipline):
//   • caller MUST be a paired kid session (role:"kid") with a did claim;
//   • the did is stamped by the WORKER FROM THE TOKEN — the body never
//     supplies one, so a kid can only ever write ITS OWN docs;
//   • op=chunk: doc id pinned to ^{recId}__c{seq}$, recId in the id-safe
//     alphabet, data capped at the rules' 900k chars, seq 0..4095;
//   • op=meta: doc id == recId, every field capped exactly like
//     recMetaForKid() (number<64, name<120, dir whitelist, durSec
//     0..14400, bytes 0..64MB, chunkCount 0..4096, format<8, src<32),
//     status pinned to 'ready' (meta presence = complete recording);
//   • op=state: ONLY callRecPending (0..999) + callRecMuted on the
//     caller's OWN device doc (path did == token did), and only when that
//     doc exists — the merge patch never touches identity fields;
//   • App Check + per-did rate limit (300 / 5 min — generous for a burst
//     backfill of ~28-chunk 2 h recordings, still bounded) + the
//     route-global ceiling.
// ---------------------------------------------------------------------------

const REC_BRIDGE_LIMIT = 300; // per 5 min per did (a 2 h recording is ~28 chunks)
const REC_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
const REC_BRIDGE_ID_RE = /^[A-Za-z0-9_-]{1,64}$/;

function recBridgeStr(v, cap) {
  return typeof v === 'string' && v.length > 0 && v.length < cap;
}

async function handleRecBridgeWrite(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'recbridge/' + verdict.did, REC_BRIDGE_LIMIT, REC_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const did = verdict.did;
  const op = body && body.op;
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const now = new Date().toISOString();

    if (op === 'chunk') {
      const recId = body.recId;
      const seq = body.seq;
      const data = body.data;
      if (!recId || typeof recId !== 'string' || !REC_BRIDGE_ID_RE.test(recId)) {
        return json({ error: 'Invalid recId' }, 400);
      }
      if (!Number.isInteger(seq) || seq < 0 || seq > 4095) {
        return json({ error: 'Invalid seq' }, 400);
      }
      if (!data || typeof data !== 'string' || data.length >= 900000) {
        return json({ error: 'Invalid data' }, 400);
      }
      // v1.23.57 (full audit B-1): CREATE-ONLY. The old create-or-replace
      // PATCH (fsSetDoc, no updateMask) re-opens exactly the tampering the
      // rules reserve to the owner: a compromised kid could OVERWRITE its
      // already-uploaded chunks with junk (or forge meta) any time before
      // the owner downloaded, and a crafted recId could clobber ANOTHER
      // device's docs (the bridge never checked the existing doc's did).
      // A retried chunk stays an idempotent 200 — the existing doc is
      // verified to belong to THIS did first.
      const chunkPath = 'call_recordings/' + encodeURIComponent(recId) + '__c' + seq;
      const chunkCreated = await fsCreateDocOnly(pid, token, chunkPath, {
        did: { stringValue: did },
        recId: { stringValue: recId },
        seq: { integerValue: String(seq) },
        data: { stringValue: data },
        createdAt: { timestampValue: now },
      });
      if (!chunkCreated) {
        const existing = await fsGetDoc(pid, token, chunkPath);
        if (!existing || existing.did !== did) {
          return json({ error: 'forbidden: recording doc belongs to another device' }, 403);
        }
        return json({ ok: true, note: 'already_uploaded' }, 200);
      }
      return json({ ok: true }, 200);
    }

    if (op === 'meta') {
      const recId = body.recId;
      if (!recId || typeof recId !== 'string' || !REC_BRIDGE_ID_RE.test(recId)) {
        return json({ error: 'Invalid recId' }, 400);
      }
      // v1.23.57 (full audit B-2): EMPTY number/name are legal — the app
      // model says number is "'' when unreadable" and name is "'' when
      // none" (a call from a number not in contacts is the COMMON case),
      // and both the rules and the app's own builder allow empty. The old
      // non-empty check hard-400'd exactly the recordings the bridge
      // exists for (nameless call + black-holed Firestore channel).
      if (typeof body.number !== 'string' || body.number.length >= 64 ||
          typeof body.name !== 'string' || body.name.length >= 120) {
        return json({ error: 'bad_field: number/name' }, 400);
      }
      if (!['in', 'out', 'unknown'].includes(body.dir)) {
        return json({ error: 'bad_field: dir' }, 400);
      }
      const durSec = body.durSec;
      const bytes = body.bytes;
      const chunkCount = body.chunkCount;
      if (!Number.isInteger(durSec) || durSec < 0 || durSec > 14400) {
        return json({ error: 'bad_field: durSec' }, 400);
      }
      if (!Number.isInteger(bytes) || bytes < 0 || bytes > 67108864) {
        return json({ error: 'bad_field: bytes' }, 400);
      }
      if (!Number.isInteger(chunkCount) || chunkCount < 0 || chunkCount > 4096) {
        return json({ error: 'bad_field: chunkCount' }, 400);
      }
      if (!recBridgeStr(body.format, 8) || !recBridgeStr(body.src, 32)) {
        return json({ error: 'bad_field: format/src' }, 400);
      }
      if (typeof body.silent !== 'boolean') {
        return json({ error: 'bad_field: silent' }, 400);
      }
      // Meta LAST is the app's protocol (its presence = a complete
      // recording); status is pinned to 'ready' server-side so the bridge
      // can never fabricate another state.
      // v1.23.57 (full audit B-1): CREATE-ONLY like the chunks above — a
      // forged meta can never overwrite a real one.
      const metaPath = 'call_recordings/' + encodeURIComponent(recId);
      const metaCreated = await fsCreateDocOnly(pid, token, metaPath, {
        did: { stringValue: did },
        recId: { stringValue: recId },
        status: { stringValue: 'ready' },
        createdAt: { timestampValue: now },
        callAt: { integerValue: String(Number.isInteger(body.callAt) && body.callAt >= 0 ? body.callAt : 0) },
        number: { stringValue: body.number },
        name: { stringValue: body.name },
        dir: { stringValue: body.dir },
        durSec: { integerValue: String(durSec) },
        bytes: { integerValue: String(bytes) },
        chunkCount: { integerValue: String(chunkCount) },
        format: { stringValue: body.format },
        silent: { booleanValue: body.silent },
        src: { stringValue: body.src },
        appVersion: {
          stringValue: typeof body.appVersion === 'string' ? body.appVersion.slice(0, 31) : '',
        },
      });
      if (!metaCreated) {
        const existing = await fsGetDoc(pid, token, metaPath);
        if (!existing || existing.did !== did) {
          return json({ error: 'forbidden: recording doc belongs to another device' }, 403);
        }
        return json({ ok: true, note: 'already_uploaded' }, 200);
      }
      return json({ ok: true }, 200);
    }

    if (op === 'state') {
      const pending = body.pending;
      const muted = body.muted;
      if (!Number.isInteger(pending) || pending < 0 || pending > 999) {
        return json({ error: 'bad_field: pending' }, 400);
      }
      if (typeof muted !== 'boolean') {
        return json({ error: 'bad_field: muted' }, 400);
      }
      // The caller's OWN device doc only, and only when it exists (the
      // registration oracle stays closed — same-shape 404 for missing).
      const dev = await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(did));
      if (!dev) return json({ error: 'not_found' }, 404);
      await fsPatchFields(pid, token, 'devices/' + encodeURIComponent(did), {
        callRecPending: { integerValue: String(pending) },
        callRecMuted: { booleanValue: muted },
      });
      return json({ ok: true }, 200);
    }

    return json({ error: 'unknown_op' }, 400);
  } catch (error) {
    return fsErrorJson(error, 'rec-bridge/write');
  }
}

// ---------------------------------------------------------------------------
// v1.23.59 (RT-D) — /api/sig-bridge/write + /api/sig-bridge/pending +
// /api/dev-bridge/write: the signals-and-presence lanes of the bridge.
//
// THE FIELD PROBLEM (2026-11-13, the owner's report on v1.23.58): with the
// kid's Firestore gRPC channel black-holed by the carrier NAT, a
// screenshot/photo capture completes in 1-3 s locally and then the RESULT
// write rides the dead channel — 25 s stall -> kick -> 10 s stall ->
// screenshot_upload_timeout, the owner's card shows failure while the JPEG
// sits in the kid's memory. Same disease, two more organs: (a) catch-up's
// page-0 query is direct-only, so an FCM-held ROM waits for the 15-min
// heartbeat to learn about a command; (b) the heartbeat's lastSeen write
// has NO lane at all when the doc exists in paired state (pair/register
// answers 409 device_exists BY DESIGN — it must not race the direct
// update), so lastSeen freezes and the owner's CHECK banner reports
// "phone is deeply asleep" while the phone is awake and capture-fine.
//
// THE CURE, same as RT-C: plain HTTPS out-of-band, one fresh request per
// call, only ever as a FALLBACK after the direct write failed.
//
// SECURITY (the rules re-implemented, because the service account
// bypasses them — exactly the rt-bridge/rec-bridge discipline):
//   • caller MUST be a paired kid session (role:"kid") with a did claim;
//   • sig-bridge/write: the signal doc's targetDeviceId MUST equal the
//     caller's did (same-shape 404 for missing/foreign — no oracle), and
//     ONLY the kid-writable result fields of the rules' mediaFieldsBounded
//     are accepted: screenshotBase64 / frontImageBase64 / backImageBase64 /
//     audioBase64 / usageReport / callsReport / notifReport / fileList /
//     fileDone < 900 000, status < 40, failReason / frontPhotoError /
//     backPhotoError < 64, photoSetComplete (true only). targetDeviceId,
//     senderUid, type and every owner-owned field are not even accepted
//     by the schema. The payload is the app's ENCRYPTED envelope (enc3 /
//     legacy) — the bridge relays ciphertext, exactly like rec-bridge.
//   • sig-bridge/pending: the query is pinned to targetDeviceId == the
//     caller's did (the exact filter the rules make a kid list query
//     carry), newest-first, limit 50 — and ONLY the dispatch-relevant
//     fields are returned (id/type/title/message/senderName/createdAt/
//     status). Payload fields are never echoed: the kid is the RESULT
//     writer, not the payload reader.
//   • dev-bridge/write: ONLY the liveness fields of the caller's OWN
//     device doc (appVersion/net/wifi/batt/chg/perm), with lastSeen +
//     updatedAt SERVER-STAMPED. Identity and pairing fields (fcmToken,
//     deviceName, ownerUid, appType, pairAnonUid, accountLinked, ...)
//     are not accepted by the schema — the pairing channel keeps its
//     monopoly on those, so the bridge can never race or forge identity.
//   • App Check + per-did rate limits on every route.
// ---------------------------------------------------------------------------

// v1.23.78 (the "full network but the relay refused the photo upload"
// field round): writes and pending polls used to SHARE one 60/5-min
// per-did bucket. A bridge-resident kid (the BD-NAT disease — every
// capture, ack and result rides the Worker because the Firestore gRPC
// channel is permanently stalled) burns ~20 polls / 5 min in the
// degraded fast poll alone; its own photo-ladder result writes then
// hit 429 mid-capture and the owner saw "the relay refused the upload"
// on a perfect network — the poll cadence starved the RESULT lane.
// Separate buckets now (the DA-2 double-metering cure, one lane over):
// polls can never consume the write budget again, and neither lane's
// ceiling loosens for an attacker. The write lane gets 90 (a full
// photo session legitimately spends up to 5 write calls — 2 lens
// attempts x2 + the completion marker — plus delivered acks, status
// writes and every other command result a bridge-resident phone
// relays; 60 was tight even without the polls).
const SIG_BRIDGE_WRITE_LIMIT = 90; // per 5 min per did (result writes)
const SIG_BRIDGE_PENDING_LIMIT = 60; // per 5 min per did (pending polls)
const SIG_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
const DEV_BRIDGE_LIMIT = 30; // per 5 min per did (heartbeat every ~15 min + wakes)
const DEV_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
// v1.23.60 (RT-E): the locEnc-carrying dev-bridge calls get their OWN
// bucket — a moving tracker writes up to ~30/5 min and must never starve
// (or be starved by) the heartbeat/wake lane above.
const DEV_BRIDGE_LOC_LIMIT = 60; // per 5 min per did, locEnc-carrying calls only

/** The kid-writable signal-result STRING fields with their rules caps
 * (mediaFieldsBounded, kid-aware-8/10 — strictly less-than).
 * v1.23.83 (the full-resolution photo round): frontImageRef /
 * backImageRef — the ~60-char R2 object keys of the HD photo copies
 * ("<did>/<signalId>/hd-<lens>-r<deg>"). The payload itself rides the
 * R2 media lane (25 M-char ceiling there); these fields are the pointer
 * the owner's HD watcher reads off the doc. Same shape as the chunk-doc
 * data caps: small strings, strictly less-than, kid-writable on its own
 * command docs only. */
const SIG_BRIDGE_STR = {
  screenshotBase64: 900000,
  frontImageBase64: 900000,
  backImageBase64: 900000,
  frontImageRef: 220,
  backImageRef: 220,
  audioBase64: 900000,
  usageReport: 900000,
  callsReport: 900000,
  notifReport: 900000,
  fileList: 900000,
  fileDone: 900000,
  status: 40,
  failReason: 64,
  frontPhotoError: 64,
  backPhotoError: 64,
};

// v1.23.82 (the D1 round) — /api/signal/put caps. The title/message caps
// MATCH the app's Constants (MAX_TITLE_LENGTH 120 / MAX_MESSAGE_LENGTH
// 1000); the Worker enforces < (strictly less), exactly like the rules'
// mediaFieldsBounded and SIG_BRIDGE_STR caps.
const SIGNAL_PUT_TITLE_MAX = 120;
const SIGNAL_PUT_MESSAGE_MAX = 1000;
const SIGNAL_PUT_SENDER_MAX = 100;
const SIGNAL_PUT_TYPE_MAX = 40;
// ttl bounds: 1 minute .. 7 days; the app default is 24 h (SIGNAL_TTL_MS).
const SIGNAL_PUT_TTL_MIN_MS = 60 * 1000;
const SIGNAL_PUT_TTL_MAX_MS = 7 * 24 * 60 * 60 * 1000;

/**
 * v1.23.82 (the D1 round) — THE OWNER'S ONE-CALL SEND LANE.
 *
 * WHY THIS EXISTS: the owner app used to (a) write the signal doc DIRECTLY
 * to Firestore, then (b) POST /api/send which re-READ that doc + the
 * devices doc from Firestore before pushing FCM — two more Firestore reads
 * per send, and the whole chain died the moment the free plan's daily read
 * quota did (2026-11-20: every fs read 429'd while both phones sat on
 * perfect networks). This lane does the whole send in ONE request with
 * Firestore as the OPTIONAL half:
 *
 *   1. D1 inbox INSERT (the kid's pending poll reads D1 — quota-free);
 *   2. Firestore MIRROR of the full doc (best-effort; reported as
 *      `mirrored` so the app can write it directly when the mirror fails —
 *      old kid apps' listeners and the owner's result reads live there);
 *   3. FCM HIGH-priority push carrying the FULL payload (the instant
 *      "signal pathano matro app jagbe" wake) — the push token is read
 *      from the D1 devices mirror FIRST, so a dead Firestore read quota
 *      can no longer kill command delivery.
 *
 * Response: { ok: true, signalId, mirrored: bool, pushed: bool } — the app
 * falls back to the legacy direct-write + /api/send path on any refusal,
 * and fires the push backends itself only when pushed === false, so the
 * happy path costs ONE round trip and every failure mode keeps the exact
 * v1.23.81 recovery nets.
 *
 * AUTH: the exact /api/send gate — verified ID token, OWNER_EMAIL match,
 * kid-role rejection (a swapped kid session carrying the account's email
 * claim must never originate commands), App Check, and the SAME
 * send/<identity> rate bucket (the two lanes are one action).
 */
async function handleSignalPut(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  try {
    const verdict = await verifyIdToken(request, sa).catch((e) => ({
      ok: false,
      reason: 'verify_error: ' + (e && e.message),
    }));
    if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
    if (!env.OWNER_EMAIL) return json({ error: 'owner_email_not_configured' }, 500);
    if (String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
      return json({ error: 'forbidden: not the owner account' }, 403);
    }
    if (verdict.role === 'kid') return json({ error: 'forbidden: kid session' }, 403);
    if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
    const identity = 'id:' + verdict.email;
    if (!(await allowRequest(env, 'send/' + identity, SEND_LIMIT, SEND_WINDOW_MS))) {
      return json({ error: 'rate_limited' }, 429);
    }

    // --- shape validation (audit S6 doctrine: every field bounded) ------
    let signalId = body && body.signalId;
    if (signalId !== undefined && signalId !== null) {
      if (typeof signalId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(signalId)) {
        return json({ error: 'Invalid signalId' }, 400);
      }
    } else {
      signalId = 'sig_' + crypto.randomUUID().replace(/-/g, '');
    }
    const type = body && body.type;
    if (typeof type !== 'string' || type.length === 0 || type.length >= SIGNAL_PUT_TYPE_MAX) {
      return json({ error: 'bad_field: type' }, 400);
    }
    const title = typeof (body && body.title) === 'string' ? body.title : '';
    if (title.length >= SIGNAL_PUT_TITLE_MAX) return json({ error: 'bad_field: title' }, 400);
    const message = typeof (body && body.message) === 'string' ? body.message : '';
    if (message.length >= SIGNAL_PUT_MESSAGE_MAX) return json({ error: 'bad_field: message' }, 400);
    const targetDeviceId = body && body.targetDeviceId;
    if (typeof targetDeviceId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(targetDeviceId)) {
      return json({ error: 'bad_field: targetDeviceId' }, 400);
    }
    const senderName =
      typeof (body && body.senderName) === 'string' && body.senderName.length > 0
        ? body.senderName.slice(0, SIGNAL_PUT_SENDER_MAX)
        : 'owner';
    let ttlMs = Constants_SignalTtlMs;
    if (body && body.ttlMs !== undefined && body.ttlMs !== null) {
      if (!Number.isFinite(Number(body.ttlMs)) ||
          Number(body.ttlMs) < SIGNAL_PUT_TTL_MIN_MS ||
          Number(body.ttlMs) > SIGNAL_PUT_TTL_MAX_MS) {
        return json({ error: 'bad_field: ttlMs' }, 400);
      }
      ttlMs = Number(body.ttlMs);
    }

    const createdAtMs = Date.now();
    const expiresAtMs = createdAtMs + ttlMs;

    // --- 1. the D1 inbox insert (the quota-free hot lane) ---------------
    if (d1Available(env)) {
      await d1InsertSignal(env, {
        signalId,
        targetDeviceId,
        type,
        title,
        message,
        senderName,
        status: 'sent',
        createdAt: createdAtMs,
        expiresAt: expiresAtMs,
      });
    }

    // --- 2. the Firestore mirror (best-effort, honestly reported) -------
    let mirrored = true;
    try {
      const token = await getAccessToken(sa);
      const pid = sa.project_id;
      const docFields = {
        signalId: { stringValue: signalId },
        title: { stringValue: title },
        message: { stringValue: message },
        type: { stringValue: type },
        targetDeviceId: { stringValue: targetDeviceId },
        senderUid: { stringValue: String(verdict.uid || verdict.email) },
        senderName: { stringValue: senderName },
        createdAt: { timestampValue: new Date(createdAtMs).toISOString() },
        status: { stringValue: 'sent' },
        expiresAt: { timestampValue: new Date(expiresAtMs).toISOString() },
      };
      await fsSetDoc(pid, token, 'signals/' + encodeURIComponent(signalId), docFields);
    } catch (e) {
      mirrored = false;
      console.warn('signal/put: Firestore mirror failed:', e && e.message);
      // When D1 is ALSO unavailable, nothing durable landed — fail loudly
      // so the app falls back to its own direct write.
      if (!d1Available(env)) {
        return fsErrorJson(e, 'signal/put');
      }
    }

    // --- 3. the FCM push (full payload, HIGH priority) -------------------
    let pushed = false;
    let token = null;
    try {
      const accessToken = await getAccessToken(sa);
      const pid = sa.project_id;
      // The push token: D1 mirror FIRST (no Firestore read), then the
      // devices doc — and remember which source it came from so an
      // UNREGISTERED verdict can re-read the other side once.
      let tokenFromD1 = false;
      if (d1Available(env)) {
        token = await d1GetDeviceToken(env, targetDeviceId);
        tokenFromD1 = token !== null;
      }
      let deviceDoc = null;
      if (!token) {
        deviceDoc = await fsGetDoc(pid, accessToken, 'devices/' + encodeURIComponent(targetDeviceId));
        if (!deviceDoc) {
          // Same doctrine as /api/send: mark expired + device_not_found
          // everywhere the row/doc exists, same-shape 404.
          if (d1Available(env)) {
            await d1UpdateSignal(env, signalId, { status: 'expired' });
          }
          try {
            await fsPatchFields(pid, accessToken, 'signals/' + encodeURIComponent(signalId), {
              status: { stringValue: 'expired' },
              reason: { stringValue: 'device_not_found' },
            });
          } catch (e) { /* mirror-only; D1 carries the verdict */ }
          return json({ error: 'Device not found' }, 404);
        }
        token = deviceDoc.fcmToken || null;
      }
      if (!token) {
        // No token yet (fresh install mid-registration) — deferred, the
        // same /api/send doctrine: never write "failed" over a catch-up
        // candidate.
        return json({ ok: true, signalId, mirrored, pushed: false, deferred: true }, 200);
      }
      const fcmSend = async (tok) =>
        fetch(
          'https://fcm.googleapis.com/v1/projects/' + encodeURIComponent(pid) + '/messages:send',
          {
            method: 'POST',
            headers: { Authorization: 'Bearer ' + accessToken, 'Content-Type': 'application/json' },
            body: JSON.stringify({
              message: {
                token: tok,
                android: { priority: 'HIGH', ttl: '86400s' },
                data: {
                  signalId: String(signalId),
                  type: String(type),
                  title: String(title),
                  message: String(message),
                  sender: String(senderName),
                  ts: String(createdAtMs),
                },
              },
            }),
          }
        );
      let fcmRes = await fcmSend(token);
      if (!fcmRes.ok) {
        const errText = await fcmRes.text();
        console.error('FCM send failed:', fcmRes.status, errText.slice(0, 300));
        const deadToken =
          /UNREGISTERED/i.test(errText) ||
          (/INVALID_ARGUMENT/i.test(errText) && /token/i.test(errText));
        if (deadToken) {
          // Capture the freshest token from the OTHER surface BEFORE the
          // clears (the clears must not erase the retry candidate): a
          // rotated token the D1 mirror never saw (registerDevice writes
          // Firestore directly), or a D1 token a stale FS read missed.
          let retryTok = null;
          if (tokenFromD1) {
            try {
              const doc = await fsGetDoc(pid, accessToken, 'devices/' + encodeURIComponent(targetDeviceId));
              retryTok = (doc && doc.fcmToken) || null;
            } catch (e) { /* quota/dead FS — no retry candidate */ }
          } else if (d1Available(env)) {
            retryTok = await d1GetDeviceToken(env, targetDeviceId);
          }
          // Clear the dead token on BOTH surfaces — the phone's next
          // heartbeat registers a FRESH one on each.
          if (d1Available(env)) {
            await d1UpsertDevice(env, { deviceId: targetDeviceId, fcmToken: '' });
          }
          try {
            await fsPatchFields(pid, accessToken, 'devices/' + encodeURIComponent(targetDeviceId), {
              fcmToken: { stringValue: '' },
            });
          } catch (e) { /* best-effort */ }
          if (retryTok && retryTok !== token) {
            token = retryTok;
            fcmRes = await fcmSend(retryTok);
          }
        }
      }
      if (fcmRes.ok) {
        pushed = true;
        // Honest-status doctrine (v1.19.6): 'pushed', never 'delivered' —
        // only the receiver's own markSignalDelivered says delivered.
        if (d1Available(env)) {
          await d1UpdateSignal(env, signalId, { status: 'pushed' });
        }
        if (mirrored) {
          try {
            await fsPatchFields(pid, accessToken, 'signals/' + encodeURIComponent(signalId), {
              status: { stringValue: 'pushed' },
              pushedAt: { timestampValue: new Date().toISOString() },
            });
          } catch (e) { /* mirror-only */ }
        }
      } else {
        // Push-channel failure is NOT a kid failure: status stays 'sent'
        // (the pending poll + catch-up still deliver); the app fires the
        // legacy push backends on pushed === false.
        const errText2 = await fcmRes.text().catch(() => '');
        console.error('FCM send retry failed:', fcmRes.status, errText2.slice(0, 300));
      }
    } catch (e) {
      // The push half died AFTER the doc landed — honest partial success:
      // the app learns pushed === false and fires the backup triggers.
      console.error('signal/put push half failed:', e && e.message);
    }
    return json({ ok: true, signalId, mirrored, pushed }, 200);
  } catch (error) {
    return fsErrorJson(error, 'signal/put');
  }
}

// The app's 24 h default TTL (Constants.SIGNAL_TTL_MS) — declared AFTER the
// handler for readability, hoisted like every const above.
const Constants_SignalTtlMs = 24 * 60 * 60 * 1000;

async function handleSigBridgeWrite(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'sigbridge-w/' + verdict.did, SIG_BRIDGE_WRITE_LIMIT, SIG_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const signalId = body && body.signalId;
  if (!signalId || typeof signalId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(signalId)) {
    return json({ error: 'Invalid signalId' }, 400);
  }
  // ONLY the kid-writable result fields are accepted (the rules'
  // mediaFieldsBounded surface); anything else in the body —
  // targetDeviceId, senderUid, type, deliveredAt … — is ignored: the
  // schema below is the whole write surface, so the bridge can never
  // re-target a command or forge owner-only markers.
  const fields = {};
  for (const key of Object.keys(SIG_BRIDGE_STR)) {
    if (body[key] !== undefined && body[key] !== null) {
      const cap = SIG_BRIDGE_STR[key];
      if (typeof body[key] !== 'string' || body[key].length === 0 || body[key].length >= cap) {
        return json({ error: 'bad_field: ' + key }, 400);
      }
      fields[key] = body[key];
    }
  }
  // photoSetComplete: boolean true only (the kid marks its own photo set
  // final; a false write is meaningless and never accepted).
  if (body.photoSetComplete !== undefined && body.photoSetComplete !== null) {
    if (body.photoSetComplete !== true) {
      return json({ error: 'bad_field: photoSetComplete' }, 400);
    }
    fields.photoSetComplete = true;
  }
  // v1.23.60 (RT-E): deliveredAt — a BOOLEAN MARKER, not a value: the
  // client asks for the server's clock ("stamp it now"), exactly like
  // the rec-bridge pins status server-side. Any NON-true value (a
  // client-supplied string, false, a number) is IGNORED exactly like
  // every owner-owned field the schema refuses — a forged timestamp can
  // never land, and an old Worker (pre-v1.23.60) simply never sees the
  // marker while still applying status, so the ack degrades gracefully.
  const deliveredAtStamp = body.deliveredAt === true;
  if (Object.keys(fields).length === 0 && !deliveredAtStamp) {
    return json({ error: 'nothing_to_write' }, 400);
  }
  // v1.23.60 (RT-E): the SS-1 guard, server-side. A PURE delivered ack
  // (status == 'delivered' and NOTHING else in the write) must not
  // resurrect a command that already ended honestly — the app's own
  // markSignalDelivered read-first rule (v1.23.44 SS-1), now impossible
  // to bypass by taking the bridge. Writes that CARRY anything else (the
  // report lanes' payload + delivered, photoSetComplete, failure
  // markers) keep the direct path's blind-write semantics — the payload
  // is the command's RESULT and must land whatever an earlier racing
  // failure marker said.
  const isPureDeliveredAck =
    fields.status === 'delivered' && Object.keys(fields).length === 1;
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const path = 'signals/' + encodeURIComponent(signalId);
    const doc = await fsGetDoc(pid, token, path);
    // Same-shape 404 for "gone" and "not yours" — no registration oracle.
    if (!doc || doc.targetDeviceId !== verdict.did) {
      return json({ error: 'not_found' }, 404);
    }
    if (isPureDeliveredAck) {
      const terminal = ['failed', 'stopped', 'expired', 'delivered'];
      const cur = typeof doc.status === 'string' ? doc.status.toLowerCase() : null;
      if (cur !== null && terminal.includes(cur)) {
        // Idempotent no-op: the command already ended; the ack stays away
        // exactly like the app's own read-first rule keeps it away.
        return json({ ok: true, note: 'already_terminal' }, 200);
      }
    }
    const wrapped = {};
    for (const [k, v] of Object.entries(fields)) {
      wrapped[k] = typeof v === 'boolean' ? { booleanValue: v } : { stringValue: v };
    }
    if (deliveredAtStamp) wrapped.deliveredAt = { timestampValue: new Date().toISOString() };
    await fsPatchFields(pid, token, path, wrapped);
    // v1.23.82 (the D1 round): mirror the dispatch-relevant META into the
    // D1 inbox so the kid's pending poll reflects the new status/delivered
    // state without a Firestore read. Payload fields stay Firestore-only
    // (the owner reads them there) — this mirror is best-effort by design.
    if (d1Available(env)) {
      const meta = {};
      if (fields.status !== undefined) meta.status = fields.status;
      if (deliveredAtStamp) meta.deliveredAt = Date.now();
      if (Object.keys(meta).length) await d1UpdateSignal(env, signalId, meta);
    }
    return json({ ok: true }, 200);
  } catch (error) {
    return fsErrorJson(error, 'sig-bridge/write');
  }
}

async function handleSigBridgePending(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'sigbridge-p/' + verdict.did, SIG_BRIDGE_PENDING_LIMIT, SIG_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  // The deviceId is taken from the TOKEN-side did claim when present and
  // must MATCH the body's deviceId when one is supplied (both flavors of
  // the call are the same phone proving the same identity twice).
  const did = verdict.did;
  if (body && body.deviceId !== undefined && body.deviceId !== null && body.deviceId !== did) {
    return json({ error: 'forbidden: deviceId does not match the session' }, 403);
  }
  // v1.23.82 (the D1 round): D1 IS THE PRIMARY QUERY SURFACE for the
  // pending poll — the exact lane that burned the free plan's 50K daily
  // reads (5,760 polls/day x up to 50 reads on the BD-NAT phone, proven
  // live on 2026-11-20). D1's free tier meters this in the millions of
  // rows/day, so the poll is effectively quota-free. The Firestore path
  // below stays as the FALLBACK for the no-D1 deployment (the KV/R2
  // fail-open doctrine) and keeps its exact v1.23.81 shape.
  if (d1Available(env)) {
    const sinceMs = Number(body && body.since);
    const gated = Number.isFinite(sinceMs) && sinceMs > 0;
    let newestMs = 0;
    if (gated) {
      const probe = await d1NewestCreatedAt(env, did);
      if (probe === null) {
        // D1 unusable (missing table / error) — fall through to Firestore.
      } else {
        newestMs = probe;
        if (newestMs <= sinceMs) {
          return json({ ok: true, signals: [], newestAt: newestMs }, 200);
        }
      }
    }
    const rows = await d1PendingRows(env, did, 50);
    if (rows !== null) {
      for (const r of rows) {
        const rowMs = r.createdAt ? Date.parse(r.createdAt) || 0 : 0;
        if (rowMs > newestMs) newestMs = rowMs;
      }
      return json({ ok: true, signals: rows, newestAt: newestMs }, 200);
    }
    // rows === null: D1 query failed — the Firestore fallback below serves.
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    // The EXACT query the rules make a kid's catch-up carry: equality on
    // targetDeviceId + orderBy createdAt DESC (the app has run this query
    // since v1.4.0, so the index exists). Newest first, one page of 50 —
    // the same CATCHUP_QUERY_LIMIT the app uses.
    const pendingQuery = (limit) => ({
      from: [{ collectionId: 'signals' }],
      where: {
        compositeFilter: {
          op: 'AND',
          filters: [
            {
              fieldFilter: {
                field: { fieldPath: 'targetDeviceId' },
                op: 'EQUAL',
                value: { stringValue: did },
              },
            },
          ],
        },
      },
      orderBy: [{ field: { fieldPath: 'createdAt' }, direction: 'DESCENDING' }],
      limit,
    });
    // v1.23.81 (the quota round) — THE SINCE-GATE. The always-on poller
    // (v1.23.68, 15 s on the BD-NAT phone) pays for EVERY doc this query
    // returns — up to 50 reads per pull, 5,760 pulls/day, the single
    // biggest burner of the free plan's 50K daily reads (the disease this
    // whole round fixes). When the caller passes its newest-seen createdAt
    // watermark (`since`, epoch ms — 0 or absent = the old full pull, so
    // every older app keeps working unchanged), a LIMIT-1 probe reads just
    // the newest row: nothing newer than the watermark -> EMPTY answer at
    // 1 read instead of 50. The full pull only runs when a command doc
    // actually landed. The probe rides the SAME indexed query shape (no
    // new index), and the app forces a periodic since=0 full pull as the
    // same-millisecond-burst safety net (see SignalsListener).
    const sinceMs = Number(body && body.since);
    const gated = Number.isFinite(sinceMs) && sinceMs > 0;
    let newestMs = 0;
    if (gated) {
      const probe = await fsRunQuery(pid, token, pendingQuery(1));
      const f0 = probe.length ? probe[0].fields || {} : {};
      const c0 = f0.createdAt;
      newestMs =
        typeof c0 === 'string' ? Date.parse(c0) || 0 :
        (c0 && typeof c0.toISOString === 'function') ?
          Date.parse(c0.toISOString()) || 0 : 0;
      if (!probe.length || newestMs <= sinceMs) {
        return json({ ok: true, signals: [], newestAt: newestMs }, 200);
      }
    }
    const rows = await fsRunQuery(pid, token, pendingQuery(50));
    // ONLY dispatch-relevant fields are echoed — the app's SignalsListener
    // parse() consumes exactly these; payload fields (screenshots, photos,
    // audio, reports) are never returned to the kid through this lane.
    const signals = [];
    for (const row of rows) {
      const f = row.fields || {};
      const createdAt =
        typeof f.createdAt === 'string' ? f.createdAt :
        (f.createdAt && typeof f.createdAt.toISOString === 'function') ?
          f.createdAt.toISOString() : null;
      const rowMs = createdAt ? Date.parse(createdAt) || 0 : 0;
      if (rowMs > newestMs) newestMs = rowMs;
      signals.push({
        signalId: row.id,
        type: typeof f.type === 'string' ? f.type : '',
        title: typeof f.title === 'string' ? f.title : '',
        message: typeof f.message === 'string' ? f.message : '',
        senderName: typeof f.senderName === 'string' ? f.senderName : null,
        createdAt,
        status: typeof f.status === 'string' ? f.status : null,
      });
    }
    // newestAt: the watermark the poller should carry next — the newest
    // createdAt this poll saw (0 when the did has no docs at all), so an
    // EMPTY answer still advances the caller's clock.
    return json({ ok: true, signals, newestAt: newestMs }, 200);
  } catch (error) {
    return fsErrorJson(error, 'sig-bridge/pending');
  }
}

async function handleDevBridgeWrite(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const did = verdict.did;
  if (body && body.deviceId !== undefined && body.deviceId !== null && body.deviceId !== did) {
    return json({ error: 'forbidden: deviceId does not match the session' }, 403);
  }
  // v1.23.60 (RT-E): locEnc — the SEALED location envelope (audit F-06
  // ciphertext, "lat,lng" under the per-device media key). The rules'
  // kid device-update branch has NO field whitelist (only the identity
  // freeze), so location was always a legal kid write on its own doc —
  // it simply had NO out-of-band lane when the gRPC channel stalls,
  // which is how a live tracking session froze on the owner's map while
  // the phone kept moving. locationUpdatedAt is SERVER-STAMPED (the
  // client cannot forge freshness). A request carrying locEnc is
  // rate-limited under its OWN bucket (a moving tracker writes up to
  // ~30/5 min; the heartbeat/wake lane keeps the original budget).
  const locEnc =
    typeof body.locEnc === 'string' && body.locEnc.length > 0 && body.locEnc.length < 2048
      ? body.locEnc
      : null;
  if (body.locEnc !== undefined && body.locEnc !== null && locEnc === null) {
    return json({ error: 'bad_field: locEnc' }, 400);
  }
  // v1.23.61 (audit DA-2): LANE-BASED metering. The old shape metered
  // EVERY call under the shared devbridge/<did> bucket (30/5 min) FIRST
  // and then ALSO metered a locEnc-carrying call under devbridgeloc/
  // (60/5 min) — double-metering. A moving tracker writes every 10 s
  // (UPLOAD_MIN_INTERVAL_MS) = exactly 30/5 min, so the SHARED bucket
  // was always full: heartbeat presence refreshes 429'd (the
  // "phone is deeply asleep" lie of 2026-11-13 could return) while the
  // dedicated 60-bucket could never bind. The two lanes are naturally
  // disjoint — a locEnc-carrying call refreshes location (and lastSeen);
  // a locEnc-less call is the heartbeat/wake lane — so each call now
  // consumes EXACTLY ONE bucket: its own.
  const laneKey = locEnc !== null ? 'devbridgeloc/' + did : 'devbridge/' + did;
  const laneLimit = locEnc !== null ? DEV_BRIDGE_LOC_LIMIT : DEV_BRIDGE_LIMIT;
  if (!(await allowRequest(env, laneKey, laneLimit, DEV_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  // ONLY the liveness fields are accepted. Identity / pairing / push
  // fields (fcmToken, deviceName, ownerUid, appType, pairAnonUid,
  // accountLinked, linkPublicKey …) are not in the schema at all — this
  // route can never race the pairing channel or forge an identity.
  const str = (v, max) =>
    (typeof v === 'string' && v.length < max) ? v : null;
  const appVersion = str(body.appVersion, 40);
  const net = str(body.net, 20);
  const wifi = str(body.wifi, 64);
  // v1.23.61 (audit idea 2): the channel telemetry snapshot
  // ("stalls,bridgeWrites,lastStallEpochMs,kicks" — BridgeTelemetry).
  // Liveness-adjacent by design: a counter string, never an identity /
  // pairing / push field, exactly like appVersion/net/wifi beside it.
  const btel = str(body.btel, 64);
  if (body.btel !== undefined && btel === null) {
    return json({ error: 'bad_field: btel' }, 400);
  }
  if (body.appVersion !== undefined && appVersion === null) {
    return json({ error: 'bad_field: appVersion' }, 400);
  }
  if (body.net !== undefined && net === null) {
    return json({ error: 'bad_field: net' }, 400);
  }
  if (body.wifi !== undefined && wifi === null) {
    return json({ error: 'bad_field: wifi' }, 400);
  }
  let batt = null;
  if (body.batt !== undefined && body.batt !== null) {
    if (!Number.isInteger(body.batt) || body.batt < -1 || body.batt > 100) {
      return json({ error: 'bad_field: batt' }, 400);
    }
    batt = body.batt;
  }
  let chg = null;
  if (body.chg !== undefined && body.chg !== null) {
    if (typeof body.chg !== 'boolean') {
      return json({ error: 'bad_field: chg' }, 400);
    }
    chg = body.chg;
  }
  let perm = null;
  if (body.perm !== undefined && body.perm !== null) {
    if (typeof body.perm !== 'object' || Array.isArray(body.perm)) {
      return json({ error: 'bad_field: perm' }, 400);
    }
    const keys = Object.keys(body.perm);
    if (keys.length > 24) return json({ error: 'bad_field: perm' }, 400);
    const clean = {};
    for (const k of keys) {
      if (k.length > 24 || typeof body.perm[k] !== 'boolean') {
        return json({ error: 'bad_field: perm' }, 400);
      }
      clean[k] = body.perm[k];
    }
    perm = clean;
  }
  if (
    appVersion === null && net === null && wifi === null &&
    batt === null && chg === null && perm === null &&
    locEnc === null && btel === null
  ) {
    return json({ error: 'nothing_to_write' }, 400);
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const path = 'devices/' + encodeURIComponent(did);
    const dev = await fsGetDoc(pid, token, path);
    // Same-shape 404 for missing (the pairing channel owns creation; this
    // lane only refreshes an EXISTING doc — no registration oracle).
    if (!dev) return json({ error: 'not_found' }, 404);
    const nowIso = new Date().toISOString();
    const fields = {
      lastSeen: { timestampValue: nowIso },
      updatedAt: { timestampValue: nowIso },
    };
    if (appVersion !== null) fields.appVersion = { stringValue: appVersion };
    if (net !== null) fields.net = { stringValue: net };
    if (wifi !== null) fields.wifi = { stringValue: wifi };
    if (btel !== null) fields.btel = { stringValue: btel };
    if (batt !== null) fields.batt = { integerValue: String(batt) };
    if (chg !== null) fields.chg = { booleanValue: chg };
    if (perm !== null) {
      const permFields = {};
      for (const [k, v] of Object.entries(perm)) permFields[k] = { booleanValue: v };
      fields.perm = { mapValue: { fields: permFields } };
    }
    if (locEnc !== null) {
      fields.locEnc = { stringValue: locEnc };
      fields.locationUpdatedAt = { timestampValue: nowIso };
    }
    await fsPatchFields(pid, token, path, fields);
    // v1.23.82 (the D1 round): refresh the device's updatedAt in the D1
    // mirror on every heartbeat/wake — the mirror stays warm for
    // /api/signal/put's token lookup without any extra Firestore read.
    // The fcmToken is deliberately NOT touched here (this lane's schema
    // has no push fields at all).
    if (d1Available(env)) {
      await d1UpsertDevice(env, { deviceId: did });
    }
    return json({ ok: true }, 200);
  } catch (error) {
    return fsErrorJson(error, 'dev-bridge/write');
  }
}

// ---------------------------------------------------------------------------
// v1.23.60 (RT-E) — /api/live-bridge/write: the LIVE-chunk + file-chunk
// upload bridge (the last direct-only kid write lane).
//
// THE FIELD PROBLEM: the kid's LIVE fallback streams (audio / video /
// screen — the Firestore-chunk path a session uses when WebRTC is not
// carrying it) and the file manager's chunked downloads all publish
// through FirestoreRepository.writeLiveChunk — a plain .set() on the
// shared gRPC channel. When that channel is silently black-holed by the
// BD carrier NAT (the exact disease RT-C/RT-D cured for signaling,
// results and recordings), every chunk write burns its 45 s ceiling and
// fails: the LIVE card freezes mid-stream and a file download dies
// halfway with file_upload_failed while the bytes sit in the kid's
// memory. A stalled stream cannot even report itself honestly — the
// failure marker rides the same dead channel.
//
// THE CURE, same as every bridge lane before it: plain HTTPS, one fresh
// request per chunk, ONLY as a fallback after the direct write failed
// (the app's writeLiveChunkResilient keeps a per-stream sticky lane so a
// dead channel costs ONE 45 s stall, then every later chunk rides the
// bridge immediately).
//
// SECURITY (the rules re-implemented, because the service account
// bypasses them — the chunkForKid() branch of kid-aware-10):
//   • caller MUST be a paired kid session (role:"kid") with a did claim;
//   • the PARENT signal doc (signals/{streamId}) MUST exist and target
//     the caller's did (same-shape 404 for missing/foreign — no oracle);
//     the binding is cached per isolate for 10 min (a stream's parent
//     target never changes mid-stream; the cache is bounded to 64
//     streams and simply resets when full);
//   • streamId must match the rules' ^[A-Za-z0-9_-]{1,64}$ chunk alphabet,
//     the chunk doc id is pinned to ^{streamId}__c{seq}$ with seq
//     0..4095, kind is whitelisted to audio/video/screen/file/amr (amr =
//     the v1.24.02 MediaRecorder fallback lane's AMR-NB 3GP clips — the
//     owner decodes them client-side), and data
//     is the app's ENCRYPTED envelope < 900 000 chars (the bridge relays
//     ciphertext, exactly like rec-bridge / sig-bridge);
//   • CREATE-ONLY (fsCreateDocOnly, currentDocument exists:false — the
//     B-1 discipline): a retried chunk is an idempotent 200 only when
//     the EXISTING doc's did equals the caller's; a foreign doc is 403;
//     a compromised kid can never overwrite or clobber another device's
//     chunks;
//   • every field is SERVER-STAMPED except the ciphertext: did comes
//     from the TOKEN, type/status/targetDeviceId are pinned
//     (live_chunk / chunk / "live:"+streamId — the v1.19.9 hybrid shape
//     that passes every deployed rules generation), createdAt is now and
//     expiresAt is now+35 min (the LV-14 early-expiry the 30-min TTL
//     cron honors — a forged long-lived chunk is impossible);
//   • App Check + per-did rate limit 300/5 min (a 2 s-cadence audio
//     stream is ~150/5 min; the route-global ceiling rides allowRequest).
// ---------------------------------------------------------------------------

const LIVE_BRIDGE_LIMIT = 300; // per 5 min per did (2 s audio chunks = ~150/5 min)
const LIVE_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
const LIVE_BRIDGE_STREAM_RE = /^[A-Za-z0-9_-]{1,64}$/;
const LIVE_BRIDGE_KINDS = new Set(['audio', 'video', 'screen', 'file', 'amr']);
const LIVE_BRIDGE_EXPIRES_MS = 35 * 60 * 1000; // mirrors the app's LV-14 stamp
/** Per-isolate parent-binding cache: streamId -> { targetDid, at }.
 * Bounded; a full cache resets (re-reads are one cheap doc get).
 * v1.23.61 (audit DA-5): TWO tightening changes. (1) The TTL dropped
 * 10 min -> 2 min: a stream's parent doc can be DELETED mid-flight (the
 * TTL sweep, the owner's cleanup), and the old 10-min window kept
 * accepting chunk writes for a parent that was already gone — orphan
 * chunks that then sat out their own 35-min expiry. 2 min keeps ~99% of
 * the read-saving on a 2 s-cadence audio stream (60 chunks share one
 * read) while shrinking the stale-parent window 5x. (2) NEGATIVE results
 * are never cached anymore: a missing parent re-reads on the next chunk
 * (cheap, rate-limited) instead of being served from cache, so a stream
 * whose parent appears late is admitted immediately. */
const LIVE_PARENT_CACHE = new Map();
const LIVE_PARENT_CACHE_MS = 2 * 60 * 1000;
const LIVE_PARENT_CACHE_MAX = 64;

async function liveParentTargetsKid(pid, token, streamId, did) {
  const cached = LIVE_PARENT_CACHE.get(streamId);
  if (cached && Date.now() - cached.at < LIVE_PARENT_CACHE_MS) {
    return cached.targetDid === did;
  }
  const parent = await fsGetDoc(pid, token, 'signals/' + encodeURIComponent(streamId));
  // The signals doc's device-target field is targetDeviceId (the same
  // field the sig-bridge binding checks — the first draft of this cache
  // read a nonexistent targetDid and every chunk 404'd; the live-bridge
  // test suite's happy path catches exactly this).
  const targetDid = parent ? parent.targetDeviceId : null;
  // DA-5: cache POSITIVE bindings only — a missing parent is re-read on
  // the next chunk instead of being served stale for minutes.
  if (parent) {
    if (LIVE_PARENT_CACHE.size >= LIVE_PARENT_CACHE_MAX) LIVE_PARENT_CACHE.clear();
    LIVE_PARENT_CACHE.set(streamId, { targetDid, at: Date.now() });
  } else {
    LIVE_PARENT_CACHE.delete(streamId);
  }
  return targetDid === did;
}

async function handleLiveBridgeWrite(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'livebridge/' + verdict.did, LIVE_BRIDGE_LIMIT, LIVE_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const streamId = body && body.streamId;
  if (!streamId || typeof streamId !== 'string' || !LIVE_BRIDGE_STREAM_RE.test(streamId)) {
    return json({ error: 'Invalid streamId' }, 400);
  }
  const seq = body.seq;
  if (!Number.isInteger(seq) || seq < 0 || seq > 4095) {
    return json({ error: 'Invalid seq' }, 400);
  }
  const kind = body.kind;
  if (!kind || typeof kind !== 'string' || !LIVE_BRIDGE_KINDS.has(kind)) {
    return json({ error: 'bad_field: kind' }, 400);
  }
  const data = body.data;
  if (!data || typeof data !== 'string' || data.length >= 900000) {
    return json({ error: 'bad_field: data' }, 400);
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    // Parent binding — the chunkForKid() rule: the parent signal must
    // target THIS kid. Same-shape 404 for missing and foreign (no oracle).
    if (!(await liveParentTargetsKid(pid, token, streamId, verdict.did))) {
      return json({ error: 'not_found' }, 404);
    }
    const chunkDocId = streamId + '__c' + seq;
    const now = new Date();
    const nowIso = now.toISOString();
    // The EXACT hybrid shape FirestoreRepository.writeLiveChunk writes —
    // every field SERVER-side except the ciphertext, so the bridge can
    // never forge a command-shaped doc or extend a chunk's TTL.
    const created = await fsCreateDocOnly(pid, token, 'signals/' + encodeURIComponent(chunkDocId), {
      signalId: { stringValue: chunkDocId },
      targetDeviceId: { stringValue: 'live:' + streamId.slice(0, 120) },
      type: { stringValue: 'live_chunk' },
      status: { stringValue: 'chunk' },
      liveStreamId: { stringValue: streamId },
      seq: { integerValue: String(seq) },
      kind: { stringValue: kind },
      did: { stringValue: verdict.did },
      expiresAt: { timestampValue: new Date(now.getTime() + LIVE_BRIDGE_EXPIRES_MS).toISOString() },
      data: { stringValue: data },
      createdAt: { timestampValue: nowIso },
    });
    if (!created) {
      // CREATE-ONLY (B-1): a retried chunk is idempotent ONLY for the
      // same did; a doc that belongs to another device is refused.
      const existing = await fsGetDoc(pid, token, 'signals/' + encodeURIComponent(chunkDocId));
      if (!existing || existing.did !== verdict.did) {
        return json({ error: 'forbidden: chunk doc belongs to another device' }, 403);
      }
      return json({ ok: true, note: 'already_uploaded' }, 200);
    }
    return json({ ok: true }, 200);
  } catch (error) {
    return fsErrorJson(error, 'live-bridge/write');
  }
}

// ---------------------------------------------------------------------------
// v1.23.61 (RT-F) — /api/read-bridge/get: THE OWNER-SIDE READ LANE.
//
// Every out-of-band lane from RT-C (v1.23.54) through RT-E (v1.23.60)
// rescued the KID's writes and polls; the OWNER's reads stayed
// gRPC-only. The owner rides the SAME BD carrier NAT: when the owner's
// Firestore channel black-holes, an already-uploaded screenshot died as
// "capture lost" (the last-chance one-shot read stalled on the same dead
// channel), the kid's LIVE answer never arrived (the offer poll was
// direct-only), and the LIVE card froze mid-stream while the chunks sat
// on the server. This route is the mirror cure: ONE plain-HTTPS POST
// with a doc path from a fixed family, answered with the collection's
// read whitelist.
//
// SECURITY (the rules re-implemented, because the service account
// bypasses them):
//   * caller MUST be a verified signed-in identity of THIS project that is
//     EITHER a paired kid (role='kid' + did claim) OR the ONE owner
//     account (email == OWNER_EMAIL secret — v1.23.73 audit BE-02:
//     anonymous tokens verify fine and carry neither, so "non-kid"
//     alone is NOT owner proof; a missing OWNER_EMAIL fails closed);
//   * per-collection ownership: a kid reads ONLY the signals that target
//     it (targetDeviceId == did), ONLY the live chunks it wrote
//     (doc did == its did), ONLY its own session docs (targetDid == did)
//     and ONLY its own device doc; the owner account may read
//     anything (it is the account that owns the data — the same access
//     the Firestore rules give it);
//   * MISSING and FOREIGN answer the SAME 404 (no oracle — a probe
//     cannot distinguish "someone else's kid has a session" from "no
//     such doc");
//   * field WHITELISTS per collection (below) — the owner gets the
//     result/session/liveness fields its UI consumes, never more;
//     identity secrets (fcmToken, pairAnonUid, ownerUid, linkPublicKey)
//     are not in ANY whitelist;
//   * App Check + per-identity rate limit 120/5 min (a 3 s-cadence
//     starved-chunk poller uses ~100/5 min; the ladder-level one-shot
//     reads are a handful) + the route-global ceiling.
// ---------------------------------------------------------------------------

const READ_BRIDGE_LIMIT = 120; // per 5 min per identity
const READ_BRIDGE_WINDOW_MS = 5 * 60 * 1000;
const READ_BRIDGE_PATH_RE = /^(signals|rt_sessions|devices)\/([A-Za-z0-9_-]{1,128})$/;
const READ_BRIDGE_CHUNK_RE = /^([A-Za-z0-9_-]{1,64})__c(\d{1,4})$/;
/** Command-doc result fields (what readSignalResultOnce consumes +
 *  dispatch metadata). NO chunk payloads here — chunks are their own
 *  shape below. */
const READ_BRIDGE_SIGNAL_FIELDS = [
  'signalId', 'targetDeviceId', 'type', 'title', 'message', 'senderName',
  'status', 'failReason', 'stopReason',
  'screenshotBase64', 'frontImageBase64', 'backImageBase64', 'audioBase64',
  'usageReport', 'photoSetComplete', 'frontPhotoError', 'backPhotoError',
  // v1.23.70 (audit #3): the four REPORT result fields. The capture lanes
  // had their fast lane since v1.23.64, but Usage / Calls / Notifications
  // / File Manager were listener-only on the owner side — an owner whose
  // Firestore channel stalled lost all four until the channel healed.
  // The Android readSignalResultOnce + the resilient report observers
  // now poll this lane exactly like the capture ladders do.
  'callsReport', 'notifReport', 'fileList', 'fileDone',
  'deliveredAt', 'pushedAt', 'createdAt', 'expiresAt', 'updatedAt',
];
const READ_BRIDGE_CHUNK_FIELDS = [
  'liveStreamId', 'seq', 'kind', 'did', 'data', 'createdAt', 'expiresAt',
];
const READ_BRIDGE_SESSION_FIELDS = [
  'kind', 'status', 'offerSdp', 'answerSdp', 'kidCandidates',
  'ownerCandidates', 'kidDiag', 'ownerIce', 'kidIce', 'stopReason',
  'targetDid', 'createdAt', 'updatedAt',
];
const READ_BRIDGE_DEVICE_FIELDS = [
  'deviceId', 'deviceName', 'appType', 'appVersion', 'platform',
  'net', 'wifi', 'batt', 'chg', 'perm', 'lastSeen', 'updatedAt',
  'createdAt', 'locationUpdatedAt', 'locEnc', 'btel',
  'callRecPending', 'callRecMuted', 'phoneMuted', 'callRecOn',
  'silentAlertAt',
];

function readBridgePick(doc, allowed) {
  const out = {};
  for (const k of allowed) {
    if (k in doc) out[k] = doc[k];
  }
  return out;
}

async function handleReadBridgeGet(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  const isKid = verdict.role === 'kid' && !!verdict.did;
  // v1.23.61: either role may use the lane — the per-path ownership
  // checks below are the real gate.
  const identity = isKid ? verdict.did : (verdict.email || verdict.uid || 'unknown');
  // v1.23.73 (audit BE-02): an anonymous token verifies fine and has no
  // role claim — "not a paired kid" must NOT read as "the owner". Only
  // the OWNER_EMAIL account session (or a paired kid above) proceeds.
  if (!isKid && !ownerEmailOk(verdict, env)) {
    return json({ error: 'forbidden: only the owner account may use this lane' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'readbridge/' + identity, READ_BRIDGE_LIMIT, READ_BRIDGE_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const path = body && body.path;
  if (typeof path !== 'string' || !READ_BRIDGE_PATH_RE.test(path)) {
    return json({ error: 'bad_path' }, 400);
  }
  try {
    const token = await getAccessToken(sa);
    const pid = sa.project_id;
    const doc = await fsGetDoc(pid, token, path);
    // Same-shape 404 for missing AND foreign — no oracle.
    if (!doc) return json({ error: 'not_found' }, 404);
    const m = path.match(READ_BRIDGE_PATH_RE);
    const coll = m[1];
    const docId = m[2];
    if (coll === 'signals') {
      if (READ_BRIDGE_CHUNK_RE.test(docId)) {
        // A live chunk: the kid that WROTE it may read it; the owner may
        // read any (the owner's LIVE card consumes the stream).
        if (isKid && doc.did !== verdict.did) return json({ error: 'not_found' }, 404);
        return json({ ok: true, doc: readBridgePick(doc, READ_BRIDGE_CHUNK_FIELDS) }, 200);
      }
      // A command doc: the kid it targets may read it; the owner may read
      // any (the same binding /api/sig-bridge/write enforces).
      if (isKid && doc.targetDeviceId !== verdict.did) return json({ error: 'not_found' }, 404);
      return json({ ok: true, doc: readBridgePick(doc, READ_BRIDGE_SIGNAL_FIELDS) }, 200);
    }
    if (coll === 'rt_sessions') {
      if (isKid && doc.targetDid !== verdict.did) return json({ error: 'not_found' }, 404);
      return json({ ok: true, doc: readBridgePick(doc, READ_BRIDGE_SESSION_FIELDS) }, 200);
    }
    // devices: a kid reads ONLY its own doc; the owner reads any.
    if (isKid && docId !== verdict.did) return json({ error: 'not_found' }, 404);
    return json({ ok: true, doc: readBridgePick(doc, READ_BRIDGE_DEVICE_FIELDS) }, 200);
  } catch (error) {
    return fsErrorJson(error, 'read-bridge/get');
  }
}

// ---------------------------------------------------------------------------
// v1.23.61 (audit idea 5) — /api/media/{put,get,delete}: THE R2 MEDIA LANE.
//
// STAGED ACTIVATION (the RATE_LIMIT_KV pattern from v1.23.6): every
// route answers 503 r2_not_configured until the MEDIA_R2 bucket binding
// exists — see wrangler.toml's commented block for the two-command
// enable. The routes + app client + tests ship now so the file-manager
// migration is a follow-up train that touches no new infrastructure.
//
// SECURITY (mirrored server-side because the service account bypasses
// nothing here — R2 is Worker-only storage):
//   * PUT is KID-ONLY (uploads are device-sourced by design) and every
//     key MUST start with the caller's did + "/" — a kid can only ever
//     write inside its own namespace; create-only (a head() first, 409
//     on an existing key), so a retried upload can never clobber
//     another phone's object;
//   * GET/DELETE: ONLY the owner account (email == OWNER_EMAIL, v1.23.73
//     audit BE-03 — anonymous "non-kid" identities are refused); a kid
//     ONLY inside its own namespace;
//   * payloads are the app's ENCRYPTED envelope strings — the bucket
//     only ever sees ciphertext; the Worker stores the base64 string
//     verbatim (no transcode) and stamps did + createdAt custom
//     metadata;
//   * App Check + per-did rate limits (put 30/5 min, get 120/5 min,
//     delete 30/5 min) + the route-global ceilings;
//   * the 30-min cron sweeps objects older than 7 days (R2 has no
//     native TTL; [mediaR2Sweep], bounded per run).
// ---------------------------------------------------------------------------

const MEDIA_PUT_LIMIT = 30;
const MEDIA_GET_LIMIT = 120;
const MEDIA_DEL_LIMIT = 30;
const MEDIA_WINDOW_MS = 5 * 60 * 1000;
const MEDIA_KEY_RE = /^[A-Za-z0-9_/.-]{1,200}$/;
const MEDIA_MAX_BODY_CHARS = 25 * 1000 * 1000; // ~18.7 MB binary as base64
const MEDIA_R2_TTL_MS = 7 * 24 * 60 * 60 * 1000; // cron sweep horizon
// Round 2 fix (backend#1): PER-DEVICE STORAGE QUOTA. The 30/5-min put rate
// limit alone let one hostile paired kid park ~160 GB/day of junk chunks in
// the bucket (30 x ~18.7 MB every 5 min; nothing is swept before 7 days).
// A put that would push the caller's did namespace past EITHER cap is
// refused. Honest traffic sits orders of magnitude below both: HD photo
// copies (~3-5 MB, a handful per command) + 8 MB file chunks, deleted by
// the owner on read and by the 7-day cron sweep.
const MEDIA_DEVICE_MAX_BYTES = 2 * 1024 * 1024 * 1024; // 2 GiB pending per did
const MEDIA_DEVICE_MAX_OBJECTS = 5000; // and at most this many pending objects
const MEDIA_LIST_PAGE = 1000; // R2 list() page ceiling

/** Round 2 fix (backend#1): true when the did's R2 namespace already holds
 *  >= MEDIA_DEVICE_MAX_OBJECTS pending objects, or would exceed
 *  MEDIA_DEVICE_MAX_BYTES once [incomingBytes] lands. Bounded prefix list
 *  (at most MEDIA_DEVICE_MAX_OBJECTS entries examined) — one extra R2 list
 *  op per put, cheap next to the put itself. */
async function mediaNamespaceOverQuota(bucket, did, incomingBytes) {
  let bytes = 0;
  let count = 0;
  let cursor;
  // Enough pages to examine MEDIA_DEVICE_MAX_OBJECTS entries (+1 guards a
  // short final page); the count check below fires first at the object cap.
  const maxPages = Math.ceil(MEDIA_DEVICE_MAX_OBJECTS / MEDIA_LIST_PAGE) + 1;
  for (let page = 0; page < maxPages; page++) {
    const listing = await bucket.list(
      cursor
        ? { prefix: did + '/', limit: MEDIA_LIST_PAGE, cursor }
        : { prefix: did + '/', limit: MEDIA_LIST_PAGE }
    );
    for (const obj of listing.objects || []) {
      bytes += Number(obj.size) || 0;
      count++;
    }
    if (bytes + incomingBytes > MEDIA_DEVICE_MAX_BYTES) return true;
    if (count >= MEDIA_DEVICE_MAX_OBJECTS) return true;
    if (!listing.truncated || !listing.cursor) return false;
    cursor = listing.cursor;
  }
  return false; // page budget exhausted without hitting either cap
}

function mediaR2(env) {
  return env && env.MEDIA_R2 ? env.MEDIA_R2 : null;
}

async function handleMediaPut(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const bucket = mediaR2(env);
  if (!bucket) return json({ error: 'r2_not_configured' }, 503);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  if (verdict.role !== 'kid' || !verdict.did) {
    return json({ error: 'forbidden: not a paired kid session' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'mediaput/' + verdict.did, MEDIA_PUT_LIMIT, MEDIA_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  // Round 2 fix (backend#5): cheap Content-Length pre-check BEFORE the JSON
  // parse. The 25M-char data cap used to fire only AFTER request.json() had
  // already parsed the whole body — a hostile paired kid could force the
  // isolate to chew a ~100 MB JSON just to get a 400. The honest body is the
  // data envelope (ASCII, never JSON-escaped) plus a few hundred wrapper
  // chars, so anything fatter than the cap + slack is rejected unread.
  // (Chunked bodies without Content-Length fall through to the data cap.)
  const contentLen = Number(request.headers.get('content-length') || '0');
  if (contentLen > MEDIA_MAX_BODY_CHARS + 4096) {
    return json({ error: 'body_too_large' }, 413);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const key = body && body.key;
  const data = body && body.data;
  if (typeof key !== 'string' || !MEDIA_KEY_RE.test(key)) {
    return json({ error: 'bad_field: key' }, 400);
  }
  // Namespace rule: the key MUST live under the caller's own did.
  if (!key.startsWith(verdict.did + '/')) {
    return json({ error: 'forbidden: key outside your namespace' }, 403);
  }
  if (typeof data !== 'string' || data.length === 0 || data.length >= MEDIA_MAX_BODY_CHARS) {
    return json({ error: 'bad_field: data' }, 400);
  }
  // Round 2 fix (backend#1): the per-device storage quota gate (see
  // [mediaNamespaceOverQuota]). 429, not 403: this is a budget, and the
  // client's retry ladder treats it like rate limiting — the owner freeing
  // space (or the 7-day sweep) re-opens the lane without any app change.
  try {
    if (await mediaNamespaceOverQuota(bucket, verdict.did, data.length)) {
      return json({ error: 'device_media_quota' }, 429);
    }
  } catch (e) {
    // Best-effort by the KV/R2 doctrine: a listing error must not 500 the
    // lane — the per-did rate limit + the 7-day sweep still bound abuse.
    console.warn('media/put: quota list failed, allowing —', e && e.message);
  }
  try {
    // Fast path: an existing key answers the honest 409 with ONE R2 op
    // (the common retried-upload case — the client folds it into
    // SUCCESS, MED-01 v1.23.75).
    const existing = await bucket.head(key);
    if (existing) return json({ error: 'already_exists' }, 409);
    // v1.23.76: head-then-put is NOT atomic — two writers of the same key
    // could both pass the head and the LAST put silently clobbered the
    // winner's bytes (the create-only contract was a comment, not a
    // property). The put itself is now a CONDITIONAL WRITE
    // (If-None-Match: '*', the R2 conditional-write contract — create
    // only when the key is absent, evaluated atomically server-side):
    // the race's loser gets null instead of a clobber.
    const stored = await bucket.put(key, data, {
      onlyIf: new Headers({ 'If-None-Match': '*' }),
      customMetadata: { did: verdict.did, createdAt: new Date().toISOString() },
    });
    if (!stored) {
      // null = the precondition failed. Normally the object appeared
      // between the head and the put (the race) — same honest 409 as the
      // fast path, and the client folds it the same way. Belt and
      // braces: a runtime that refused a create-only write over an
      // ABSENT key (nothing stored at all) would read as a silent
      // capture loss THROUGH that fold — one disambiguating head()
      // before answering, and a loud 500 if nothing actually landed.
      const verify = await bucket.head(key);
      if (!verify) {
        console.error(
          'media/put: conditional write refused over an ABSENT key — nothing stored',
          key
        );
        return json({ error: 'internal_error' }, 500);
      }
      return json({ error: 'already_exists' }, 409);
    }
    return json({ ok: true }, 200);
  } catch (error) {
    console.error('media/put error:', error && error.message);
    return json({ error: 'internal_error' }, 500);
  }
}

async function handleMediaGet(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const bucket = mediaR2(env);
  if (!bucket) return json({ error: 'r2_not_configured' }, 503);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  const isKid = verdict.role === 'kid' && !!verdict.did;
  const identity = isKid ? verdict.did : (verdict.email || verdict.uid || 'unknown');
  // v1.23.73 (audit BE-03): anonymous tokens carry no role — without this
  // gate anyone with the public API key could GET any device's media by
  // key.
  if (!isKid && !ownerEmailOk(verdict, env)) {
    return json({ error: 'forbidden: only the owner account may read media' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'mediaget/' + identity, MEDIA_GET_LIMIT, MEDIA_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const key = body && body.key;
  if (typeof key !== 'string' || !MEDIA_KEY_RE.test(key)) {
    return json({ error: 'bad_field: key' }, 400);
  }
  if (isKid && !key.startsWith(verdict.did + '/')) {
    return json({ error: 'not_found' }, 404);
  }
  try {
    const obj = await bucket.get(key);
    if (!obj) return json({ error: 'not_found' }, 404);
    const text = await obj.text();
    return json({ ok: true, data: text }, 200);
  } catch (error) {
    console.error('media/get error:', error && error.message);
    return json({ error: 'internal_error' }, 500);
  }
}

async function handleMediaDelete(request, env) {
  if (request.method !== 'POST') return json({ error: 'Method not allowed' }, 405);
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  const bucket = mediaR2(env);
  if (!bucket) return json({ error: 'r2_not_configured' }, 503);
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  const isKid = verdict.role === 'kid' && !!verdict.did;
  const identity = isKid ? verdict.did : (verdict.email || verdict.uid || 'unknown');
  // v1.23.73 (audit BE-03): the destructive twin — an anonymous identity
  // must never delete another phone's objects.
  if (!isKid && !ownerEmailOk(verdict, env)) {
    return json({ error: 'forbidden: only the owner account may delete media' }, 403);
  }
  if (!(await appCheckOk(request, env))) return json({ error: 'app_check_failed' }, 403);
  if (!(await allowRequest(env, 'mediadel/' + identity, MEDIA_DEL_LIMIT, MEDIA_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  let body;
  try {
    body = await request.json();
  } catch {
    return json({ error: 'Invalid JSON body' }, 400);
  }
  const key = body && body.key;
  if (typeof key !== 'string' || !MEDIA_KEY_RE.test(key)) {
    return json({ error: 'bad_field: key' }, 400);
  }
  if (isKid && !key.startsWith(verdict.did + '/')) {
    return json({ error: 'not_found' }, 404);
  }
  try {
    await bucket.delete(key); // idempotent — a missing key is still ok
    return json({ ok: true }, 200);
  } catch (error) {
    console.error('media/delete error:', error && error.message);
    return json({ error: 'internal_error' }, 500);
  }
}

/** v1.23.61 (idea 5): the R2 TTL pass the 30-min cron runs — R2 has no
 *  native expiry, so this lists objects and deletes the ones older than
 *  [MEDIA_R2_TTL_MS]. No-op when the binding is absent.
 *  Round 2 fix (backend#2): the pass now CURSOR-PAGINATES (bounded at 1000
 *  objects per run). The old single list({limit:100}) returns the first 100
 *  keys in LEXICOGRAPHIC order — with more than 100 objects in the bucket,
 *  every key sorted after that page was never seen by the sweep, so the
 *  7-day TTL was unenforceable exactly when the bucket grew (junk outlived
 *  its retention forever). 10 pages x 100 keeps one pass inside the cron's
 *  CPU budget; the next 30-min run continues where this one stopped. */
async function mediaR2Sweep(env) {
  const bucket = mediaR2(env);
  if (!bucket) return 0;
  const cutoff = Date.now() - MEDIA_R2_TTL_MS;
  let deleted = 0;
  let cursor;
  for (let page = 0; page < 10; page++) {
    const listing = await bucket.list(cursor ? { limit: 100, cursor } : { limit: 100 });
    for (const obj of listing.objects || []) {
      const uploaded = obj.uploaded ? Date.parse(obj.uploaded) : NaN;
      if (!Number.isFinite(uploaded) || uploaded >= cutoff) continue;
      try {
        await bucket.delete(obj.key);
        deleted++;
      } catch (e) {
        console.warn('media r2 sweep delete failed:', obj.key, e && e.message);
      }
    }
    if (!listing.truncated || !listing.cursor) break;
    cursor = listing.cursor;
  }
  if (deleted) console.log('media r2 sweep: ' + deleted + ' object(s) removed (7-day TTL)');
  return deleted;
}

// ---------------------------------------------------------------------------
// v1.23.61 (audit idea 7) — /api/appcheck-stats: THE APP CHECK TELEMETRY
// READOUT (owner-only).
//
// The ENFORCE_APP_CHECK flip has been a guess since v1.21.0 because
// nobody could SEE what phones actually send: observation mode logs a
// line per bad token but nothing counts the ABSENT headers (the verdict
// that matters for the flip — a fleet of honest phones with no Play
// Integrity token must NEVER be locked out). [appCheckOk] now counts
// every verdict into per-day KV counters (best-effort, never blocking),
// and this route returns the recent windows so the flip becomes a DATA
// decision: flip only when 'ok' dominates and 'absent' is ~zero for a
// full week.
// ---------------------------------------------------------------------------

const APPCHECK_KINDS = ['ok', 'invalid_allowed', 'invalid_blocked', 'absent', 'absent_blocked'];

async function appCheckCount(env, kind) {
  const kv = env && env.RATE_LIMIT_KV;
  if (!kv) return; // telemetry is best-effort; no KV = no counters
  try {
    const day = Math.floor(Date.now() / 86400000);
    const key = 'acstat/' + kind + '/' + day;
    const cur = parseInt((await kv.get(key)) || '0', 10);
    await kv.put(key, String(cur + 1), { expirationTtl: 35 * 86400 });
  } catch (e) {
    // never let telemetry break a route
  }
}

async function handleAppCheckStats(request, env) {
  if (request.method !== 'POST' && request.method !== 'GET') {
    return json({ error: 'Method not allowed' }, 405);
  }
  const sa = serviceAccount(env);
  if (!sa) return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  // requireEmail:false — kid custom tokens carry no email claim; the
  // role check below is the real gate (a kid must see a clean 403, not a
  // misleading 401).
  const verdict = await verifyIdToken(request, sa, { requireEmail: false }).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  if (!verdict.ok) return json({ error: 'unauthorized: ' + verdict.reason }, 401);
  // OWNER-ONLY (the same gate /api/send uses): kid sessions have no
  // business reading fleet telemetry.
  if (verdict.role === 'kid') {
    return json({ error: 'forbidden: kid session' }, 403);
  }
  // v1.23.70 (audit #5): fail CLOSED on a missing OWNER_EMAIL, exactly
  // like /api/send (line ~2046) — the old `env.OWNER_EMAIL && ...` guard
  // skipped the ownership check entirely when the secret was absent, so
  // ANY non-kid identity of this project could read the fleet telemetry.
  // Production always has the secret (a missing one 500s /api/send), so
  // this is consistency, not a live hole — but consistency is the point.
  if (!env.OWNER_EMAIL) {
    return json({ error: 'owner_email_not_configured' }, 500);
  }
  if (String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
    return json({ error: 'forbidden: not the owner account' }, 403);
  }
  if (!(await allowRequest(env, 'acstats/' + (verdict.email || 'owner'), 10, MEDIA_WINDOW_MS))) {
    return json({ error: 'rate_limited' }, 429);
  }
  const kv = env && env.RATE_LIMIT_KV;
  if (!kv) return json({ ok: true, note: 'no_kv_binding', days: [] }, 200);
  try {
    const today = Math.floor(Date.now() / 86400000);
    const days = [];
    for (let d = today - 6; d <= today; d++) {
      const row = { day: d };
      for (const kind of APPCHECK_KINDS) {
        row[kind] = parseInt((await kv.get('acstat/' + kind + '/' + d)) || '0', 10);
      }
      days.push(row);
    }
    return json({ ok: true, enforce: env.ENFORCE_APP_CHECK === '1', days }, 200);
  } catch (e) {
    console.error('appcheck-stats error:', e && e.message);
    return json({ ok: true, note: 'kv_unreadable', days: [] }, 200);
  }
}

// ---------------------------------------------------------------------------
// /api/health — v1.22.14 (audit C2): a side-effect-free probe that actually
// exercises the SERVICE_ACCOUNT path. The CI smoke's /api/send probe always
// stopped at the auth gate (401), so a broken SERVICE_ACCOUNT secret could
// pass every deploy green and only fail in production on the next real send.
// This endpoint mints the SA access token (the exact getAccessToken call the
// send path uses — cached, so repeated probes are free) and reports ok.
// Rate-limited hard per IP; the response never contains secret material.
// ---------------------------------------------------------------------------

async function handleHealth(request, env) {
  if (request.method !== 'GET') {
    return json({ error: 'Method not allowed' }, 405);
  }
  const ip = (request.headers.get('CF-Connecting-IP') || 'unknown').slice(0, 64);
  if (!(await allowRequest(env, 'health/' + ip, 10, 5 * 60 * 1000))) {
    return json({ error: 'rate_limited' }, 429);
  }
  const sa = serviceAccount(env);
  if (!sa) {
    return json({ ok: false, error: 'SERVICE_ACCOUNT secret not configured' }, 500);
  }
  try {
    await getAccessToken(sa);
    return json({ ok: true, project: sa.project_id }, 200);
  } catch (e) {
    // v1.23.76 (L-76 doctrine): the honest reason goes to the LOG; the
    // anonymous prober gets a CLASS, not the upstream OAuth error text
    // (google's messages carry grant details, request shapes and
    // sometimes the SA client_email — free recon for anyone who can
    // reach /api/health, which is unauthenticated by design).
    const reason = ((e && e.message) || 'unknown').slice(0, 300);
    console.error('health: SA token mint failed —', reason);
    return json({ ok: false, error: 'sa_token_mint_failed' }, 500);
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
    // v1.23.11: the same pass also runs the SILENCE WATCHDOG — one extra
    // indexed query per run, zero extra infra (see silenceWatchdog).
    ctx.waitUntil(
      silenceWatchdog(env).catch((e) =>
        console.error('silence watchdog crashed:', e && e.message)
      )
    );
  },

  async fetch(request, env, ctx) {
    // v1.23.33 (audit L-78): EXACT pathname matches only — the old
    // .endsWith() routing sent /foo/turn and /anything/health into the
    // handlers (suffix spoofing surface, plus path confusion in logs).
    // /turn and /health stay as exact legacy aliases for pre-v1.18 clients.
    const path = new URL(request.url).pathname.toLowerCase();
    if (path === '/api/health' || path === '/health') {
      return handleHealth(request, env);
    }
    if (path === '/api/turn' || path === '/turn') {
      return handleTurn(request, env);
    }
    if (path === '/api/pair/register') {
      return handlePairRegister(request, env);
    }
    if (path === '/api/pair/poll') {
      return handlePairPoll(request, env);
    }
    if (path === '/api/pair/report') {
      return handlePairReport(request, env);
    }
    // v1.21.0 security routes (all observation mode — see the header).
    if (path === '/api/pair/token') {
      return handlePairToken(request, env, ctx);
    }
    if (path === '/api/key') {
      return handleKey(request, env, ctx);
    }
    // v1.23.54 (RT-C): the kid's out-of-band HTTPS signaling bridge — see
    // the handler block above for the full rationale.
    if (path === '/api/rt-bridge/session') {
      return handleRtBridgeSession(request, env);
    }
    if (path === '/api/rt-bridge/write') {
      return handleRtBridgeWrite(request, env);
    }
    // v1.23.55: the kid's out-of-band RECORDINGS upload bridge (the RT-C
    // cure applied to the call-recording queue — see the handler block).
    if (path === '/api/rec-bridge/write') {
      return handleRecBridgeWrite(request, env);
    }
    // v1.23.59 (RT-D): the signals + presence lanes — screenshot/photo/
    // audio result writes, the catch-up pending poll, and the device
    // liveness refresh (see the handler block above each handler).
    if (path === '/api/sig-bridge/write') {
      return handleSigBridgeWrite(request, env);
    }
    if (path === '/api/sig-bridge/pending') {
      return handleSigBridgePending(request, env);
    }
    if (path === '/api/dev-bridge/write') {
      return handleDevBridgeWrite(request, env);
    }
    // v1.23.60 (RT-E): the LIVE-chunk + file-chunk upload lane — the last
    // direct-only kid write gets its out-of-band escape (see the handler
    // block above each handler).
    if (path === '/api/live-bridge/write') {
      return handleLiveBridgeWrite(request, env);
    }
    // v1.23.61 (RT-F): the owner-side READ lane — signals results, live
    // chunks, session docs, device docs (see the handler block above).
    if (path === '/api/read-bridge/get') {
      return handleReadBridgeGet(request, env);
    }
    // v1.23.61 (audit idea 5): the R2 media lane (staged — 503 until the
    // MEDIA_R2 binding exists; see the handler block + wrangler.toml).
    if (path === '/api/media/put') {
      return handleMediaPut(request, env);
    }
    if (path === '/api/media/get') {
      return handleMediaGet(request, env);
    }
    if (path === '/api/media/delete') {
      return handleMediaDelete(request, env);
    }
    // v1.23.61 (audit idea 7): the App Check telemetry readout
    // (owner-only; see the handler block above).
    if (path === '/api/appcheck-stats') {
      return handleAppCheckStats(request, env);
    }
    // v1.23.82 (the D1 round): the owner's ONE-CALL send lane — D1 inbox
    // insert + Firestore mirror + FCM push (see handleSignalPut).
    if (path === '/api/signal/put') {
      return handleSignalPut(request, env);
    }
    // v1.23.57 (full audit B-6): /api/send is matched EXACTLY like every
    // other route — the old fallthrough ran the owner-authenticated send
    // flow for ANY unmatched POST path (POST /, /api/sendx, /anything),
    // contradicting the L-78 exact-match policy this router advertises and
    // blurring logs / abuse attribution.
    if (path !== '/api/send') {
      return json({ error: 'Not found' }, 404);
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
      // v1.21.2: kid sessions must NEVER use the owner-only push trigger.
      // A custom-token session for the shared account's uid CAN carry the
      // account's email claim (the securetoken backend copies it from the
      // user record), which would make the email check above pass — so the
      // role claim is the authoritative rejection here. Only the owner app
      // (full flavor) ever calls /api/send; a swapped kid phone has no
      // legitimate use for it.
      if (verdict.role === 'kid') {
        return json({ error: 'forbidden: kid session' }, 403);
      }
      // v1.23.33 (audit M-64): App Check on the push trigger — the header
      // comment had claimed "every new route" since v1.21.0, but /api/send
      // (and the three pairing routes, fixed in their handlers) never
      // actually checked the header.
      if (!(await appCheckOk(request, env))) {
        return json({ error: 'app_check_failed' }, 403);
      }
      const identity = 'id:' + verdict.email;
      if (!(await allowRequest(env, 'send/' + identity, SEND_LIMIT, SEND_WINDOW_MS))) {
        return json({ error: 'rate_limited' }, 429);
      }

      const token = await getAccessToken(sa);
      const pid = sa.project_id;

      const signal = await fsGetDoc(pid, token, 'signals/' + encodeURIComponent(signalId));
      if (!signal) return json({ error: 'Signal not found' }, 404);

      const targetDeviceId = signal.targetDeviceId;
      // v1.23.82 (the D1 round): the push token comes from the D1 devices
      // MIRROR first — one D1 read instead of a Firestore document read, so
      // a dead Firestore read quota can no longer kill the legacy push
      // trigger either. Only a D1 miss falls to the Firestore devices doc
      // (which also distinguishes "device not found" from "no token yet").
      let d1Token = null;
      if (d1Available(env) && targetDeviceId) {
        d1Token = await d1GetDeviceToken(env, targetDeviceId);
      }
      const device = targetDeviceId && d1Token === null
        ? await fsGetDoc(pid, token, 'devices/' + encodeURIComponent(targetDeviceId))
        : null;
      if (!device && d1Token === null) {
        await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(signalId), {
          status: { stringValue: 'expired' },
          reason: { stringValue: 'device_not_found' },
        });
        if (d1Available(env)) {
          await d1InsertSignal(env, d1SignalMetaFromDoc(signalId, signal));
          await d1UpdateSignal(env, signalId, { status: 'expired' });
        }
        return json({ error: 'Device not found' }, 404);
      }

      const fcmToken = d1Token !== null ? d1Token : (device && device.fcmToken) || null;
      if (!fcmToken) {
        // No token yet (fresh install mid-registration). Do NOT write
        // "failed" — the receiver's v1.10.1 catch-up still delivers this
        // signal on its next wake; a "failed" status would make the
        // catch-up skip it forever.
        if (d1Available(env)) {
          await d1InsertSignal(env, d1SignalMetaFromDoc(signalId, signal));
        }
        return json({ success: false, deferred: true }, 202);
      }

      const createdAtMs = signal.createdAt ? Date.parse(signal.createdAt) : NaN;
      // v1.23.71 (audit follow-through): a doc whose createdAt is missing or
      // unparseable gets ts=0 — the app's own v1.23.47 verdict ("a doc whose
      // age cannot be judged is EXPIRED", Signal.isExpired) drops it on the
      // catch-up lane, and the FCM lane's expiry check (sentTime - 0 > TTL)
      // now agrees instead of fabricating Date.now() freshness for a doc the
      // Firestore read path would have refused. Every legit signals doc is
      // createdAt-stamped (serverTimestamp since v1.23.51, nowIso on the
      // bridge lanes), so only hostile/legacy writes can reach this arm.
      const tsForPush = Number.isFinite(createdAtMs) ? createdAtMs : 0;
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
                ts: String(tsForPush),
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
          // v1.23.82: the D1 mirror carries the same dead token — clear it
          // too, so /api/signal/put's D1-first lookup stops pushing to it.
          if (d1Available(env)) {
            await d1UpsertDevice(env, { deviceId: targetDeviceId, fcmToken: '' });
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
      // v1.23.82 (the D1 round): mirror the signal into the D1 inbox so a
      // NEW kid app's pending poll (D1-primary) sees OLD-owner-app sends
      // during the upgrade window. INSERT OR IGNORE keeps an existing row;
      // the status update carries the same honest 'pushed' verdict.
      if (d1Available(env)) {
        await d1InsertSignal(env, d1SignalMetaFromDoc(signalId, signal));
        if (String(signal.type || '') !== 'account_link') {
          await d1UpdateSignal(env, signalId, { status: 'pushed' });
        }
      }

      return json({ success: true }, 200);
    } catch (error) {
      // v1.23.33 (audit L-76): opaque 500 — the old body could echo
      // upstream Firestore/FCM error text (project id included) to the
      // caller. The full detail stays in the worker log.
      // v1.23.81: a Firestore 429 still maps honestly (quota_exhausted)
      // — the owner's app learns the send died on the daily quota, not a
      // generic relay failure, and stops burning the Vercel fallback on
      // the same dead database.
      return fsErrorJson(error, 'send');
    }
  },
};
