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
 *   • GRACE WINDOW (AUTH_GRACE_UNTIL_MS): while set in the future,
 *     unauthenticated calls are still served with a logged warning so the
 *     two phones keep working until they update to v1.18.0+. After it, both
 *     routes fail closed (401/403). Deploy the new phones promptly.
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

const AUTH_GRACE_UNTIL_MS = Date.parse('2026-11-02T00:00:00Z');
// ^ 14 days after the v1.18.0 release. Until then, legacy app versions
// (no Authorization header) are served with a warning. After that, both
// routes fail closed. Bump this forward if the phones update late.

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
 * Returns { ok: true, email } or { ok: false, reason }.
 * Requires the service account (for the project id used in iss/aud).
 */
async function verifyIdToken(request, sa) {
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
  if (!p.email || typeof p.email !== 'string') {
    return { ok: false, reason: 'no_email_claim' };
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
  return { ok: true, email: payload.email };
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
// Unauthenticated (grace-window) callers share ONE bucket, tighter still.
const ANON_LIMIT = 10;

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

  // v1.18.0 (audit S5): verify the caller. Old clients without a token are
  // served during the grace window with a warning; after it, 403.
  const verdict = await verifyIdToken(request, sa).catch((e) => ({
    ok: false,
    reason: 'verify_error: ' + (e && e.message),
  }));
  let identity;
  if (verdict.ok) {
    if (env.OWNER_EMAIL &&
        String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
      return json({ error: 'forbidden: not the owner account' }, 403);
    }
    identity = 'id:' + verdict.email;
  } else if (Date.now() < AUTH_GRACE_UNTIL_MS) {
    console.warn('turn: unauthenticated caller (' + verdict.reason + ') — grace window, serving anyway');
    identity = 'anon';
  } else {
    return json({ error: 'unauthorized: ' + verdict.reason }, 403);
  }
  if (!allowRequest('turn/' + identity, identity === 'anon' ? ANON_LIMIT : TURN_LIMIT, SEND_WINDOW_MS)) {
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
// /api/send — FCM push for a signal doc
// ---------------------------------------------------------------------------

export default {
  async fetch(request, env) {
    const path = new URL(request.url).pathname.toLowerCase();
    if (path === '/api/turn' || path.endsWith('/turn')) {
      return handleTurn(request, env);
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
      // Firestore work. Knowing a signalId must not be enough.
      const verdict = await verifyIdToken(request, sa).catch((e) => ({
        ok: false,
        reason: 'verify_error: ' + (e && e.message),
      }));
      let identity;
      if (verdict.ok) {
        if (env.OWNER_EMAIL &&
            String(verdict.email).toLowerCase() !== String(env.OWNER_EMAIL).toLowerCase()) {
          return json({ error: 'forbidden: not the owner account' }, 403);
        }
        identity = 'id:' + verdict.email;
      } else if (Date.now() < AUTH_GRACE_UNTIL_MS) {
        console.warn(
          'send: unauthenticated caller (' + verdict.reason + ') — grace window, serving anyway'
        );
        identity = 'anon';
      } else {
        return json({ error: 'unauthorized: ' + verdict.reason }, 401);
      }
      if (!allowRequest('send/' + identity, identity === 'anon' ? ANON_LIMIT : SEND_LIMIT, SEND_WINDOW_MS)) {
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

      await fsPatchFields(pid, token, 'signals/' + encodeURIComponent(signalId), {
        status: { stringValue: 'delivered' },
        deliveredAt: { timestampValue: new Date().toISOString() },
      });

      return json({ success: true }, 200);
    } catch (error) {
      console.error('Error:', error && error.message);
      return json({ error: (error && error.message) || 'internal_error' }, 500);
    }
  },
};
