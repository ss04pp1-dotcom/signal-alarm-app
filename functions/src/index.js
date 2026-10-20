/**
 * signal-alarm-app — Cloud Functions (v1.18.0)
 * =====================================================
 * ⚠️ RETIRED SINCE v1.19.2 — DO NOT DEPLOY (and you CANNOT anyway).
 *
 * The GCP project has NO billing account (the owner has no card), and every
 * Cloud Functions build now requires Artifact Registry + Cloud Build (+
 * Cloud Run for gen2) — all Blaze-only. `firebase deploy --only functions`
 * fails with 403 artifactregistry forever on this project.
 *
 * The scheduledTtlCleanup job MOVED into the Cloudflare Worker as a Cron
 * Trigger (free plan, every 30 min — see cloudflare-backend/src/worker.js
 * `scheduled` + wrangler.toml [triggers]). It uses the same service
 * account via the Firestore REST API, which bypasses security rules.
 *
 * This file is kept for reference/history only. The deploy-backends.yml
 * workflow no longer deploys functions; it only deletes the legacy live
 * onSignalCreated (best-effort) and deploys the LOCKED Firestore rules.
 *
 * WHAT USED TO LIVE HERE:
 *   - scheduledTtlCleanup (every 30 minutes): deleted /signals docs older
 *     than 26 h and /rt_sessions docs older than 2 h, batched 400/run.
 *     Now: worker.js ttlSweep(), batched 100/run.
 *   - onSignalCreated: REMOVED in v1.18.0 (audit N3 — it was a THIRD
 *     duplicate push sender; the client-driven /api/send flow with
 *     receiver-side signalId dedup is the intended design). If the legacy
 *     one is still live in the project it is harmless (dedup hides its
 *     duplicate pushes); the workflow deletes it best-effort.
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
