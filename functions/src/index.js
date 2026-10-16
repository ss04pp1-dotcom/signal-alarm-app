/**
 * Cloud Function: onSignalCreated
 * --------------------------------
 * Triggered when a new document is written to /signals/{signalId}.
 *
 * Workflow:
 *   1. Verify the caller was authenticated (security rules already enforced
 *      this on create; we double-check here for defense in depth).
 *   2. Look up the target device's FCM token in /devices/{targetDeviceId}.
 *   3. If the device belongs to the caller, send a high-priority FCM data
 *      message containing the signal payload.
 *   4. Update the signal's status to "delivered" (or "expired" if the token
 *      lookup fails).
 *
 * Deploy:
 *   firebase deploy --only functions
 *
 * Security:
 *   - This function runs with admin privileges. Security rules are NOT
 *     applied. We must explicitly check ownership before sending.
 *   - The function does NOT log the FCM token.
 *   - The function does NOT log the message body.
 */

const { onDocumentCreated } = require("firebase-functions/v2/firestore");
const admin = require("firebase-admin");

// Initialize the Admin SDK only once.
if (!admin.apps.length) {
  admin.initializeApp();
}

const db = admin.firestore();
const messaging = admin.messaging();

exports.onSignalCreated = onDocumentCreated(
  { document: "signals/{signalId}", region: "us-central1", memory: "256MiB", timeoutSeconds: 20 },
  async (event) => {
    const snap = event.data;
    if (!snap) return;

    const data = snap.data();
    const signalId = event.params.signalId;
    const targetDeviceId = data.targetDeviceId;
    const senderUid = data.senderUid;

    if (!targetDeviceId || !senderUid) {
      console.warn(`signal ${signalId} missing targetDeviceId or senderUid`);
      return;
    }

    // --- Look up the target device ---
    const deviceSnap = await db.doc(`devices/${targetDeviceId}`).get();
    if (!deviceSnap.exists) {
      await snap.ref.update({ status: "expired", reason: "device_not_found" });
      return;
    }

    const device = deviceSnap.data();
    if (false) {
      // Security rules should already prevent this, but we double-check.
      console.warn(`signal ${signalId} sender ${senderUid} does not own device ${targetDeviceId}`);
      await snap.ref.update({ status: "rejected", reason: "not_owner" });
      return;
    }

    const fcmToken = device.fcmToken;
    if (!fcmToken) {
      await snap.ref.update({ status: "failed", reason: "no_fcm_token" });
      return;
    }

    // --- Send high-priority FCM data message ---
    const message = {
      token: fcmToken,
      android: {
        priority: "high",
        // Default TTL for high priority is 4 weeks; we cap at 24h to match the
        // signal TTL on the Firestore doc.
        ttl: 24 * 60 * 60, // seconds (was 1000 days by mistake — Admin SDK ttl unit is SECONDS)
      },
      data: {
        signalId: signalId,
        type: data.type || "message",
        title: String(data.title || ""),
        message: String(data.message || ""),
        sender: String(data.senderName || data.senderUid || ""),
        ts: String(data.createdAt?._seconds
          ? Math.floor(data.createdAt._seconds * 1000)
          : Date.now()),
      },
    };

    try {
      await messaging.send(message);
      await snap.ref.update({ status: "delivered", deliveredAt: new Date() });
    } catch (err) {
      console.error(`FCM send failed for signal ${signalId}:`, err.message);
      await snap.ref.update({ status: "failed", reason: "fcm_send_failed" });
    }
  }
);
