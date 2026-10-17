package com.signal.receiver.notification

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * v1.9.0 — NOTIFICATION report builder (kid side).
 *
 * Turns the local 48 h notification buffer (see [KidNotificationListener])
 * into the encrypted report the owner asked for:
 *
 *   [ {"app":"WhatsApp","pkg":"com.whatsapp","title":"Mom",
 *      "text":"When are you coming home?","ts":1792200000000}, ... ]
 *
 * Newest first, capped at 100 entries — the report answers the parent's
 * question "what notifications is this phone getting, and from whom?" for the
 * last two days. JSON is small, and it is encrypted with the app's
 * media-payload key before it ever touches Firestore (see
 * FirestoreRepository.updateSignalNotif) — a compromised database reveals
 * nothing, and the owner's app deletes the field right after receiving it.
 */
object NotificationReporter {

    private const val TOP_N = 100

    /**
     * Build the report as a JSON string. Never returns null on an empty
     * buffer (an empty array is a valid, honest answer: "no notifications
     * captured"); null only on a catastrophic failure the caller reports.
     */
    fun buildReport(context: Context): String? = runCatching {
        val pm = context.packageManager
        val labelCache = HashMap<String, String>()

        fun labelFor(pkg: String): String = labelCache.getOrPut(pkg) {
            runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString()
            }.getOrDefault(pkg)
        }

        val entries = KidNotificationListener.Buffer.read(context)
            .sortedByDescending { it.ts }
            .take(TOP_N)

        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject()
                    .put("app", labelFor(e.pkg))
                    .put("pkg", e.pkg)
                    .put("title", e.title)
                    .put("text", e.text)
                    .put("ts", e.ts)
            )
        }
        arr.toString()
    }.getOrNull()
}
