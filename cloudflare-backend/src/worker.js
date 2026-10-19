/**
 * signal-alarm-app — Cloudflare Worker push backend (v1.0.0)
 * ====================================================================
 * Drop-in replacement for vercel-backend/api/send.js — IDENTICAL request
 * and response contract:
 *
 *   POST {any path, app uses /api/send}
 *   Body: {"signalId": "<signals doc id>"}
 *   200 {"success": true}                      — FCM push sent, status=delivered
 *   202 {"success": false, "deferred": true}   — device has no FCM token yet
 *   400 {"error": "Missing signalId"}
 *   404 {"error": "Signal not found"}          — no such signals doc
 *   404 {"error": "Device not found"}          — no such devices doc (marks expired)
 *   405 {"error": "Method not allowed"}        — non-POST
 *   500 {"error": "<reason>"}                  — FCM/OAuth/Firestore failure
 *                                              (signal status left untouched)
 *
 * WHY THIS EXISTS: *.vercel.app is DNS-blocked by several ISPs (incl. several
 * in Bangladesh), so the owner's phone often cannot reach the Vercel trigger
 * and instant push silently falls back to the ~15-min catch-up. *.workers.dev
 * is currently NOT blocked by BD ISPs, Workers have no cold start, and the
 * free tier (100k req/day) dwarfs this app's traffic.
 *
 * WHY NO firebase-admin: the Admin SDK requires a full Node runtime (gRPC,
 * fs, dns, …) and does NOT run inside Workers' V8 isolates. This Worker talks
 * to Firestore and FCM through their public REST APIs with a service-account
 * OAuth token minted via WebCrypto — zero npm dependencies.
 *
 * Deploy (see ../cloudflare-backend/README.md):
 *   npx wrangler login
 *   npx wrangler secret put SERVICE_ACCOUNT   # paste the whole service-account JSON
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
// Handler — parity with vercel-backend/api/send.js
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

// ---------------------------------------------------------------------------
// /api/turn — short-lived Cloudflare Realtime TURN credentials (v1.10.7)
// ---------------------------------------------------------------------------
// WHY: the app's realtime (WebRTC) sessions between BD networks need a TURN
// relay — the old free openrelay.metered.ca TURN is dead (its DNS now points
// at a TEST-NET placeholder), and STUN alone cannot cross the carrier NATs
// both phones sit behind. Cloudflare's TURN (turn.cloudflare.com, anycast,
// ports 3478/443/80) is reachable from BD and needs only short-lived
// credentials minted per session.
//
// The Worker mints them with the SAME Cloudflare account that hosts it:
//   POST https://rtc.live.cloudflare.com/v1/turn/keys/{keyId}/credentials/generate-ice-servers
//   Bearer CF_API_TOKEN (bound by deploy-worker.yml together with TURN_KEY_ID)
// Credentials live 12 h; the response is cached in the isolate for 11 h so
// the Cloudflare API is hit at most ~2x/day.
//
// Responses: 200 {iceServers:[…]} · 403 wrong client header ·
// 503 turn_not_configured (key/token secrets not bound — the app falls back
// to STUN-only) · 502 mint failed upstream.

let cachedTurnBody = null;
let cachedTurnExpiresAt = 0; // epoch ms
const TURN_CRED_TTL_SEC = 43200; // 12 h
// v1.15.2: 11 h -> 10 h. The isolate cache serves the SAME minted creds
// for its whole window; with an 11 h window a client fetching near the end
// received creds with as little as 1 h of life — and the app then cached
// them for 10 h MORE, using expired creds (relay=0 with "turn: available").
// 10 h keeps >= 2 h of life in every served credential, and the response
// now carries expiresAt so honest clients cache by REAL remaining life.
const TURN_CACHE_MS = 10 * 3600 * 1000;

async function handleTurn(request, env) {
  if (request.method !== 'GET' && request.method !== 'POST') {
    return json({ error: 'Method not allowed' }, 405);
  }
  // Light shield: only the app's own fetches (random scanners usually skip
  // custom headers). Not a real secret — the TURN creds themselves are only
  // usable for relay traffic.
  if (request.headers.get('x-turn-client') !== 'signal-alarm') {
    return json({ error: 'forbidden' }, 403);
  }
  if (!env.TURN_KEY_ID || !env.CF_API_TOKEN) {
    return json({ error: 'turn_not_configured' }, 503);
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
  // v1.15.2: expiresAt (epoch ms) = the mint timestamp + the credential
  // TTL. Clients (app v1.15.2+) cache the JSON for min(default, remaining
  // life - 30 min safety) instead of a blind 10 h, so a credential fetched
  // near the end of this isolate window is never USED past its real death.
  // Old clients ignore the unknown field — fully backward compatible.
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

export default {
  async fetch(request, env) {
    // v1.10.7 route: /api/turn serves short-lived TURN relay credentials
    // for the app's realtime sessions. Everything else is /api/send.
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
    if (!signalId) return json({ error: 'Missing signalId' }, 400);

    const sa =
      typeof env.SERVICE_ACCOUNT === 'string'
        ? JSON.parse(env.SERVICE_ACCOUNT)
        : env.SERVICE_ACCOUNT;
    if (!sa || !sa.project_id || !sa.client_email || !sa.private_key) {
      return json({ error: 'SERVICE_ACCOUNT secret not configured' }, 500);
    }

    try {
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
        // catch-up skip it forever. (Same comment as send.js.)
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
                priority: 'HIGH',      // REST enum name (Admin SDK's 'high' maps to this)
                ttl: '86400s',         // 24 h, matches the signal TTL (Duration JSON form)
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
        // v1.10.1 catch-up can still deliver — mirrors send.js /
        // functions/src/index.js. Never write "failed" here.
        console.error('FCM send failed:', fcmRes.status, errText.slice(0, 300));
        // v1.17.4: a permanently DEAD token (FCM v1 error reason
        // "UNREGISTERED") failed every push forever while the device doc
        // kept advertising it. Clear the stored token (empty string = the
        // no-token path above) — the phone's next heartbeat registers a
        // FRESH one. Transient errors (quota, 5xx) leave the token alone.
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
