package com.signal.receiver.usage

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * v1.7.4 — APP USAGE report builder (kid side).
 *
 * Uses UsageStatsManager — the SAME data source the system's own "Screen time"
 * / "Digital Wellbeing" screen uses — granted through the standard
 * "Usage access" special permission the holder allows once in system settings
 * (no extra app, no extra account, nothing installed).
 *
 * The report answers the parent's question "which apps were used and for how
 * long?" for the last 24 hours:
 *
 *   [ {"app":"WhatsApp","pkg":"com.whatsapp","min":134,"last":1792200000000}, ... ]
 *
 * JSON is small (top 20 apps by foreground time), and it is encrypted with the
 * app's media-payload key before it ever touches Firestore (see
 * FirestoreRepository.updateSignalUsage) — a compromised database reveals
 * nothing.
 */
object UsageReporter {

    private const val TOP_N = 20
    private const val TAG = "UsageReporter"

    /** Round 2 fix (monitor#3): packages that never belong in a parental
     *  usage report — the notification shade / recents / system dialogs
     *  surface as "System UI" foreground rows and crowd real apps out of
     *  the top 20 (same discipline as the notification buffer's skip list;
     *  our OWN package stays in — time the kid spends in the app's UI is
     *  honest usage). Filtered at accumulation time, NOT at event-pairing
     *  time, so real apps' intervals keep their exact open/close edges. */
    private val SKIP_PKGS = setOf("com.android.systemui", "android")

    /** Foreground seconds per package + last time it was in the foreground. */
    private data class Usage(
        var foregroundMs: Long = 0,
        var lastUsedMs: Long = 0,
    )

    /**
     * Build the last-24 h usage report as a JSON string, or null when the
     * usage-events query fails (permission revoked mid-run, ROM quirk).
     *
     * v1.22.3 (audit LOW): an EMPTY report ("[]") now means "genuinely no
     * usage" only — if ZERO events came back while usage access is not
     * actually granted (revoked mid-run: queryEvents does not throw, it
     * just returns nothing), we return null so the handler reports an
     * honest usage_report_failed instead of a misleading "no apps used".
     */
    fun build24hReport(context: Context): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE)
            as? UsageStatsManager ?: return null

        val end = System.currentTimeMillis()
        val begin = end - TimeUnit.HOURS.toMillis(24)

        val events = runCatching { usm.queryEvents(begin, end) }.getOrNull()
            ?: return null

        // Walk the event stream and pair every foreground-entry with the next
        // exit — that interval is real on-screen time for that app (much more
        // honest than aggregated UsageStats queryResults).
        val perPackage = HashMap<String, Usage>()
        var lastPackage: String? = null
        var lastStart = 0L

        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            val resumed = event.eventType == UsageEvents.Event.ACTIVITY_RESUMED ||
                event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
            // PAUSED == MOVE_TO_BACKGROUND (same value; the MOVE_TO_* names
            // predate API 29, the ACTIVITY_* names alias them since 29).
            val paused = event.eventType == UsageEvents.Event.ACTIVITY_PAUSED ||
                event.eventType == UsageEvents.Event.MOVE_TO_BACKGROUND
            if (resumed) {
                // Close a previous unclosed interval (app switch without a
                // clean pause event — happens on some ROMs).
                if (lastPackage != null && lastStart > 0) {
                    addInterval(perPackage, lastPackage, lastStart, event.timeStamp)
                }
                lastPackage = pkg
                lastStart = event.timeStamp
            } else if (paused && pkg == lastPackage) {
                addInterval(perPackage, lastPackage!!, lastStart, event.timeStamp)
                lastPackage = null
                lastStart = 0
            }
        }
        // A still-open interval at query time (an app is in the foreground
        // right now) — close it against "now".
        if (lastPackage != null && lastStart > 0) {
            addInterval(perPackage, lastPackage, lastStart, end)
        }

        if (perPackage.isEmpty()) {
            // v1.22.3 (audit LOW): the empty-report ambiguity fix — see the
            // function doc. Zero events + revoked access = silent permission
            // failure (queryEvents does not throw, it returns nothing);
            // only zero events WITH access granted is an honest "no usage".
            if (!hasUsageAccess(context)) {
                android.util.Log.w(
                    TAG,
                    "usage query returned nothing and usage access is revoked — reporting failure"
                )
                return null
            }
            return JSONArray().toString()
        }

        // Sort by screen time, keep the top N, resolve friendly labels.
        val pm = context.packageManager
        val top = perPackage.entries
            .sortedByDescending { it.value.foregroundMs }
            .take(TOP_N)

        val arr = JSONArray()
        for ((pkg, usage) in top) {
            val label = runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString()
            }.getOrDefault(pkg)
            val minutes = TimeUnit.MILLISECONDS.toMinutes(usage.foregroundMs).coerceAtLeast(
                if (usage.foregroundMs > 0) 1 else 0
            )
            arr.put(
                JSONObject()
                    .put("app", label)
                    .put("pkg", pkg)
                    .put("min", minutes)
                    .put("last", usage.lastUsedMs)
            )
        }
        return arr.toString()
    }

    private fun addInterval(
        perPackage: MutableMap<String, Usage>,
        pkg: String,
        start: Long,
        end: Long,
    ) {
        val ms = (end - start).coerceAtLeast(0)
        if (ms <= 0) return
        // Round 2 fix (monitor#3): see SKIP_PKGS — skip the ACCUMULATION,
        // not the event walk (the caller still tracks the interval edges
        // of every package so neighbours' on-screen time stays exact).
        if (pkg in SKIP_PKGS) return
        val u = perPackage.getOrPut(pkg) { Usage() }
        u.foregroundMs += ms
        u.lastUsedMs = u.lastUsedMs.coerceAtLeast(end)
    }

    /**
     * v1.22.3 (audit LOW): the REAL usage-access state (AppOps), checked at
     * report time — the handler's gate can pass and the special access can
     * be revoked a moment later (or queryEvents can silently return nothing
     * on some ROMs with access off).
     * v1.23.33 (audit L-71): the shared UsageAccess helper — the drifted
     * local copy is gone.
     */
    private fun hasUsageAccess(context: Context): Boolean =
        com.signal.receiver.util.UsageAccess.isGranted(context)
}
