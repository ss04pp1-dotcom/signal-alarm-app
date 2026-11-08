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
     *
     * v1.17.4 (audit): a concurrent read while append() was mid-writeText
     * could see a HALF-WRITTEN file (parse fails -> owner gets an empty
     * report). The writer is serialized on its single executor, but the
     * reader (NotificationReporter) runs on its own thread with no
     * coordination. Two changes: (a) a lock shared by read + append, and
     * (b) the write itself is ATOMIC (temp file + rename), so even a reader
     * that somehow races the lock never observes torn bytes.
     */
    object Buffer {
        private const val TAG = "KidNotifBuffer"
        private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

        /** v1.17.4: serializes every read against every write. */
        private val ioLock = Any()

        /** v1.22.3 (audit privacy): Keystore alias wrapping this buffer. */
        private const val BUFFER_KEY_ALIAS = "notif_buffer_wrap"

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
            synchronized(ioLock) {
                val list = readLocked(context).toMutableList()
                list.add(entry)
                val cutoff = System.currentTimeMillis() - Constants.NOTIF_BUFFER_TTL_MS
                val capped = list
                    .filter { it.ts >= cutoff }
                    .takeLast(Constants.NOTIF_BUFFER_MAX)
                runCatching {
                    val target = file(context)
                    val payload =
                        json.encodeToString(Envelope(capped)).toByteArray(Charsets.UTF_8)
                    // v1.22.3 (audit privacy): the buffer holds WhatsApp /
                    // Messenger preview text — SENSITIVE. It is ENCRYPTED at
                    // rest (Keystore-wrapped AES-GCM — the same
                    // PendingAudioCrypto protection the audio queue has had
                    // since v1.21.5; the encrypted write is itself atomic
                    // tmp+rename).
                    //
                    // v1.23.32 (audit H-16): the old plaintext fallback is
                    // GONE. It used to silently store the SENSITIVE buffer
                    // UNENCRYPTED whenever the Keystore refused — the
                    // privacy promise broken with no signal to anyone. The
                    // buffer is best-effort reporting data (a capped 48 h
                    // ring, never the only copy of anything), so the
                    // fail-safe side is to DROP the write and log LOUDLY;
                    // readLocked() still understands the legacy plaintext
                    // format written by pre-v1.22.3 builds.
                    if (!com.signal.receiver.audio.PendingAudioCrypto.writeEncrypted(
                            target, payload, BUFFER_KEY_ALIAS
                        )
                    ) {
                        Log.e(
                            TAG,
                            "encrypted buffer write refused — entry DROPPED, " +
                                "never silently stored plaintext"
                        )
                    }
                }.onFailure { Log.w(TAG, "buffer write failed: ${it.message}") }
            }
        }

        /** Read the whole buffer (empty list when never written / unreadable). */
        fun read(context: Context): List<Entry> = synchronized(ioLock) {
            readLocked(context)
        }

        private fun readLocked(context: Context): List<Entry> = runCatching {
            val f = file(context)
            if (!f.exists()) return emptyList()
            // v1.22.3 (audit privacy): decrypt the encrypted buffer; a
            // legacy plaintext file (pre-v1.22.3) still reads plain. A
            // genuinely corrupt encrypted file parses to nothing, exactly
            // like the old corrupt-JSON behavior (empty report).
            // v1.22.13: tri-state read — Corrupt (marked envelope, decrypt
            // failed) short-circuits to an empty list instead of trying to
            // parse CIPHERTEXT as JSON.
            val plain = when (val r = com.signal.receiver.audio.PendingAudioCrypto
                .readEnvelope(f, BUFFER_KEY_ALIAS)
            ) {
                is com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Decrypted ->
                    String(r.bytes, Charsets.UTF_8)
                com.signal.receiver.audio.PendingAudioCrypto.ReadResult.NotEncrypted ->
                    f.readText() // legacy plaintext (pre-v1.22.3)
                com.signal.receiver.audio.PendingAudioCrypto.ReadResult.Corrupt ->
                    return@runCatching emptyList()
            }
            json.decodeFromString<Envelope>(plain).items
        }.getOrDefault(emptyList())
    }
}
