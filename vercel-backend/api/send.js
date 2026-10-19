const admin = require('firebase-admin');

// The service-account JSON comes from the FIREBASE_SERVICE_ACCOUNT
// environment variable — it is NEVER embedded in source anymore.
//
// History: this file used to carry the full key inline; GitHub secret
// scanning flagged it to Google, and Google's Service Account Key
// Exposure Response disabled that key on 2026-10-19 (both push
// backends went down with it). Rotation now happens without any code
// change: put the NEW service-account JSON here and redeploy.
//
// Setup (one time): Vercel dashboard -> this project -> Settings ->
// Environment Variables -> FIREBASE_SERVICE_ACCOUNT = the complete
// service-account JSON on a single line, then redeploy.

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
    initError = 'FIREBASE_SERVICE_ACCOUNT env var is not set (Vercel dashboard -> Settings -> Environment Variables)';
  }
}

const db = admin.apps.length ? admin.firestore() : null;
const messaging = admin.apps.length ? admin.messaging() : null;

export default async function handler(req, res) {
  if (req.method !== 'POST') {
    return res.status(405).json({ error: 'Method not allowed' });
  }
  if (initError || !db || !messaging) {
    console.error('send.js init:', initError);
    return res.status(500).json({ error: 'backend_not_configured: ' + (initError || 'firebase-admin not initialized') });
  }

  const { signalId } = req.body;
  if (!signalId) return res.status(400).json({ error: 'Missing signalId' });

  try {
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
      android: { priority: 'high', ttl: 24 * 60 * 60 }, // seconds (was 1000 days by mistake)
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
      await snap.ref.update({ status: 'delivered', deliveredAt: new Date() });
      return res.status(200).json({ success: true });
    } catch (sendError) {
      // v1.17.4: a permanently DEAD token (app uninstalled / data cleared /
      // token rotated) used to fail every push forever while the device doc
      // kept advertising it — the sender could not tell "phone offline"
      // from "token dead". Clearing the stored token flips future sends to
      // the no-token path (202 deferred -> catch-up), and the phone's next
      // heartbeat re-registers a FRESH token — self-healing. Push-channel
      // hiccups (quota, 5xx) leave the token alone.
      const code = String(sendError && sendError.code || sendError && sendError.message || '');
      if (code.includes('registration-token-not-registered') ||
          code.includes('invalid-registration-token') ||
          code.includes('messaging/invalid-registration-token')) {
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
