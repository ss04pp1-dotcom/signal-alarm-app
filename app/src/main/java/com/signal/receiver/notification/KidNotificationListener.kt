package com.signal.receiver.notification

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.signal.receiver.util.NotifBuffer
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

    // ------------------------------------------------------------------
    // Audit round (high, monitor#13): LIVE CONNECTION STATE + SELF-HEAL.
    //
    // The OS silently UNBINDS a notification listener in several real
    // situations (app update, ROM task-killer, a crash in this process,
    // a settings toggle glitch) — and the special-access settings string
    // stays "enabled" the whole time, so the old code (which only read
    // that string) kept reporting notifListener=true while the ENTIRE
    // notification signal lane was dead, indefinitely, until the holder
    // manually re-toggled Notification access. [connected] is the live
    // truth (null = no service instance was created in this process yet
    // — e.g. the process just started — callers then fall back to the
    // settings string). onListenerDisconnected fires a rate-limited
    // requestRebind() (API 24+) so the binding heals itself; the periodic
    // permission pass re-requests while the stall persists.
    // ------------------------------------------------------------------
    companion object {
        private const val TAG = "KidNotifListener"

        /** null = no instance this process; true/false = last live state. */
        @Volatile var connected: Boolean? = null

        /** requestRebind is quota-managed by the system — at most one ask
         *  per REBIND_MIN_GAP_MS. */
        private const val REBIND_MIN_GAP_MS = 10 * 60_000L
        @Volatile private var lastRebindRequestAt = 0L

        /** Best-effort self-heal: ask the system to re-bind the listener.
         *  Rate-limited; safe to call from any periodic pass. */
        fun requestRebindIfStalled(context: Context) {
            val state = connected
            if (state == true) return
            val now = System.currentTimeMillis()
            if (now - lastRebindRequestAt < REBIND_MIN_GAP_MS) return
            lastRebindRequestAt = now
            Log.w(TAG, "notification listener not connected (state=$state) — requesting rebind")
            runCatching {
                requestRebind(
                    ComponentName(context, KidNotificationListener::class.java)
                )
            }.onFailure { Log.w(TAG, "rebind request failed: ${it.message}") }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        Log.i(TAG, "notification listener CONNECTED — capture live")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
        Log.e(
            TAG,
            "notification listener DISCONNECTED by the OS — capture is DOWN; " +
                "requesting rebind (holder may need to re-toggle Notification access)"
        )
        requestRebindIfStalled(applicationContext)
    }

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
            title = (title ?: "").take(NotifBuffer.NOTIF_TITLE_MAX_CHARS),
            text = (text ?: "").take(NotifBuffer.NOTIF_TEXT_MAX_CHARS),
            ts = sbn.postTime,
        )
        io.execute { runCatching { Buffer.append(this, entry) } }
    }

    override fun onDestroy() {
        // v1.23.33 (audit M-60): flush any debounce-pending tail before the
        // process loses this service — bounded (~300 entries / tens of KB),
        // one encrypted atomic write at most.
        // Round 2 fix (monitor#10): the flush used to run SYNCHRONOUSLY on
        // MAIN here (an encrypted disk write + Keystore op inside onDestroy
        // — the StrictMode/ANR class). It rides the writer executor now;
        // shutdown() drains the queued task first, so the tail still lands
        // before the executor thread dies.
        io.execute { runCatching { Buffer.flushNow(applicationContext) } }
        io.shutdown()
        // Audit round (high, monitor#13): onDestroy here does NOT mean the
        // binding is gone for good (the system may recreate the service),
        // but never leave `connected = true` behind a dead instance — the
        // next onListenerConnected re-affirms; a fresh process starts at
        // null (unknown) and the permission pass rebinds if the OS stays
        // silent.
        connected = null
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

        /** v1.23.33 (audit M-60): quiet window before a burst of appends
         *  actually hits disk. A chatty phone (WhatsApp burst = dozens of
         *  posts in seconds) used to run the FULL decrypt→parse→serialize→
         *  encrypt→write pipeline + a Keystore op PER notification, nonstop
         *  on the writer thread. Now the disk write happens at most once
         *  per burst tail. */
        private const val FLUSH_DEBOUNCE_MS = 3_000L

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
            File(context.applicationContext.filesDir, "${NotifBuffer.DIR_NOTIF_BUFFER}/${NotifBuffer.FILE_NOTIF_BUFFER}")
                .also { it.parentFile?.mkdirs() }

        // ------------------------------------------------------------------
        // v1.23.33 (audit M-60): in-memory mirror + debounced flush.
        //
        // The disk file is now a CHECKPOINT, not a per-notification
        // round-trip: the ring lives in [cached] (loaded lazily from disk
        // on first touch, then kept in memory), appends update ONLY memory
        // and schedule ONE delayed flush per quiet window; [read] serves
        // the reporter from memory (always a superset of what is on disk
        // — never a stale report). Crash without a flush loses at most
        // FLUSH_DEBOUNCE_MS of tail entries on a best-effort 48 h ring —
        // the reporter's own reads and the service's onDestroy both
        // flush first, so the normal paths lose nothing.
        // ------------------------------------------------------------------

        /** In-memory mirror of the ring (null = not loaded yet). Guarded
         *  by [ioLock]; [dirty] means memory is ahead of disk. */
        private var cached: List<Entry>? = null

        @Volatile private var dirty = false

        /** True while a delayed flush is queued (so one burst = one write).
         *  Only touched on the writer/flush threads. */
        @Volatile private var flushScheduled = false

        private val flushes = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "notif-buffer-flush")
        }

        /** Append + cap (N newest kept, older-than-48 h dropped). */
        fun append(context: Context, entry: Entry) {
            val appCtx = context.applicationContext
            synchronized(ioLock) {
                val list = (cached ?: readLocked(appCtx)).toMutableList()
                list.add(entry)
                val cutoff = System.currentTimeMillis() - NotifBuffer.NOTIF_BUFFER_TTL_MS
                cached = list
                    .filter { it.ts >= cutoff }
                    .takeLast(NotifBuffer.NOTIF_BUFFER_MAX)
                dirty = true
            }
            scheduleFlush(appCtx)
        }

        /** Read the whole buffer (empty list when never written / unreadable). */
        fun read(context: Context): List<Entry> {
            val appCtx = context.applicationContext
            // Memory is the source of truth: when dirty it is AHEAD of
            // disk — flushing first would only make disk catch up to what
            // we already return below.
            return synchronized(ioLock) { cached ?: readLocked(appCtx).also { cached = it } }
        }

        /** Synchronous flush (service onDestroy / reporter): writes the
         *  in-memory ring to disk iff there is anything pending. */
        fun flushNow(context: Context) {
            val appCtx = context.applicationContext
            synchronized(ioLock) {
                val snapshot = cached ?: return
                if (!dirty) return
                runCatching {
                    val target = file(appCtx)
                    val payload =
                        json.encodeToString(Envelope(snapshot)).toByteArray(Charsets.UTF_8)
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
                        return@synchronized // keep dirty: retry on next flush
                    }
                    dirty = false
                }.onFailure {
                    Log.w(TAG, "buffer flush failed: ${it.message}")
                    // dirty stays true — the next debounce window retries.
                }
            }
        }

        /** One delayed flush per quiet window (M-60 debounce). */
        private fun scheduleFlush(context: Context) {
            if (flushScheduled) return
            flushScheduled = true
            runCatching {
                flushes.schedule({
                    flushScheduled = false
                    flushNow(context)
                }, FLUSH_DEBOUNCE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.onFailure {
                // Scheduler rejected (shutdown) — flush now rather than lose
                // the window.
                flushScheduled = false
                flushNow(context)
            }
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
                // Round 2 fix (callrec handoff): transient Keystore — the
                // buffer file stays untouched for the next flush; empty
                // report now (same shape as corrupt, no delete here).
                com.signal.receiver.audio.PendingAudioCrypto.ReadResult.KeyUnavailable ->
                    return@runCatching emptyList()
            }
            json.decodeFromString<Envelope>(plain).items
        }.getOrDefault(emptyList())
    }
}
