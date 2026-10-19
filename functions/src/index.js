/**
 * signal-alarm-app — Cloud Functions (v1.18.0)
 * =====================================================
 * WHAT LIVES HERE NOW: ONE scheduled cleanup job (audit D2).
 *
 * WHAT WAS REMOVED and WHY (audit N3 — duplicate notification senders):
 *   onSignalCreated used to fire an FCM push for every new /signals doc —
 *   in ADDITION to the push the app itself requests from the Cloudflare
 *   Worker + Vercel /api/send endpoints (both fire in parallel on every
 *   signal by design, deduped receiver-side). That made THREE push
 *   channels for one event. The client-driven /api/send flow (with its
 *   dead-token clearing + deferred semantics) is the intended one, so the
 *   trigger function is gone: deploying functions with `firebase deploy
 *   --only functions` also REMOVES any live onSignalCreated from the
 *   project — which is exactly how the duplicate-sender issue gets fixed.
 *
 *   If you ever want it back, the ownership check to restore with the
 *   shared-account model is: device.ownerUid === senderUid (both phones
 *   now share one account uid, so the old "sender uid always differs"
 *   caveat from the anonymous-auth era no longer applies).
 *
 * THE CLEANUP JOB (every 30 minutes):
 *   - /signals docs older than 26 h (TTL 24 h + slack) — deleted.
 *   - /rt_sessions docs older than 2 h (a session lives ≤ 10 min; 2 h
 *     covers every clock skew + the kid's delete-on-end path).
 *   - Batched (400 per run per collection) so a burst can never blow the
 *     function's 540 s / memory budget; the next run continues the sweep.
 *
 * Deploy:
 *   firebase deploy --only functions
 *   (CI: .github/workflows/deploy-backends.yml, manual-only job.)
 */

const { onSchedule } = require("firebase-functions/v2/scheduler");
const admin = require("firebase-admin");

// Initialize the Admin SDK only once.
if (!admin.apps.length) {
  admin.initializeApp();
}

const db = admin.firestore();

const SIGNAL_TTL_MS = 26 * 60 * 60 * 1000; // 24 h doc TTL + 2 h slack
const RT_SESSION_TTL_MS = 2 * 60 * 60 * 1000; // sessions live ≤ 10 min
const BATCH_LIMIT = 400;

/**
 * Delete up to BATCH_LIMIT docs from a collection that are older than
 * cutoffMs, using the newest-first ordering query. Returns the number
 * deleted (0 = done for this run).
 */
async function sweepCollection(collection, cutoffMs, orderByField) {
  const cutoff = admin.firestore.Timestamp.fromMillis(cutoffMs);
  let deleted = 0;
  // query: orderBy the given timestamp field ascending, where field < cutoff
  // needs a composite? No — single-field range queries need no composite
  // index by default when combined ONLY with an orderBy on the same field.
  const snap = await db
    .collection(collection)
    .orderBy(orderByField)
    .endBefore(cutoff)
    .limit(BATCH_LIMIT)
    .get();
  if (snap.empty) return 0;
  const batch = db.batch();
  snap.docs.forEach((d) => batch.delete(d.ref));
  await batch.commit();
  deleted = snap.size;
  return deleted;
}

exports.scheduledTtlCleanup = onSchedule(
  {
    schedule: "every 30 minutes",
    region: "us-central1",
    memory: "256MiB",
    timeoutSeconds: 120,
  },
  async (event) => {
    const now = Date.now();
    let signalsDeleted = 0;
    let sessionsDeleted = 0;
    try {
      signalsDeleted = await sweepCollection(
        "signals",
        now - SIGNAL_TTL_MS,
        "createdAt"
      ).catch((e) => {
        console.warn("signals sweep failed (createdAt may be missing on old docs):", e.message);
        // Fallback: expiresAt is set on every signal doc by the app.
        return sweepCollection("signals", now - SIGNAL_TTL_MS, "expiresAt").catch(() => 0);
      });
    } catch (e) {
      console.error("signals sweep error:", e.message);
    }
    try {
      // rt_sessions docs always carry createdAt (serverTimestamp).
      sessionsDeleted = await sweepCollection(
        "rt_sessions",
        now - RT_SESSION_TTL_MS,
        "createdAt"
      ).catch(() => 0);
    } catch (e) {
      console.error("rt_sessions sweep error:", e.message);
    }
    if (signalsDeleted || sessionsDeleted) {
      console.log(
        `TTL cleanup: ${signalsDeleted} signal(s), ${sessionsDeleted} rt_session(s) removed`
      );
    }
    return null;
  }
);
