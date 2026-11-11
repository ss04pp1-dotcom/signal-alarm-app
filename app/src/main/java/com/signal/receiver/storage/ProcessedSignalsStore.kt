package com.signal.receiver.storage

import android.content.Context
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
 */
class ProcessedSignalsStore(private val context: Context) {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Serializable
    data class Entry(val signalId: String, val ts: Long, val confirmed: Boolean = true)

    @Serializable
    data class Envelope(val entries: List<Entry>)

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
            // Drop expired on load.
            val now = System.currentTimeMillis()
            entries.addAll(env.entries.filter { now - it.ts <= Constants.DEDUP_WINDOW_MS })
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
     */
    suspend fun markInProgress(signalId: String): Boolean = mutex.withLock {
        hydrated.await()
        val now = System.currentTimeMillis()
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
        val now = System.currentTimeMillis()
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
        val payload = json.encodeToString(Envelope(entries.toList()))
        // v1.23.33 (audit M-62): the shared atomic write — this was one of
        // eight drifting tmp+rename copies.
        AtomicWrite.write(file, payload)
    }
}
