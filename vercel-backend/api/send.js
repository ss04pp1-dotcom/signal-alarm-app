const admin = require('firebase-admin');

// signal-alarm-app — Vercel push backend, v1.18.0.
//
// The service-account JSON comes from the FIREBASE_SERVICE_ACCOUNT
// environment variable — it is NEVER embedded in source (the copy that
// used to live here was detected by GitHub secret scanning and disabled by
// Google on 2026-10-19; rotation = paste the new JSON in the Vercel
// dashboard + redeploy, no code change).
//
// v1.18.0 SECURITY (audit S6):
//   • Every request must carry a Firebase ID token from the shared OWNER
//     account (`Authorization: Bearer …`), verified server-side with
//     admin.auth().verifyIdToken + an OWNER_EMAIL match (env var, set in
//     the Vercel dashboard). Knowing a signalId alone no longer triggers a
//     push.
//   • v1.19.11: the v1.18.0 GRACE WINDOW is REMOVED (mirrors the Worker) —
//     every unauthenticated call gets 401. Both phones run v1.19.10+.
//   • v1.19.11: OWNER_EMAIL is now REQUIRED at runtime — a missing env var
//     is a hard 500 instead of silently accepting any project token
//     (fail-closed). CI sets this env var from the GitHub secret on every
//     deploy and fails when the secret is absent.
//   • In-memory rate limiting per warm lambda (best-effort abuse guard).
//   • signalId shape validation before any database work.

// v1.19.11: the AUTH_GRACE_UNTIL_MS grace window was removed — see the
// Worker's worker.js for the reasoning (fail closed everywhere).

const rateBuckets = new Map(); // key -> [timestamps]
function allowRequest(key, limit, windowMs) {
  const now = Date.now();
  const arr = rateBuckets.get(key) || [];
  while (arr.length && now - arr[0] > windowMs) arr.shift();
  if (arr.length >= limit) return false;
  arr.push(now);
  rateBuckets.set(key, arr);
  return true;
}
const SEND_LIMIT = 30;
// v1.19.11: ANON_LIMIT removed with the grace window.
const SEND_WINDOW_MS = 5 * 60 * 1000;

// ---------------------------------------------------------------------------
// v1.23.48 (full-project audit F-41) — App Check verification, PORTED from
// the Cloudflare Worker (worker.js appCheckOk, v1.21.1/v1.22.23/v1.23.33).
// The Android app attaches "X-Firebase-AppCheck: <token>" to its backend
// calls (Play Integrity on release builds); the Worker already verifies it
// locally against Firebase's PUBLIC App Check JWKS — the Vercel twin was the
// only push backend without it. Same rules as the Worker:
//   header PRESENT  -> verified LOCALLY (RS256 against
//                      https://firebaseappcheck.googleapis.com/v1/jwks — the
//                      same public keys the Admin SDK uses; no IAM role
//                      needed). Invalid + ENFORCE_APP_CHECK='1' -> 403;
//                      invalid while NOT enforcing -> logged + allowed
//                      (observation mode OBSERVES, never blocks honest
//                      clients on a stale cached token).
//   header ABSENT   -> allowed, EXCEPT when ENFORCE_APP_CHECK === '1'
//                      (flip only after every phone runs v1.21.0+).
// PROJECT_NUMBER (public — embedded in every APK, mirrors the Worker's
// wrangler.toml [vars]) binds iss/aud to THIS project; missing -> the token
// FAILS verification (fail closed, L-80 parity).
// Node specifics: global fetch + globalThis.crypto.subtle (Node 18+, the
// Vercel runtime), Buffer 'base64url' decoding.
// ---------------------------------------------------------------------------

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

