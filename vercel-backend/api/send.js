const admin = require('firebase-admin');

if (!admin.apps.length) {
  const serviceAccount = {
  "type": "service_account",
  "project_id": "signalalarm",
  "private_key_id": "7c7f21220eb935441a85092a98ec2740d187e005",
  "private_key": "-----BEGIN PRIVATE KEY-----\nMIIEvgIBADANBgkqhkiG9w0BAQEFAASCBKgwggSkAgEAAoIBAQDqlW4Gkiy+ILqi\nLcyIq0Y3QLQZVJkssBd3Jum+dUHu7DZIb3pF5xbuq6R4QKg3A8JQcv1+vRMnt1i4\naYTz0JXBgjzHKlX8o/9gsfXNcNEPfiqO2sO8pgRbj+IyDUX6ewgSGrdKZ+iJUxhr\nEUmPFDX905zsL9Nb+pOsN6sJU8/rdOF/vObNoG/iZfb9U1bR+ypQ82ax0XPB0ISE\nsZG5LXMSk0aoKZKs+jqvCK0WGAw64wKEhtb7KbtqnrCafDVoBJeXTImCJaxsnpKN\nhAYnbOjyueqMUffoalcL7wYz9tpbTB3WwgXtrGrhj0qTd8osgr3/fhb1prpln8ym\ngsSk6HNJAgMBAAECggEABaKu3hC2FfWL05hq54/zySEwYm5mRUz6rKsI5lbYorsr\n0lbT7BN7480dpPeVWEhVFfaD5qmh/kGDll856YXl3xxNm6bwTLg04Ey41WVj2a3Z\nKw2QMmXrngvUGN85l+Wg6+xr4alNjGUBuxVofBE10IH8V66OHZF6FDhRzyYjYn+P\nIjhnfzfcF2EH9ycRJz0eVbl8FRL7HDytMCqXQjkbpgJIa8KfUC7xkAkx0yO1oFrq\n2jukqp8CtRLLjgTu849IppWwURalB/UGxV26AIVKqSTp/+CbAVhw2Aj/smW2m/Vp\nouFs8GvrFDrCUxKz/LJU8MivgN6QR4WcvxfVtXdCoQKBgQD5cq1klpzZIdffUiVn\nvfBQYKM/uP2IzExMetZgC/vSytUMzYb8odwV/uccfQBJBFOvXi2DBaq5W1af/W7v\nu++hACONUgUs9PIR/1TadkxzJAIqx542ybLMfi5ANtdPowLwmiQq5jzrctNx78/B\n7Q3NOEM8v+A+wmM5gTYqkUMMeQKBgQDwvs2e0ARIpt8XrfA32KK8GZ2fMQXcNVS5\njDrCwmvYHULutlrQO0lvqde9csgLnSBNlVnmXUKhTJFWAY3W2RH9GjABqGOvusOY\nTIV6fE1Egm7Fxx/EU2UBKSSO9zB6cgoEsCypQfezxARDHYVAzu0spn/slqWZnCB/\nB/2tontJUQKBgQCb6AnpgZ0ctONYh94rHfLSOeQukq+bzZyufGP6eeL116IbM2X4\nBi4pbT0DeDkyacroI6OsbWFMIoNc0aiBm+Pkq9KMpEPp2lpl10EwnZmgqVPVaxg+\nxAfFeePsbJpcAtV2jdCnI2nV+tmfL7SZT1E9/7k+geplL1eW/GRfbJUMeQKBgHZT\nIVbkIKbgtZe62u1n4ZwX7vu2KY4w/CJyRNNCoaTHxQT0xa/A4/go/ytTBfWHVcAs\nHtJ1lfEXY/tkqiUl7Yx72YqHC+/sGIR7X8Ny4rtAbFdy5i8lWeh3I0vNPJuB/2CM\ngnbyQF+vgPTHxp2y1qlycD+FT4EvVl15PPqheHzxAoGBAM3ZwadMHgy57HPmLrQz\nYxK75G7e/M6YlImBuMH9KTTic4pRyysdeo5hiIG0DSs/OzyCdU5cSoQ4u6ZVhLrY\ncc7t9ONobB0J1Aq+jR9sMmUN2NBqijqE+vlD/aaDC3pPzxNeYnUBj1RXdqryVPfd\npyWEZIJVfkyQL7z3qOlj6WTs\n-----END PRIVATE KEY-----\n",
  "client_email": "firebase-adminsdk-fbsvc@signalalarm.iam.gserviceaccount.com",
  "client_id": "117903030724460851038",
  "auth_uri": "https://accounts.google.com/o/oauth2/auth",
  "token_uri": "https://oauth2.googleapis.com/token",
  "auth_provider_x509_cert_url": "https://www.googleapis.com/oauth2/v1/certs",
  "client_x509_cert_url": "https://www.googleapis.com/robot/v1/metadata/x509/firebase-adminsdk-fbsvc%40signalalarm.iam.gserviceaccount.com",
  "universe_domain": "googleapis.com"
};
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

    await messaging.send(message);
    await snap.ref.update({ status: 'delivered', deliveredAt: new Date() });

    return res.status(200).json({ success: true });
  } catch (error) {
    console.error('Error:', error);
    return res.status(500).json({ error: error.message });
  }
}
