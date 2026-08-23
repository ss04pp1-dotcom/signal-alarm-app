const admin = require('firebase-admin');

if (!admin.apps.length) {
  const serviceAccount = JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT_JSON);
  admin.initializeApp({
    credential: admin.credential.cert(serviceAccount)
  });
}

const db = admin.firestore();
const messaging = admin.messaging();

export default async function handler(req, res) {
  if (req.method !== 'POST') {
    return res.status(405).json({ error: 'Method not allowed' });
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
      await snap.ref.update({ status: 'failed', reason: 'no_fcm_token' });
      return res.status(400).json({ error: 'No FCM token' });
    }

    const message = {
      token: fcmToken,
      android: { priority: 'high', ttl: 24 * 60 * 60 * 1000 },
      data: {
        signalId: signalId,
        type: data.type || 'message',
        title: String(data.title || ''),
        message: String(data.message || ''),
        sender: String(data.senderName || data.senderUid || ''),
        ts: String(Date.now()),
      },
    };

    await messaging.send(message);
    await snap.ref.update({ status: 'delivered', deliveredAt: new Date() });

    return res.status(200).json({ success: true });
  } catch (error) {
    console.error('Error:', error);
    return res.status(500).json({ error: error.message });
  }
}
