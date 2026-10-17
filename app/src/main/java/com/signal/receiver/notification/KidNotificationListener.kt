package com.signal.receiver.notification

import android.app.Notification
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.signal.receiver.util.Constants
import java.io.File
import java.util.concurrent.Executors
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

/**
 * v1.9.0 — NOTIFICATION LISTENER (kid side).
 *
 * The most powerful parental signal there is: as WhatsApp / Messenger / every
 * other app posts a notification on this phone, the listener records
 * (app, title, text, time) into a PRIVATE on-disk ring buffer — nothing is
 * uploaded live, nothing pollutes the cloud. Only when the owner asks
 * (notif_report signal) does [NotificationReporter] turn the buffer into an
 * encrypted report and hand it over (usage_report pattern).
 *
 * Why a local buffer instead of writing every notification to Firestore:
 *  - a chatty phone would burn hundreds of doc writes per day;
 *  - the report works OFFLINE (buffer survives reboots);
 *  - zero new collections / rules / indexes.
 *
 * Enabled ONCE by the holder in Settings -> Notification access (the same
 * special-access philosophy as the Accessibility screenshot service — the OS
 * shows its own confirmation, we never prompt or bypass).
 */
class KidNotificationListener : NotificationListenerService() {

    /** Single background writer — onNotificationPosted runs on the main thread. */
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "notif-buffer-io") }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Never record our own notifications (foreground-service notices,
        // messages we ourselves display, ...).
        if (sbn.packageName == packageName) return
        if (sbn.packageName in Buffer.SKIP_PKGS) return

        val extras: Bundle = sbn.notification?.extras ?: return
        val title = charSeqToString(extras.getCharSequence(Notification.EXTRA_TITLE))
        val text = charSeqToString(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
                ?: extras.getCharSequence(Notification.EXTRA_TEXT)
        )
        // Group summaries / empty stubs carry no readable content — skip them.
        if (title.isNullOrBlank() && text.isNullOrBlank()) return

        val entry = Buffer.Entry(
            pkg = sbn.packageName,
            title = (title ?: "").take(Constants.NOTIF_TITLE_MAX_CHARS),
            text = (text ?: "").take(Constants.NOTIF_TEXT_MAX_CHARS),
            ts = sbn.postTime,
        )
        io.execute { runCatching { Buffer.append(this, entry) } }
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun charSeqToString(cs: CharSequence?): String? =
        cs?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * On-disk ring buffer shared by the listener (writer) and the reporter
     * (reader). JSON-on-disk like SignalHistoryStore: append-only, capped,
     * no queries — Room would be overkill.
     */
    object Buffer {
        private const val TAG = "KidNotifBuffer"
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

        /** Packages whose notifications are pure system noise. */
        val SKIP_PKGS = setOf("com.android.systemui")

        @Serializable
        data class Envelope(val items: List<Entry>)

        @Serializable
        data class Entry(
            val pkg: String,
            val title: String,
            val text: String,
            val ts: Long,
        )

        private fun file(context: Context): File =
            File(context.filesDir, "${Constants.DIR_NOTIF_BUFFER}/${Constants.FILE_NOTIF_BUFFER}")
                .also { it.parentFile?.mkdirs() }

        /** Append + cap (N newest kept, older-than-48 h dropped). */
        fun append(context: Context, entry: Entry) {
            val list = read(context).toMutableList()
            list.add(entry)
            val cutoff = System.currentTimeMillis() - Constants.NOTIF_BUFFER_TTL_MS
            val capped = list
                .filter { it.ts >= cutoff }
                .takeLast(Constants.NOTIF_BUFFER_MAX)
            runCatching {
                file(context).writeText(json.encodeToString(Envelope(capped)))
            }.onFailure { Log.w(TAG, "buffer write failed: ${it.message}") }
        }

        /** Read the whole buffer (empty list when never written / unreadable). */
        fun read(context: Context): List<Entry> = runCatching {
            val f = file(context)
            if (!f.exists()) return emptyList()
            json.decodeFromString<Envelope>(f.readText()).items
        }.getOrDefault(emptyList())
    }
}
