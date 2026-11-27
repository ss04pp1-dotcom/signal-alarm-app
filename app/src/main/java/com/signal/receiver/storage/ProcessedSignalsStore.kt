package com.signal.receiver.storage

import android.content.Context
import android.os.SystemClock
import com.signal.receiver.util.Constants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import java.io.File

/**
 * De-duplication ring buffer for processed signal IDs.
 *
 * FCM can deliver the same data message twice (e.g. high-latency retries). We
 * must NOT trigger the alarm twice for the same signalId. So we record each
 * processed signalId with a timestamp; on arrival we reject duplicates that
 * fall within [Constants.DEDUP_WINDOW_MS].
 *
 * v1.23.45 (audit R-7) — the ring is TWO-PHASE. [markInProgress] writes an
 * UNCONFIRMED entry that blocks re-delivery only for
 * [Constants.DEDUP_IN_PROGRESS_GRACE_MS]; [confirmProcessed] latches the
 * full 30-min window once the dispatch has COMPLETED. A process death (or a
 * coroutine cancellation) mid-dispatch leaves the entry unconfirmed, so the
 * next re-delivery past the grace re-dispatches the command (~2-3 min, via
 * the one-shot ladders / catch-up sweep) instead of losing it for the old
 * 30 min and re-firing it half an hour late.
 *
 * In-memory ring buffer backed by a JSON file on disk (so the dedupe
 * survives process death). Persisted entries written by pre-v1.23.45 APKs
 * carry no `confirmed` field and parse as confirmed (the default) — the old
 * semantics exactly; old APKs reading a new file ignore the extra field
 * (`ignoreUnknownKeys`) — compatible in BOTH directions.
 *
 * v1.23.77 (deep-audit wall-clock dedup): the ring's timestamps are
 * SystemClock.elapsedRealtime() now (FORMAT version 2). The old
 * System.currentTimeMillis() basis let ONE NTP forward jump make every
 * FRESH entry look hours old, so an FCM redelivery sailed past the dedupe
 * window and DOUBLE-EXECUTED the command (alarm fired twice — the exact
 * failure this store exists to prevent). elapsedRealtime is monotonic and
 * jump-proof. It resets on reboot, which the format gate + load filter
 * below handle: (a) any pre-v2 file (wall-clock values) is cleared once at
 * migration; (b) a v2 file read after a reboot carries pre-reboot
 * timestamps that EXCEED the current uptime — those entries are dropped
 * at load (worst case one already-processed signal re-runs its dedupe
 * miss, far cheaper than the double-execution class). Old APKs reading a
 * v2 file ignore the `version` field as always.
 */
class ProcessedSignalsStore(private val context: Context) {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Serializable
    data class Entry(val signalId: String, val ts: Long, val confirmed: Boolean = true)

    // v1.23.77 (deep-audit wall-clock dedup): the persisted FORMAT version.
    // 1 (implicit) = pre-v1.23.77 wall-clock entries; 2 = elapsedRealtime.
    // A file whose version is not 2 is cleared at load — its timestamps
    // are on a clock this code no longer shares.
    @Serializable
    data class Envelope(
        val version: Int = 1,
        val entries: List<Entry> = emptyList(),
    )

    private companion object {
        const val FORMAT_VERSION = 2
    }

    private val file: File
        get() = File(context.filesDir, "${Constants.DIR_PROCESSED}/${Constants.FILE_PROCESSED}")
            .also { it.parentFile?.mkdirs() }

    private val entries: ArrayDeque<Entry> = ArrayDeque()

    /**
     * v1.23.33 (audit M-55 + L-63): hydration moved OFF the constructor.
     * The kid process cold-starts constantly (FCM / heartbeat / alarm) and
     * Application.onCreate paid a synchronous read + JSON parse of this
     * file ON THE MAIN THREAD every single time. The load runs on IO now;
     * every reader awaits [hydrated] first (all entry points are suspend).
     */
    private val hydrated = CompletableDeferred<Unit>()

