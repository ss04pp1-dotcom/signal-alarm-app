package com.signal.receiver.ui.sender

import android.content.Context
import com.signal.receiver.realtime.RtAudioRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * =============================================================================
 * v1.23.33 (audit H-21, phase 1): the LIVE audio playback engine — the first
 * CONTROLLER slice out of the 4,990-line SenderViewModel god-class (the
 * audit's staged split: this engine, then the file-manager and tracking
 * controllers in later releases).
 *
 * Owns EXACTLY what it did as inline ViewModel members (bodies are verbatim
 * moves, only the identifiers changed):
 *  - the byte-capped PCM queue (CappedPcmQueue — the unit-tested M-08/M-13
 *    ceiling),
 *  - the single streaming AudioTrack (created lazily at the session's own
 *    sample rate),
 *  - the burst pump coroutine (one per burst, blocking write() = natural
 *    backpressure, exits when the queue runs dry),
 *  - the speaker-route application + restore for LIVE sessions.
 *
 * The ViewModel keeps what belongs to it: the UI state (phase / statusText /
 * the played-chunks counter the engine reports through [onChunkPlayed]) and
 * the "does a REALTIME session own the audio route" fact (the [realtimeOwnsRoute]
 * lambda — evaluated at restore time, exactly like the old inline read).
 *
 * Concurrency contract unchanged (v1.23.33 audit M-10): check-then-launch of
 * the pump and the stop-side cancel are serialized on one monitor; the pump
 * Job, sample rate and track are @Volatile for cross-thread readers.
 * =============================================================================
 */