async function verifyAppCheckToken(appToken) {
  try {
    const parts = String(appToken).split('.');
    if (parts.length !== 3) return false;
    const header = JSON.parse(Buffer.from(parts[0], 'base64url').toString('utf8'));
    const payload = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8'));
    if (header.alg !== 'RS256') return false;
    const now = Math.floor(Date.now() / 1000);
    // Fail CLOSED on a missing / non-numeric / stale exp (v1.22.23 parity).
    if (typeof payload.exp !== 'number' || payload.exp < now - 30) return false;
    const pn = process.env.PROJECT_NUMBER || '';
    if (!pn) {
      console.warn(
        'appcheck: PROJECT_NUMBER env not set — cannot project-bind the token; failing verification'
      );
      return false;
    }
    if (payload.iss !== 'https://firebaseappcheck.googleapis.com/' + pn) return false;
    // aud is a JSON ARRAY of "projects/<number>" forms (v1.22.23 parity).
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
    const subtle = (globalThis.crypto && globalThis.crypto.subtle) || require('crypto').webcrypto.subtle;
    const key = await subtle.importKey(
      'jwk', jwk, { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['verify']);
    const signed = Buffer.from(parts[0] + '.' + parts[1], 'utf8');
    const sig = Buffer.from(parts[2], 'base64url');
    return await subtle.verify('RSASSA-PKCS1-v1_5', key, sig, signed);
  } catch (e) {
    console.warn('appcheck verify error:', e && e.message);
    return false;
  }
}

async function appCheckOk(req) {
  const h = req.headers || {};
  const appToken = h['x-firebase-appcheck'] || h['X-Firebase-AppCheck'];
  if (!appToken) return process.env.ENFORCE_APP_CHECK !== '1';
  if (await verifyAppCheckToken(appToken)) return true;
  if (process.env.ENFORCE_APP_CHECK !== '1') {
    console.warn('appcheck observation-mode: token failed verification, allowing (ENFORCE_APP_CHECK off)');
    return true;
  }
  return false;
}

let initError = null;
if (!admin.apps.length) {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT;
  if (raw) {
    try {
      admin.initializeApp({ credential: admin.credential.cert(JSON.parse(raw)) });
    } catch (e) {
      initError = 'FIREBASE_SERVICE_ACCOUNT is set but could not be parsed: ' + e.message;
    }
  } else {
    initError =
      'FIREBASE_SERVICE_ACCOUNT env var is not set (Vercel dashboard -> Settings -> Environment Variables)';
  }
}

const db = admin.apps.length ? admin.firestore() : null;
const messaging = admin.apps.length ? admin.messaging() : null;
const auth = admin.apps.length ? admin.auth() : null;

async function verifyCaller(req) {
  const header = req.headers && (req.headers.authorization || req.headers.Authorization);
  if (!header || !String(header).toLowerCase().startsWith('bearer ')) {
    return { ok: false, reason: 'missing_token' };
  }
  const token = String(header).slice(7).trim();
  if (!auth) return { ok: false, reason: 'backend_not_configured' };
  try {
    const decoded = await auth.verifyIdToken(token);
    if (!decoded.email) return { ok: false, reason: 'no_email_claim' };
    // v1.21.4 (audit F2): surface the role claim so the kid-session
    // rejection below can fire (custom-token sessions can carry the
    // account's email claim — email match alone is not an owner proof).
    return { ok: true, email: decoded.email, role: decoded.role || null };
  } catch (e) {
    return { ok: false, reason: 'invalid_token: ' + (e && e.message) };
  }
}

export default async function handler(req, res) {
  if (req.method !== 'POST') {
    return res.status(405).json({ error: 'Method not allowed' });
  }
  if (initError || !db || !messaging) {
    console.error('send.js init:', initError);
    // Round 2 fix (backend#9): the v1.23.76 health.js doctrine — initError
    // can carry the JSON.parse detail of a broken FIREBASE_SERVICE_ACCOUNT,
    // and this branch answers BEFORE the auth gate (i.e. to anyone). The
    // honest reason stays in the server log; the caller gets the class.
    return res.status(500).json({ error: 'backend_not_configured' });
  }

  const { signalId } = req.body || {};
  if (!signalId || typeof signalId !== 'string') {
    return res.status(400).json({ error: 'Missing signalId' });
  }
  if (!/^[A-Za-z0-9_-]{1,128}$/.test(signalId)) {
    return res.status(400).json({ error: 'Invalid signalId' });
  }

  try {
    // v1.18.0 (audit S6): authenticate BEFORE any database work.
    // v1.19.11: no grace window — fail closed for every bad/missing token.
    const verdict = await verifyCaller(req);
    if (!verdict.ok) {
      return res.status(401).json({ error: 'unauthorized: ' + verdict.reason });
    }
    // v1.19.11: OWNER_EMAIL is REQUIRED — a missing env var FAILS CLOSED
    // with 500 instead of silently accepting any project token.
    const ownerEmail = process.env.OWNER_EMAIL;
    if (!ownerEmail) {
      return res.status(500).json({ error: 'owner_email_not_configured' });
    }
    if (String(verdict.email).toLowerCase() !== String(ownerEmail).toLowerCase()) {
      return res.status(403).json({ error: 'forbidden: not the owner account' });
    }
    // v1.21.4 (audit F2 — mirrors the Worker's v1.21.2 /api/send fix):
    // a custom-token kid session for the shared account's uid CAN carry
    // the account's email claim (the securetoken backend copies it from
    // the user record), which makes the email check above pass. Kid
    // sessions must never trigger the owner-only push channel.
    if (verdict.role === 'kid') {
      return res.status(403).json({ error: 'forbidden: kid session' });
    }
    // v1.23.48 (audit F-41): App Check parity with the Worker. Layered ON
    // TOP of the owner auth above (defense in depth): a stolen owner ID
    // token replayed from a non-app client still has to pass the App Check
    // proof once ENFORCE_APP_CHECK flips to '1'; until then every failure
    // is observed in the logs, exactly like the Worker's rollout.
    if (!(await appCheckOk(req))) {
      return res.status(403).json({ error: 'forbidden: app_check_failed' });
    }
    const identity = 'id:' + verdict.email;
    if (!allowRequest('send/' + identity, SEND_LIMIT, SEND_WINDOW_MS)) {
      return res.status(429).json({ error: 'rate_limited' });
    }

    const snap = await db.collection('signals').doc(signalId).get();
    if (!snap.exists) return res.status(404).json({ error: 'Signal not found' });

    const data = snap.data();
    const targetDeviceId = data.targetDeviceId;
    // v1.23.33 (audit L-79): a signal doc without targetDeviceId used to hit
    // devices/undefined and 500 here, while the Worker path answers 404
    // device_not_found — the two backends now agree on the contract.
    if (!targetDeviceId || typeof targetDeviceId !== 'string') {
      await snap.ref.update({ status: 'expired', reason: 'device_not_found' });
      return res.status(404).json({ error: 'Device not found' });
    }

    const deviceSnap = await db.collection('devices').doc(targetDeviceId).get();
    if (!deviceSnap.exists) {
      await snap.ref.update({ status: 'expired', reason: 'device_not_found' });
      return res.status(404).json({ error: 'Device not found' });
    }

    const device = deviceSnap.data();
    const fcmToken = device.fcmToken;

    if (!fcmToken) {
      // No token yet (fresh install mid-registration). Do NOT write
      // "failed" — the receiver's v1.10.1 catch-up still delivers this
      // signal on its next wake; a "failed" status would make the
      // catch-up skip it forever.
      console.warn('Device has no FCM token yet — leaving signal for catch-up');
      return res.status(202).json({ success: false, deferred: true });
    }

    const message = {
      token: fcmToken,
      android: { priority: 'high', ttl: 24 * 60 * 60 }, // seconds
      data: {
        signalId: signalId,
        type: data.type || 'message',
        title: String(data.title || ''),
        message: String(data.message || ''),
        sender: String(data.senderName || data.senderUid || ''),
        // v1.23.47 (full-project audit F-41): the DOC's createdAt, not the
        // push's send time — the Worker has stamped it this way for a
        // while (a wake retry minutes later used to rewrite the ts so the
        // kid's ordering/dedup saw a "newer" signal than the doc's own
        // clock).
        // v1.23.76: a doc whose createdAt is MISSING or unparseable gets
        // ts=0 — the Worker's v1.23.71 verdict, ported. The old
        // `|| Date.now()` fabricated freshness for exactly the docs the
        // app's own catch-up lane refuses (v1.23.47: age-unknown =
        // expired), so the SAME doc could be dropped on the Firestore
        // read path yet DISPATCHED off the Vercel push — two backends,
        // opposite verdicts. ts=0 makes the FCM lane's expiry gate
        // (sentTime - 0 > TTL) drop it on both. Legit docs never reach
        // this arm (serverTimestamp since v1.23.51; the bridge lanes
        // stamp nowIso).
        ts: String(docCreatedAtMs(data) || 0),
      },
    };

    try {
      await messaging.send(message);
      // v1.19.6 HONEST-STATUS FIX (mirror of the Cloudflare Worker): FCM
      // ACCEPTING a message is not the phone processing it, and the old
      // instant 'delivered' (a) hid account_link payloads from the pairing
      // poll on the worker (which only serves status='sent' docs) and
      // (b) told the owner "phone picked it up" while it was frozen or
      // dead, stopping the app's cold-wake retries. Ordinary signals now
      // get 'pushed' (unknown statuses fall back to 'sent' in every client
      // generation); the receiver's own post-dispatch write remains the
      // only 'delivered'. account_link docs keep status='sent' untouched.
      const pushPatch = { pushedAt: new Date() };
      if (String(data.type || '') !== 'account_link') {
        pushPatch.status = 'pushed';
      }
      await snap.ref.update(pushPatch);
      return res.status(200).json({ success: true });
    } catch (sendError) {
      // A permanently DEAD token (app uninstalled / data cleared / rotated)
      // failed every push forever while the device doc kept advertising it.
      // Clearing the stored token flips future sends to the no-token path
      // (202 deferred -> catch-up), and the phone's next heartbeat
      // re-registers a FRESH token — self-healing.
      const code = String((sendError && sendError.code) || (sendError && sendError.message) || '');
      if (
        code.includes('registration-token-not-registered') ||
        code.includes('invalid-registration-token') ||
        code.includes('messaging/invalid-registration-token')
      ) {
        await deviceSnap.ref.update({ fcmToken: '' }).catch(() => {});
        console.warn('Cleared dead FCM token for device', targetDeviceId);
      }
      throw sendError;
    }
  } catch (error) {
    // v1.23.47 (full-project audit F-41): OPAQUE 500, the L-76 rule the
    // Worker has carried since v1.23.33 — the old body echoed the raw
    // upstream error (Firestore/Firebase internals, paths, project ids)
    // straight to an unauthenticated caller. The detail stays in the
    // server log; the client gets the same generic body the Worker sends.
    console.error('Error:', error);
    return res.status(500).json({ error: 'internal_error' });
  }
}

// v1.23.47 (audit F-41): the signal doc's createdAt as epoch ms — the
// admin SDK returns a Timestamp ({_seconds,_nanoseconds}); a legacy doc
// may carry an ISO string or nothing at all. 0 = unknown (v1.23.76: the
// push lane then stamps ts=0 — "expired" — so the receiver drops the
// doc, matching the Worker's verdict; no fabricated freshness).
function docCreatedAtMs(data) {
  const c = data && data.createdAt;
  if (!c) return 0;
  if (typeof c === 'object' && typeof c._seconds === 'number') {
    return Math.round(c._seconds * 1000 + (c._nanoseconds || 0) / 1e6);
  }
  if (typeof c === 'object' && typeof c.toMillis === 'function') {
    try { return c.toMillis(); } catch (e) { return 0; }
  }
  if (typeof c === 'string') {
    const t = Date.parse(c);
    if (Number.isFinite(t)) return t;
  }
  if (typeof c === 'number') return c;
  return 0;
}
