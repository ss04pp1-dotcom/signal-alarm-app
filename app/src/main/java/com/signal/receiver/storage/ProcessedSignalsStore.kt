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
 * In-memory ring buffer backed by a JSON file on disk (so the dedupe
 * survives process death).
 */
class ProcessedSignalsStore(private val context: Context) {

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Serializable
    data class Entry(val signalId: String, val ts: Long)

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
     * Mark a signal as processed. Returns true if this was a NEW entry (i.e.
     * the caller should proceed with processing), false if it was a duplicate.
     */
    suspend fun markProcessed(signalId: String): Boolean = mutex.withLock {
        hydrated.await()
        val now = System.currentTimeMillis()
        // Drop expired entries (lightweight GC).
        entries.removeAll { now - it.ts > Constants.DEDUP_WINDOW_MS }
        if (entries.any { it.signalId == signalId }) {
            return@withLock false   // duplicate
        }
        entries.addLast(Entry(signalId, now))
        trim()
        persist()
        true
    }

    private fun trim() {
        while (entries.size > Constants.DEDUP_KEEP_N) entries.removeFirst()
    }

    private suspend fun persist() = withContext(Dispatchers.IO) {
        // v1.21.4 (audit B8): atomic tmp+rename — a crash mid-writeText used
        // to leave a truncated JSON that load() silently swallowed, wiping
        // the dedupe history (the next catch-up could then re-execute a
        // whole batch of non-terminal signals at once).
        val payload = json.encodeToString(Envelope(entries.toList()))
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(payload)
        if (!tmp.renameTo(file)) {
            // Some ROMs refuse rename-over-existing — delete + retry once,
            // and if even that fails, write directly (old behavior) rather
            // than losing the dedupe state entirely.
            file.delete()
            if (!tmp.renameTo(file)) file.writeText(payload)
        }
    }
}