internal class LiveAudioEngine(
    private val scope: CoroutineScope,
    private val appContext: Context,
    private val isSessionActive: () -> Boolean,
    private val speakerOn: () -> Boolean,
    private val onChunkPlayed: () -> Unit,
    private val realtimeOwnsRoute: () -> Boolean,
) {

    /** v1.23.33 (audit M-08): owner-side live-audio RAM ceiling — ~60 s of
     *  8 kHz 16-bit mono PCM. Overflow drops the oldest audio (live wants
     *  the recent end) and reports the loss honestly instead of OOM-ing. */
    private val queue = CappedPcmQueue(
        maxBytes = LIVE_PCM_MAX_BYTES,
        dropNoticeBytes = LIVE_PCM_DROP_NOTICE_BYTES,
    )

    /** v1.23.33 (audit M-10): the pump launch + stop cancel monitor. */
    private val lock = Any()
    @Volatile private var pump: Job? = null
    @Volatile private var sampleRate = 8000
    @Volatile private var track: android.media.AudioTrack? = null
    /** v1.14.0: route applied once per LIVE audio session (see pumpPlayback). */
    private var routeApplied = false

    /**
     * v1.23.52 (realtime audit LV-4): set by stop(), cleared by
     * [beginSession]. A straggler chunk that already passed the
     * ViewModel's live.active guard can still land its offerWav AFTER
     * stop() released the track and restored the route — the old code let
     * pumpPlayback build a BRAND-NEW AudioTrack for it that nothing would
     * ever release (leak) and re-apply RtAudioRoute +
     * RtAudioRoute.liveSessionActive=true AFTER the restore (stuck
     * MODE_IN_COMMUNICATION — the R-9 mirror damage). The latch makes
     * "after stop, no pump until the next session" an engine-level
     * invariant instead of a caller-ordering hope.
     */
    @Volatile private var stopped = false

    /** True while a LIVE AudioTrack exists (the speaker toggle's LIVE arm). */
    val hasTrack: Boolean get() = track != null

    /**
     * v1.23.52 (LV-4): a NEW live-audio session begins — re-arm the pump
     * (and drop anything a dead session's straggler left in the queue, the
     * same clear stop() does). Called by the ViewModel the moment the new
     * session turns live.active=true.
     */
    fun beginSession() {
        stopped = false
        queue.clear()
    }

    /**
     * One decoded WAV chunk arrives. Returns null when the WAV could not be
     * decoded (the caller skips its UI update + chunk delete, exactly like
     * the old `wavToPcm(plainBytes) ?: return`); otherwise the queue's
     * overflow note, or "" when healthy. Queues + (re)starts the pump.
     */
    fun offerWav(bytes: ByteArray): String? {
        val pcm = wavToPcm(bytes) ?: return null
        // v1.23.52 (realtime audit LV-12): a mid-session sample-rate change
        // (a mixed-version kid, or a retry signal from an updated phone)
        // must not keep feeding the OLD track — 8 kHz PCM into a 16 kHz
        // track plays at 2x speed (chipmunk). Drop the old track; the pump
        // recreates it at the new rate and the queued PCM rides along.
        val t = track
        if (t != null && t.sampleRate != sampleRate) {
            runCatching { t.pause() }
            runCatching { t.release() }
            track = null
        }
        val note = queue.offer(pcm)
        pumpPlayback()
        return note ?: ""
    }

    /**
     * WAV in, raw PCM out; playback stays gapless even against an older
     * receiver that still sends 5 s chunks. (v1.22.25 audit 2.3: a corrupt
     * chunk header with a negative length bails to the graceful null path.)
     */
    private fun wavToPcm(bytes: ByteArray): ByteArray? {
        if (bytes.size < 44) return null
        fun ascii(off: Int, len: Int) = String(bytes, off, len, Charsets.US_ASCII)
        fun le16(off: Int) = (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8)
        fun le32(off: Int) = (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8) or
            ((bytes[off + 2].toInt() and 0xff) shl 16) or
            ((bytes[off + 3].toInt() and 0xff) shl 24)
        if (ascii(0, 4) != "RIFF" || ascii(8, 4) != "WAVE") return null
        var off = 12
        var fmtOk = false
        while (off + 8 <= bytes.size) {
            val id = ascii(off, 4)
            val len = le32(off + 4)
            // v1.22.25 (audit 2.3): a corrupted chunk header can carry a
            // negative length — `off += 8 + len + (len and 1)` then stalls
            // (len == -8) or runs backwards, and the parser spins forever
            // on the caller's thread. Bail to the graceful null path.
            if (len < 0) return null
            // Chunk DATA starts at off+8; fmt layout (16-byte PCM form):
            // audioFormat@+0, channels@+2, sampleRate@+4, bitsPerSample@+14.
            when (id) {
                "fmt " -> if (len >= 16 && off + 24 <= bytes.size) {
                    val d = off + 8
                    if (le16(d) == 1 && le16(d + 2) == 1 && le16(d + 14) == 16) {
                        le32(d + 4).takeIf { it in 4000..48000 }?.let {
                            sampleRate = it
                        }
                        fmtOk = true
                    } else {
                        return null // non-PCM / stereo / non-16-bit — can't play
                    }
                }
                "data" -> {
                    if (!fmtOk) return null
                    val from = off + 8
                    val to = minOf(from + len, bytes.size)
                    return if (to > from) bytes.copyOfRange(from, to) else null
                }
            }
            off += 8 + len + (len and 1) // chunks are word-aligned
        }
        return null
    }

    /** Lazily create the single streaming AudioTrack for this session. */
    private fun createTrack(): android.media.AudioTrack? = runCatching {
        val rate = sampleRate
        val minBuf = android.media.AudioTrack.getMinBufferSize(
            rate, android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf * 4, 8_192)) // low latency, underrun-safe
            .build()
    }.getOrNull()

    /**
     * Drain the PCM queue into the AudioTrack. One pump coroutine per burst:
     * it exits when the queue runs dry and is restarted by the next chunk.
     * Blocking write() gives natural backpressure — audio never skips ahead
     * of what has arrived, and consecutive chunks are gapless.
     */
    private fun pumpPlayback() {
        // v1.23.33 (audit M-10): check-then-launch and the stop-side cancel
        // are now serialized on [lock] — a stop that raced the launch
        // used to leave a SECOND, unstoppable pump holding a brand-new
        // AudioTrack nobody could release.
        synchronized(lock) {
            // v1.23.52 (LV-4): the engine-level stop latch — see [stopped].
            if (stopped) return
            if (pump?.isActive == true) return
            pump = scope.launch(Dispatchers.IO) {
            // v1.23.33 (M-10): the stop button may have won the race while
            // this coroutine was queued — never start a dead session's pump.
            if (!isSessionActive()) return@launch
            if (stopped) return@launch
            val t = track ?: createTrack()?.also { track = it } ?: return@launch
            // v1.14.0: route the output BEFORE the first byte plays — the
            // WebRTC/LIVE sound was earpiece-only because nothing ever chose
            // a route; now the loud speaker is the default (toggle in the UI).
            if (!routeApplied) {
                routeApplied = true
                RtAudioRoute.apply(appContext, speakerOn())
                // v1.23.45 (audit R-9): LIVE now owns this route — a
                // REALTIME session tearing down at the same moment must NOT
                // restore() the phone to normal while this stream is still
                // playing (RealtimeClient.teardown reads this flag, the
                // mirror of our realtimeOwnsRoute() check in stop()).
                RtAudioRoute.liveSessionActive = true
            }
            runCatching { t.play() }
            try {
                while (true) {
                    val next = queue.poll() ?: break
                    var off = 0
                    while (off < next.size) {
                        // write() blocks when the track buffer is full (natural
                        // backpressure) and can throw once the track is released
                        // by stop() — both are normal, never crash.
                        val written = runCatching {
                            t.write(next, off, next.size - off)
                        }.getOrDefault(-1)
                        if (written <= 0) return@launch
                        off += written
                    }
                    // v1.23.32 (audit H-17): the per-chunk counter rides its
                    // own StateFlow — the old whole-UiState copy here
                    // recomposed the entire SenderScreen at the audio chunk
                    // cadence just to repaint one "chunks played" number.
                    onChunkPlayed()
                }
            } catch (_: Exception) {
                // Track released mid-write (STOP LIVE) — quiet exit.
            }
            }
        }
    }

    /** Stop live-audio playback and release the track (stream end / VM clear). */
    fun stop() {
        // v1.23.52 (LV-4): latch FIRST — an offerWav straddling this stop
        // must find the engine dead even if it passed the caller's active
        // check a moment earlier.
        stopped = true
        // v1.23.33 (audit M-10): serialized with pumpPlayback's
        // check-then-launch (see there).
        synchronized(lock) {
            pump?.cancel()
            pump = null
        }
        queue.clear()
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        runCatching { track?.release() }
        track = null
        // v1.14.0: hand the phone's audio back to normal — unless a REALTIME
        // session still owns the route (its own teardown restores then).
        if (routeApplied) {
            routeApplied = false
            // v1.23.45 (audit R-9): LIVE no longer owns the route — cleared
            // BEFORE the restore decision so a realtime teardown racing this
            // stop sees the honest owner.
            RtAudioRoute.liveSessionActive = false
            if (!realtimeOwnsRoute()) RtAudioRoute.restore(appContext)
        }
    }
}

/** v1.23.33 (audit M-08): owner-side live-audio RAM ceiling — ~60 s of
 *  8 kHz 16-bit mono PCM. Overflow drops the OLDEST audio (live monitoring
 *  wants the RECENT end) and reports the loss honestly instead of OOM-ing
 *  the app. (Moved here with the engine in H-21 phase 1; was file-private
 *  in SenderViewModel.kt.) */
private const val LIVE_PCM_MAX_BYTES = 960_000L

/** Re-notify the owner only after another ~5 s of dropped audio. */
private const val LIVE_PCM_DROP_NOTICE_BYTES = 80_000L
