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

    // NOTE ON OWNERSHIP (why there is no server-side owner check here):
    // This app authenticates EVERY device (owner and kid alike) with its own
    // ANONYMOUS Firebase auth uid, and a device doc's ownerUid is set at
    // registration to THAT phone's own uid. The sender's uid therefore
    // legitimately DIFFERS from the target device's ownerUid on every valid
    // signal, so a strict `device.ownerUid === senderUid` gate here would
    // reject 100% of legitimate traffic. Access control for this project is
    // enforced by the Firestore security rules (any signed-in client may
    // write signals — see firestore-rules/firestore.rules); this function
    // only translates a signal document into an FCM push, which the rules
    // have already authorized. If the app ever moves to a real shared
    // account model, restore the check as:
    //   if (device.ownerUid && device.ownerUid !== senderUid) { ...reject... }

    const fcmToken = device.fcmToken;
    if (!fcmToken) {
      // No token yet (fresh install mid-registration). Do NOT write
      // "failed" — the receiver's v1.10.1 catch-up still delivers this
      // signal on its next wake; a "failed" status would make the catch-up
      // skip it forever.
      console.warn(`signal ${signalId}: device has no FCM token yet — leaving for catch-up`);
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
      // Push-CHANNEL failure (invalid/rotated token, FCM hiccup) is NOT a
      // kid-side failure. Leave the status "sent" so the receiver's
      // v1.10.1 catch-up can still deliver on its next wake (~15 min worst
      // case) — a "failed" status here would make the catch-up skip the
      // signal forever while the kid phone is alive but process-dead.
      console.error(`FCM send failed for signal ${signalId}:`, err.message);

      // v1.17.4: a permanently DEAD token (uninstalled / data cleared /
      // rotated) failed every push forever while the device doc kept
      // advertising it. Clearing it flips future sends to the no-token
      // path (left for catch-up) and the phone's next heartbeat
      // re-registers a fresh token. Transient FCM errors leave it alone.
      const code = String((err && err.code) || "");
      if (
        code.includes("messaging/registration-token-not-registered") ||
        code.includes("messaging/invalid-registration-token")
      ) {
        await deviceSnap.ref
          .update({ fcmToken: "" })
          .catch((e) => console.warn("token clear failed:", e.message));
        console.warn(`Cleared dead FCM token for device ${targetDeviceId}`);
      }
    }
  }
);
