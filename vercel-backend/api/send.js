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
//   • GRACE WINDOW (AUTH_GRACE_UNTIL_MS, mirrors the Worker): while in the
//     future, unauthenticated calls are served with a warning so the phones
//     keep working until they update to v1.18.0+. After it: 401.
//   • In-memory rate limiting per warm lambda (best-effort abuse guard).
//   • signalId shape validation before any database work.

const AUTH_GRACE_UNTIL_MS = Date.parse('2026-11-02T00:00:00Z');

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
const ANON_LIMIT = 10;
const SEND_WINDOW_MS = 5 * 60 * 1000;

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
    return { ok: true, email: decoded.email };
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
    return res
      .status(500)
      .json({ error: 'backend_not_configured: ' + (initError || 'firebase-admin not initialized') });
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
    const verdict = await verifyCaller(req);
    let identity;
    if (verdict.ok) {
      const ownerEmail = process.env.OWNER_EMAIL;
      if (ownerEmail &&
          String(verdict.email).toLowerCase() !== String(ownerEmail).toLowerCase()) {
        return res.status(403).json({ error: 'forbidden: not the owner account' });
      }
      identity = 'id:' + verdict.email;
    } else if (Date.now() < AUTH_GRACE_UNTIL_MS) {
      console.warn(
        'send: unauthenticated caller (' + verdict.reason + ') — grace window, serving anyway'
      );
      identity = 'anon';
    } else {
      return res.status(401).json({ error: 'unauthorized: ' + verdict.reason });
    }
    if (!allowRequest('send/' + identity, identity === 'anon' ? ANON_LIMIT : SEND_LIMIT, SEND_WINDOW_MS)) {
      return res.status(429).json({ error: 'rate_limited' });
    }

    const snap = await db.collection('signals').doc(signalId).get();
    if (!snap.exists) return res.status(404).json({ error: 'Signal not found' });

    const data = snap.data();
    const targetDeviceId = data.targetDeviceId;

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
        ts: String(Date.now()),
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
    console.error('Error:', error);
    return res.status(500).json({ error: error.message });
  }
}