    init {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            load()
            hydrated.complete(Unit)
        }
    }

    private fun load() {
        runCatching {
            val raw = file.takeIf { it.exists() }?.readText() ?: return@runCatching
            val env = json.decodeFromString<Envelope>(raw)
            // v1.23.77 (deep-audit wall-clock dedup): FORMAT GATE — a
            // pre-v2 file carries wall-clock timestamps (epoch ms, and an
            // NTP jump away from lying); this code compares
            // elapsedRealtime values, so those entries are meaningless
            // here. Clear the ring and start fresh (dedupe is best-effort
            // for 30 min; one migration-time miss is cheap).
            if (env.version != FORMAT_VERSION) {
                entries.clear()
                return@runCatching
            }
            // Drop expired on load. The ts > now clause drops entries
            // persisted BEFORE a reboot (elapsedRealtime reset — their
            // timestamps exceed the current uptime; monotonic clocks
            // never run backwards within one boot).
            val now = SystemClock.elapsedRealtime()
            entries.addAll(
                env.entries.filter {
                    it.ts <= now && now - it.ts <= Constants.DEDUP_WINDOW_MS
                }
            )
            trim()
        }
    }

    /**
     * v1.23.45 (audit R-7): mark a signal as IN-PROGRESS — the dispatch is
     * starting RIGHT NOW. Returns true if this attempt should proceed,
     * false if a prior attempt still owns the signalId: a CONFIRMED entry
     * blocks for the full [Constants.DEDUP_WINDOW_MS] (the command completed
     * — FCM redelivery must not re-run it); an UNCONFIRMED entry blocks only
     * for [Constants.DEDUP_IN_PROGRESS_GRACE_MS] — past that grace the
     * previous attempt is dead (process death / cancellation) and this
     * re-delivery re-dispatches, refreshed as a new in-progress entry.
     *
     * Round 2 fix (spine#3) note: this grace is the DISK-level guard only.
     * SignalHandler adds an IN-PROCESS in-flight guard on top, so a
     * redelivery past the grace never re-enters a dispatch that is still
     * ALIVE in this process (stacked bounded RPCs can outlive the grace) —
     * the re-arm below then simply re-extends the blocking window until
     * the live attempt confirms.
     */
    suspend fun markInProgress(signalId: String): Boolean = mutex.withLock {
        hydrated.await()
        // v1.23.77 (deep-audit wall-clock dedup): elapsedRealtime basis —
        // an NTP forward jump must never age a fresh entry past the
        // window (see the class KDoc).
        val now = SystemClock.elapsedRealtime()
        // Drop expired entries (lightweight GC).
        entries.removeAll { now - it.ts > Constants.DEDUP_WINDOW_MS }
        val existing = entries.find { it.signalId == signalId }
        if (existing != null) {
            val blocking = if (existing.confirmed) {
                now - existing.ts <= Constants.DEDUP_WINDOW_MS
            } else {
                now - existing.ts <= Constants.DEDUP_IN_PROGRESS_GRACE_MS
            }
            if (blocking) {
                return@withLock false   // duplicate of a live/completed attempt
            }
            // Unconfirmed + past the grace: the previous attempt died
            // mid-run — fall through and re-arm as a fresh in-progress
            // entry (the re-delivery re-dispatches the command).
            entries.remove(existing)
        }
        entries.addLast(Entry(signalId, now, confirmed = false))
        trim()
        persist()
        true
    }

    /**
     * v1.23.45 (audit R-7): latch a dispatch that has COMPLETED (delivered,
     * failed, or crash-guarded with its terminal write) to the full 30-min
     * window. Only a mid-run CANCELLATION and a hard process death skip
     * this — deliberately, so their re-deliveries re-dispatch past the
     * 90 s grace instead of losing the command.
     */
    suspend fun confirmProcessed(signalId: String): Unit = mutex.withLock {
        hydrated.await()
        // v1.23.77 (deep-audit wall-clock dedup): same elapsedRealtime
        // basis as markInProgress.
        val now = SystemClock.elapsedRealtime()
        val existing = entries.find { it.signalId == signalId }
        if (existing == null) {
            // Defensive: fell off the 200-entry ring (>200 newer signals
            // arrived mid-dispatch). Re-add so the window still protects
            // the completed command against a late FCM redelivery.
            entries.addLast(Entry(signalId, now, confirmed = true))
            trim()
            persist()
        } else if (!existing.confirmed) {
            entries.remove(existing)
            entries.addLast(existing.copy(ts = now, confirmed = true))
            persist()
        }
        // Already confirmed — nothing to do.
    }

    private fun trim() {
        while (entries.size > Constants.DEDUP_RING_CAP) entries.removeFirst()
    }

    private suspend fun persist() = withContext(Dispatchers.IO) {
        // v1.21.4 (audit B8): atomic tmp+rename — a crash mid-writeText used
        // to leave a truncated JSON that load() silently swallowed, wiping
        // the dedupe history (the next catch-up could then re-execute a
        // whole batch of non-terminal signals at once).
        val payload = json.encodeToString(Envelope(version = FORMAT_VERSION, entries = entries.toList()))
        // v1.23.33 (audit M-62): the shared atomic write — this was one of
        // eight drifting tmp+rename copies.
        AtomicWrite.write(file, payload)
    }
}
