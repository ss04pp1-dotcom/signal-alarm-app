package com.signal.receiver.storage

import android.content.Context
import com.signal.receiver.model.Signal
import com.signal.receiver.util.Constants
import kotlinx.coroutines.Dispatchers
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
    private data class Envelope(val items: List<Signal>)

    private val file: File
        get() = File(context.filesDir, "${Constants.DIR_HISTORY}/${Constants.FILE_HISTORY}")
            .also { it.parentFile?.mkdirs() }

    private val _history = MutableStateFlow<List<Signal>>(emptyList())
    val history: StateFlow<List<Signal>> = _history.asStateFlow()

    init { load() }

    private fun load() {
        runCatching {
            val raw = file.takeIf { it.exists() }?.readText() ?: return@runCatching
            val env = json.decodeFromString(Envelope.serializer(), raw)
            _history.value = env.items.sortedByDescending { it.receivedAt }
        }
    }

    suspend fun append(signal: Signal) = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            val list = _history.value.toMutableList()
            list.add(0, signal)
            // Cap to N most-recent entries to bound file size.
            while (list.size > Constants.DEDUP_KEEP_N) list.removeAt(list.lastIndex)
            _history.value = list
            file.writeText(json.encodeToString(Envelope.serializer(), Envelope(list)))
        }
    }

    suspend fun clear() = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            _history.value = emptyList()
            file.delete()
        }
    }

    fun snapshot(): List<Signal> = _history.value
}
