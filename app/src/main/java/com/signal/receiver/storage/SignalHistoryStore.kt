package com.signal.receiver.storage

import android.content.Context
import com.signal.receiver.model.Signal
import com.signal.receiver.util.Constants
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import java.io.File

/**
 * Append-only JSON-on-disk store for the local signal history.
 *
 * Why JSON instead of Room:
 *  - We only ever append + clear; no queries/joins/aggregations.
 *  - The history is small (capped to N=200 entries).
 *  - Fewer dependencies = smaller APK = simpler build.
 *
 * The store is process-safe (single Mutex) but not thread-shared by design —
 * the SignalHandler is the only writer.
 */
class SignalHistoryStore(private val context: Context) {

    private val ioMutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Serializable
    data class Envelope(val items: List<Signal>)

    private val file: File
        get() = File(context.filesDir, "${Constants.DIR_HISTORY}/${Constants.FILE_HISTORY}")
            .also { it.parentFile?.mkdirs() }

    private val _history = MutableStateFlow<List<Signal>>(emptyList())
    val history: StateFlow<List<Signal>> = _history.asStateFlow()

    /**
     * v1.23.33 (audit M-55): hydration off the main thread (same rationale
     * as ProcessedSignalsStore — Application.onCreate used to read + parse
     * up to 200 entries of history JSON synchronously on every cold start).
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
            // v1.21.7 (History crash fix): the on-disk file may ALREADY
            // hold duplicate signalIds — a signal re-delivered after the
            // 30-min dedupe window (FCM retry, Firestore watch-stream
            // reset re-adding non-terminal docs, catch-up re-scan, or the
            // pre-v1.21.4 B8 dedupe-file wipe) used to be APPENDED TWICE.
            // HistoryScreen's LazyColumn keys rows by signalId, so the
            // moment the list rendered Compose threw
            // "Key was already used" and the app crashed on EVERY History
            // open. Heal the poisoned file at load: keep only the NEWEST
            // copy of each id.
            _history.value = env.items
                .sortedByDescending { it.receivedAt }
                .distinctBy { it.signalId }
        }.onFailure {
            // v1.23.33 (audit M-57): a corrupt history file used to be
            // silently treated as EMPTY — the next append then persisted
            // that empty list over the bad file and up to 200 entries were
            // permanently wiped with zero trace. The bad file is now
            // QUARANTINED (renamed, never overwritten) so its content
            // survives for inspection, and the failure is loud.
            android.util.Log.w(
                "SignalHistoryStore",
                "history file unreadable — quarantined for inspection: ${it.message}"
            )
            runCatching {
                file.renameTo(
                    File(file.parentFile, file.name + ".corrupt-" + System.currentTimeMillis())
                )
            }
            // Round 3 (spine#46): the quarantined copies used to accumulate
            // forever — one file per corruption event, never swept. Keep the
            // newest few for diagnosis and reap the rest, best-effort.
            sweepQuarantine()
        }
    }

    /** Round 3 (spine#46): bound the `.corrupt-<ts>` quarantine. The newest
     *  [Constants.HISTORY_QUARANTINE_KEEP] copies survive for inspection;
     *  older ones are deleted. Best-effort — a failed delete is ignored,
     *  the next corruption event sweeps again. */
    private fun sweepQuarantine() {
        runCatching {
            val dir = file.parentFile ?: return
            val prefix = Constants.FILE_HISTORY + ".corrupt-"
            val quarantined = dir.listFiles { f -> f.name.startsWith(prefix) }
                ?.sortedBy { it.name.substringAfterLast('-').toLongOrNull() ?: 0L }
                ?: return
            quarantined.dropLast(Constants.HISTORY_QUARANTINE_KEEP).forEach {
                runCatching { it.delete() }
            }
        }
    }

    suspend fun append(signal: Signal) = ioMutex.withLock {
        hydrated.await()
        withContext(Dispatchers.IO) {
            val list = _history.value.toMutableList()
            // v1.21.7 (History crash fix): a re-delivery of an
            // ALREADY-RECORDED signal used to prepend a DUPLICATE signalId
            // (see load()) — crashing the History tab with "Key was already
            // used". Same logical signal = same row: replace it and bump
            // to the top instead of adding a second copy.
            list.removeAll { it.signalId == signal.signalId }
            list.add(0, signal)
            // Cap to N most-recent entries to bound file size.
            while (list.size > Constants.DEDUP_RING_CAP) list.removeAt(list.lastIndex)
            _history.value = list
            // v1.22.3 (audit correctness — the ProcessedSignalsStore B8 fix,
            // applied here): atomic tmp+rename. A crash mid-writeText used to
            // leave a truncated JSON that load() silently swallowed — wiping
            // the ENTIRE local history (the file became unreadable junk).
            // v1.23.33 (audit M-62): the shared AtomicWrite helper now owns
            // the dance (one of eight drifting copies before).
            val payload = json.encodeToString(Envelope(list))
            if (!AtomicWrite.write(file, payload)) {
                android.util.Log.w("SignalHistoryStore", "history persist failed")
            }
        }
    }

    suspend fun clear() = ioMutex.withLock {
        hydrated.await()
        withContext(Dispatchers.IO) {
            _history.value = emptyList()
            file.delete()
        }
    }

    // Round 2 fix (spine#8): snapshot() REMOVED — zero callers repo-wide
    // (every consumer collects the [history] StateFlow: HomeViewModel's
    // combine, HistoryViewModel's stateIn). Dead accessor, same class as
    // the v1.22.3 dead-key removals.
}
