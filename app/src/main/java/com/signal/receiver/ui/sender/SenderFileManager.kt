package com.signal.receiver.ui.sender

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.signal.receiver.SignalApp
import com.signal.receiver.files.FileBrowser
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * =============================================================================
 * v1.12.0 FILE MANAGER — real-time remote browse + chunked download.
 * No database anywhere: every listing is read fresh from the kid
 * phone's storage at request time, arrives encrypted in the signal
 * doc, and its cloud copy is wiped the moment it is displayed.
 *
 * v1.23.33 (audit H-21, phase 2): the whole feature area moved out of the
 * SenderViewModel god-class as its own CONTROLLER (phase 1 was the live
 * audio engine; the tracking controller rides this same release). Bodies
 * are verbatim moves — only `viewModelScope`→[scope], `ui.value`→[readState],
 * `_ui.update{}`→[updateState] and the [newGate]/[wipeCloudPayload] hops
 * changed. The concurrency contracts (one gate per browse / download /
 * peek, the locked chunk maps, the decode-pipe hop off the Firestore
 * event thread) moved WITH the code unchanged.
 * =============================================================================
 */
internal class SenderFileManager(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
    private val newGate: () -> Job,
    private val wipeCloudPayload: ((suspend () -> Result<Unit>) -> Unit),
    /** 60 s "still waiting" hint cadence — shared value with the report
     *  observers that stayed in the ViewModel (v1.23.33 audit L-16). */
    private val reportHintMs: Long = 60_000L,
) {
    // v1.12.0 FILE MANAGER — one gate per browse so a new folder tap
    // immediately replaces the previous request's listeners.
    private var filesJob: Job? = null
    // v1.12.0 FILE MANAGER — one gate for the active download (chunk
    // collector + done-marker watcher + failure watcher).
    private var fileDownloadJob: Job? = null

    /** Round 3 (senderui#41): per-chunk progress lives OUTSIDE SenderUiState.
     *  Every chunk used to copy the whole UI state, so the ENTIRE MonitorTab
     *  (100+ file rows with unstable keys) recomposed per chunk. Only the
     *  download banner collects this flow; the state keeps the rare fields
     *  (active/name/total/status) plus the FINAL byte count. */
    private val _downloadBytes = MutableStateFlow(0L)
    val downloadBytes: StateFlow<Long> = _downloadBytes.asStateFlow()

    /** v1.16.0 PHOTO PEEK — the active preview request (if any). */
    private var filePeekJob: Job? = null

    /** The entry the current/last peek was for — "SAVE FULL COPY" uses it
     *  to start a normal download of the ORIGINAL file afterwards. */
    private var lastPeekedEntry: FileEntry? = null

    /**
     * v1.23.76 (audit UI-02): a REAL picker switch retires the file
     * manager's in-flight requests — the S-1 tracking discipline, brought
     * to this lane. Before this, the F-10 field clear reset the visible
     * browser/peek/download slices but the OLD phone's wake loops kept
     * running (their break checks read only the cleared state), so a
     * browse/peek mid-wake sent its REMAINING pushes — carrying the OLD
     * phone's folder path — to the NEWLY picked phone, while the old
     * phone never got woken. Cancelling the gates stops the loops at
     * their very next isActive check; the kid-side action (if already
     * dispatched) finishes harmlessly and its result doc is never
     * collected.
     */
    fun handleTargetSwitch() {
        filesJob?.cancel()
        filesJob = null
        fileDownloadJob?.cancel()
        fileDownloadJob = null
        filePeekJob?.cancel()
        filePeekJob = null
        lastPeekedEntry = null
    }

    /** Open the kid phone's storage root (first screen of the file manager). */
    fun open() {
        // Privacy sweep: a listing that landed while nobody was watching
        // stays encrypted in its signal doc — wipe that field now (a fresh
        // browse is about to be requested anyway; same self-healing
        // contract as the usage/calls/notif reports).
        scope.launch {
            runCatching {
                val previous = app.firestoreRepository.findRecentReportSignal(
                    readState().targetDeviceId, SignalType.file_browse, "fileList",
                )
                if (previous?.payload != null) {
                    app.firestoreRepository.clearSignalFileListField(previous.signalId)
                }
            }
        }
        browse(null)
    }

    /** Request a fresh listing of [path] (null / blank = storage root). */
    fun browse(path: String?) {
        if (readState().targetDeviceId.isBlank()) return
        val wirePath = path?.trim()?.takeIf { it.isNotEmpty() } ?: "root"
        // Rapid folder taps: the previous request's gate (send + observers)
        // is cancelled as a WHOLE before a new one starts, so a slow old
        // request can never overwrite a newer listing.
        filesJob?.cancel()
        val gate = newGate()
        filesJob = gate

        scope.launch(gate) {
            updateState { it.copy(
                files = readState().files.copy(
                    active = true, requesting = true, isError = false,
                    statusText = "Sending the folder request…",
                ),
            ) }
            var sentAny = false
            // v1.13.0 COLD-WAKE: a frozen kid phone can hold the first push
            // for minutes; re-send (light budget) while nobody answered.
            // Audit round (high, senderui#14): every push of the loop now
            // carries ONE id — the kid's per-signalId dedupe collapses the
            // deliveries, so a frozen kid that wakes to all three pushes
            // executes the browse ONCE (each push used to mint a FRESH id:
            // three different-id commands, three listings, three observer
            // sets on the owner side). The collector attaches on the FIRST
            // success only — the id never changes, so one observer set is
            // the whole story.
            val wakeId = "fb_" + java.util.UUID.randomUUID().toString().replace("-", "")
            var listingWatched = false
            for (push in 1..FileTransfer.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "File browser",
                        message = wirePath,
                        type = SignalType.file_browse,
                        targetDeviceId = readState().targetDeviceId,
                        clientSignalId = wakeId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    updateState { it.copy(
                        files = readState().files.copy(
                            requesting = true,
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${FileTransfer.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    if (!listingWatched) {
                        listingWatched = true
                        observeFileListing(wakeId, gate)
                    }
                }.onFailure { t ->
                    if (!sentAny) {
                        updateState { it.copy(
                            files = readState().files.copy(
                                requesting = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
                        return@launch
                    }
                }
                if (push == FileTransfer.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
                // Listing arrived / error shown / user moved on → stop.
                if (!readState().files.requesting || !gate.isActive) break
            }
        }
    }

    /** Navigate one level up from the displayed folder (stops at the root). */
    fun browseUp() {
        val f = readState().files
        if (f.path.isBlank()) { browse(null); return }
        val root = f.root.ifBlank { "/storage/emulated/0" }
        if (f.path == root) return          // already at the top
        val parent = File(f.path).parent ?: root
        browse(parent)
    }

    /** Re-request the currently displayed folder (refresh button). */
    fun refresh() { browse(readState().files.path.ifBlank { null }) }

    /**
     * v1.23.4: flip the file browser's ordering (owner request: "notungulo
     * prothome ashbe — erokom filter korar option rakho"). Purely LOCAL:
     * the already-received listing is re-sorted instantly — no signal is
     * sent, nothing is re-downloaded, the kid phone is not touched.
     */
    fun setSort(mode: FileSortMode) {
        val f = readState().files
        if (f.sortMode == mode) return
        updateState { it.copy(
            files = f.copy(
                sortMode = mode,
                entries = sortFileEntries(f.entries, mode),
            ),
        ) }
    }

    /** Close the file manager (listeners die with the gate in onCleared). */
    fun close() {
        filesJob?.cancel()
        filesJob = null
        updateState { it.copy(files = FileBrowserUiState()) }
    }

    /** Watch one file_browse signal for its listing / failure. [gate] is
     *  the browse's own job — cancelled wholesale by the next tap. */
    private fun observeFileListing(signalId: String, gate: Job) {
        scope.launch(gate) {
            app.firestoreRepository.observeSignalFileList(signalId).collect { payload ->
                if (payload != null) {
                    val listing = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeFileList(payload)
                    }
                    if (listing != null) {
                        updateState { it.copy(
                            files = readState().files.copy(
                                active = true, requesting = false, isError = false,
                                path = listing.path,
                                root = listing.root,
                                // v1.23.4: sort into the owner's chosen
                                // order (NEWEST by default) — the kid may be
                                // an OLD app sending alphabetical order.
                                entries = sortFileEntries(
                                    listing.entries, readState().files.sortMode,
                                ),
                                total = listing.total,
                                truncated = listing.truncated,
                                statusText = "",
                            ),
                        ) }
                    } else {
                        updateState { it.copy(
                            files = readState().files.copy(
                                requesting = false, isError = true,
                                statusText = "Listing received but could not be decoded.",
                            ),
                        ) }
                    }
                    // Privacy: wipe the encrypted listing from the cloud the
                    // moment it is on screen (same contract as every report).
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileListField(signalId)
                    }
                    gate.cancel()
                }
            }
        }
        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().files.requesting) {
                            updateState { it.copy(
                                files = readState().files.copy(
                                    requesting = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // Honest waiting hints (same pacing as the reports).
        scope.launch(gate) {
            kotlinx.coroutines.delay(reportHintMs)
            if (readState().files.requesting && gate.isActive) {
                updateState { it.copy(
                    files = readState().files.copy(
                        statusText = "Still waiting — the other phone has not picked " +
                            "this up yet (offline, dozing, or its push was missed). " +
                            "It lands when that phone wakes; worst case ~15 min.",
                    ),
                ) }
            }
        }
        scope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (readState().files.requesting && gate.isActive) {
                updateState { it.copy(
                    files = readState().files.copy(
                        requesting = false, isError = true,
                        statusText = "No pickup after 10 min — the other phone is " +
                            "offline right now.",
                    ),
                ) }
            }
        }
    }

    /**
     * Download ONE file from the kid phone. The kid streams it back as
     * encrypted chunks; this collects the chunks as they arrive (deleting
     * each consumed notification), then assembles + saves the file the
     * moment the done-marker lands.
     *
     * v1.23.62 (RT-H) — THE LANE PICK: when the TARGET kid's device doc
     * reports >= 1.23.62, the command carries "|r2=1" and the payload
     * rides the Worker's R2 media lane (chunks as R2 objects, tiny empty
     * notification docs for progress, 64 MB ceiling). Anything else —
     * older kid, unknown version — sends the exact v1.23.61 bytes and the
     * Firestore chunk-doc lane. The gate is per-download and both phones'
     * fallback is the OLD lane, so ANY mixed-version pair keeps working.
     */
    fun download(entry: FileEntry) {
        if (readState().targetDeviceId.isBlank() || entry.isDir) return
        fileDownloadJob?.cancel()
        val gate = newGate()
        fileDownloadJob = gate

        // The lane verdict lives ONCE here, before the first push: every
        // re-send of the cold-wake loop reuses it. SELF-TARGET guard: the
        // Worker's media/put accepts only kid-role sessions, so a download
        // from the owner's OWN phone (the device picker can select it)
        // stays on the Firestore lane where owner-role writes are legal.
        val kidDid = readState().targetDeviceId
        val kidVersion = readState().devices
            .firstOrNull { it.deviceId == kidDid }?.appVersion
        val useR2Lane = kidDid != readState().ownDeviceId &&
            FileTransfer.kidSupportsR2Lane(kidVersion)
        val wirePath = if (useR2Lane) entry.path + FileTransfer.R2_FLAG_SUFFIX else entry.path

        scope.launch(gate) {
            // Round 3 (senderui#41): a fresh transfer starts from zero — the
            // side flow is reset here, the state's copy at completion.
            _downloadBytes.value = 0L
            updateState { it.copy(
                fileDownload = FileDownloadUiState(
                    active = true,
                    name = entry.name,
                    path = entry.path,
                    totalBytes = entry.size,
                    statusText = "Sending the download command…",
                ),
            ) }
            var sentAny = false
            // v1.13.0 COLD-WAKE: same light retry as the folder listing —
            // re-send the download command while the phone has not picked
            // any of them up (fresh pushes land ~2 s after the process
            // wakes; the kid's file service is idempotent per signal doc).
            // Audit round (high, senderui#14): every push carries ONE id —
            // the kid's per-signalId dedupe collapses the deliveries, so a
            // frozen kid that wakes to all three pushes uploads the file
            // ONCE. The old shape minted a FRESH id per push: three
            // different-id commands, a TRIPLE upload of the same file
            // (triple kid-side mobile data), bytesReceived inflated across
            // three collector sets, and the failed uploads' chunk docs left
            // in the cloud. The collector attaches on the FIRST success
            // only — the id never changes.
            val wakeId = "fd_" + java.util.UUID.randomUUID().toString().replace("-", "")
            var chunksCollected = false
            for (push in 1..FileTransfer.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "File download",
                        message = wirePath,
                        type = SignalType.file_download,
                        targetDeviceId = kidDid,
                        clientSignalId = wakeId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    updateState { it.copy(
                        fileDownload = readState().fileDownload.copy(
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${FileTransfer.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    if (!chunksCollected) {
                        chunksCollected = true
                        collectFileChunks(wakeId, gate, useR2Lane, kidDid)
                    }
                }.onFailure { t ->
                    if (!sentAny) {
                        updateState { it.copy(
                            fileDownload = readState().fileDownload.copy(
                                isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
                        return@launch
                    }
                }
                if (push == FileTransfer.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
                // Chunks started / error shown / user cancelled → stop.
                if (_downloadBytes.value > 0L ||
                    readState().fileDownload.isError || !gate.isActive
                ) break
            }
        }
    }

    /** Collect the encrypted chunks of one download + react to done/failed.
     *  [gate] is the download's own job — cancelled by cancelFileDownload.
     *
     *  v1.23.62 (RT-H): [useR2Lane] swaps ONLY the payload carrier — the
     *  notification docs, the dedup map, the settle window, the assemble
     *  and the cleanup skeleton stay byte-identical. Firestore lane: the
     *  chunk doc's data field IS the payload. R2 lane: the notification
     *  doc's data is an EMPTY envelope; the real bytes are PULLED from
     *  /api/media/get keyed "<kidDid>/<signalId>/<seq>". */
    private fun collectFileChunks(
        signalId: String,
        gate: Job,
        useR2Lane: Boolean = false,
        kidDid: String = "",
    ) {
        // The chunk listener and the done-marker listener run on DIFFERENT
        // Firestore callback threads — every touch of [chunks] is locked.
        val fileLock = Any()
        val chunks = sortedMapOf<Int, ByteArray>()

        // v1.23.62 (RT-H): one R2 pull with a bounded retry — used by both
        // the notification consumer and the done-marker settle loop.
        // Returns the decoded bytes or null (missing / unreadable / bad
        // envelope — all honest "not there (yet)" shapes).
        suspend fun pullR2Chunk(seq: Int, attempts: Int = 2): ByteArray? {
            val key = FileTransfer.r2ChunkKey(kidDid, signalId, seq)
            repeat(attempts) { attempt ->
                val envelope = com.signal.receiver.firebase.MediaLaneClient.get(app, key)
                val plain = envelope?.let { PayloadCrypto.decodePayload(it) }
                if (plain != null && plain.isNotEmpty()) return plain
                if (attempt < attempts - 1) kotlinx.coroutines.delay(1_500L)
            }
            return null
        }

        // v1.22.3 (audit H8): the decode used to runBlocking() INSIDE the
        // Firestore event-thread callback — one slow decrypt stalled EVERY
        // other snapshot delivery in the process (a big download on a slow
        // phone = ANR territory). Raw chunks now ride a channel to a
        // dedicated IO consumer; the Firestore thread only enqueues.
        // UNLIMITED is bounded in practice by FILE_DOWNLOAD_MAX_CHUNKS — the
        // same data the decoded map holds anyway.
        val decodePipe = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
        scope.launch(gate + Dispatchers.IO) {
            for (msg in decodePipe) {
                val plain = if (useR2Lane) {
                    // R2 lane: the doc was only a NOTIFICATION — the payload
                    // comes from the media lane.
                    pullR2Chunk(msg.first)
                } else {
                    PayloadCrypto.decodePayload(msg.second)
                }
                if (plain == null || plain.isEmpty()) continue
                val dup = synchronized(fileLock) {
                    if (chunks.containsKey(msg.first)) true
                    else { chunks[msg.first] = plain; false }
                }
                if (dup) continue
                // v1.23.77 (deep-audit D-9): a chunk that was already IN the
                // decode pipe when the 20-min ceiling (or a user cancel)
                // killed the gate must not write its "Streaming…" banner back
                // over the honest timeout verdict — the consumers are
                // gate-scoped, but this body runs between suspension points.
                if (!gate.isActive) return@launch
                // Round 3 (senderui#41): bump the side flow, not the whole
                // UI state — and write the "Streaming…" label only on the
                // transition (a same-value copy still mints a new state and
                // recomposes the full MonitorTab).
                _downloadBytes.value += plain.size
                val streamingText = "Streaming" +
                    if (useR2Lane) " (media lane)…" else "…"
                updateState { st ->
                    if (st.fileDownload.statusText == streamingText) st
                    else st.copy(fileDownload = st.fileDownload.copy(statusText = streamingText))
                }
                // Consume the notification server-side (keeps Firestore
                // clean — the R2 OBJECT is swept after the assemble).
                app.firestoreRepository.deleteLiveChunk(signalId, msg.first)
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    if (chunkKind != "file") return@observeLiveChunks
                    // Round 2 fix (sendervm#3): enforce the lane's own chunk
                    // window at the ENQUEUE edge. A legit kid never exceeds
                    // FILE_DOWNLOAD_MAX_CHUNKS chunks per file, so a seq
                    // outside 0..MAX-1 is a hostile/corrupt flood — the old
                    // shape buffered every DISTINCT seq (unbounded map +
                    // decode pipe). Delete the doc and store nothing.
                    if (seq < 0 || seq >= FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
                        app.firestoreRepository.deleteLiveChunk(signalId, seq)
                        return@observeLiveChunks
                    }
                    synchronized(fileLock) {
                        if (chunks.containsKey(seq)) return@observeLiveChunks
                    }
                    decodePipe.trySend(seq to data)
                },
            ).collect { }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalFileDone(signalId).collect { payload ->
                if (payload == null) return@collect
                val done = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = PayloadCrypto.decodePayload(payload) ?: return@withContext null
                        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
                        Triple(o.optString("name"), o.optLong("size"), o.optInt("chunks"))
                    }.getOrNull()
                }
                if (done == null) return@collect
                val (name, size, chunkCount) = done

                // Round 2 fix (sendervm#3): the peek lane's F-09 ceiling, at
                // last on the DOWNLOAD lane too — the settle budget, the R2
                // re-pull loop and the assemble are all chunkCount-driven,
                // so a corrupt/hostile marker with a huge count drove a
                // 6-min pull loop for seqs that can never settle. A legit
                // kid is capped at FILE_DOWNLOAD_MAX_CHUNKS; reject anything
                // outside that window honestly instead of grinding.
                if (chunkCount < 0 || chunkCount > FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
                    updateState { it.copy(
                        fileDownload = readState().fileDownload.copy(
                            active = false, isError = true,
                            statusText = "The download was lost in transit. Try again.",
                        ),
                    ) }
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileDoneField(signalId)
                        runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                    }
                    gate.cancel()
                    return@collect
                }

                // Firestore delivers the two listeners on different threads —
                // the last chunk snapshot may still be in flight when the
                // done-marker lands. Settle up to 15 s for the full set.
                // v1.23.62 (RT-H): the R2 lane settles HARDER — a notification
                // the listener missed (swept, dropped, racing the marker)
                // still names a PULLABLE object, so the settle loop RE-PULLS
                // missing seqs from the media lane inside a 6-min budget
                // (8 MB pulls are slow — the Firestore lane's 15 s would
                // flunk an honest tail).
                val settled = kotlinx.coroutines.withTimeoutOrNull(
                    if (useR2Lane) FileTransfer.R2_FILE_SETTLE_BUDGET_MS else 15_000L
                ) {
                    while (true) {
                        val have = synchronized(fileLock) { chunks.size }
                        if (have >= chunkCount) return@withTimeoutOrNull true
                        if (useR2Lane) {
                            // Pull the first MISSING seq right here (the
                            // notification consumer may already be racing
                            // for it — the map dedup arbitrates).
                            val missing = (0 until chunkCount)
                                .firstOrNull { seq ->
                                    synchronized(fileLock) { !chunks.containsKey(seq) }
                                } ?: return@withTimeoutOrNull true
                            val plain = pullR2Chunk(missing)
                            if (plain != null) {
                                var inserted = false
                                synchronized(fileLock) {
                                    if (!chunks.containsKey(missing)) {
                                        chunks[missing] = plain
                                        inserted = true
                                    }
                                }
                                // v1.23.70 (audit #25): count ONLY a real
                                // insert — the old unconditional add double-
                                // counted every chunk the racing notification
                                // consumer had already stored, and the
                                // progress bar could run past 100%.
                                if (inserted) {
                                    // Round 3 (senderui#41): side flow, not state.
                                    _downloadBytes.value += plain.size
                                    updateState { st ->
                                        if (st.fileDownload.statusText == "Streaming (media lane)…") st
                                        else st.copy(fileDownload = st.fileDownload.copy(statusText = "Streaming (media lane)…"))
                                    }
                                }
                            } else {
                                kotlinx.coroutines.delay(2_000L)
                            }
                        } else {
                            kotlinx.coroutines.delay(250L)
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true

                // Assemble + save off the main thread.
                val saved = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    // v1.23.32 (audit H-05): build the expectation list ONLY
                    // after the settle window proved the chunk count is real.
                    // The old code ran (0 until chunkCount).map BEFORE the
                    // settled check — a corrupt or hostile done-marker with a
                    // huge "chunks" value allocated a multi-gigabyte list of
                    // nulls and OOM-killed the owner app, even though the
                    // settle loop had already rejected that count.
                    if (!settled) return@withContext null
                    val expected = synchronized(fileLock) {
                        (0 until chunkCount).map { chunks[it] }
                    }
                    if (expected.any { it == null } || expected.isEmpty()) {
                        null
                    } else {
                        // v1.22.3 (audit H9): the old reduce { acc + b } copied
                        // the whole prefix once per chunk — a 20 MB / 40-chunk
                        // download churned ~400 MB of allocations.
                        // v1.23.70 (audit #25 — OOM): the parts stream
                        // STRAIGHT into the Downloads sink now (see
                        // [saveDownloadedFileStreamed]) — no ByteArrayOutputStream
                        // buffer and no toByteArray() third copy; a 64 MB
                        // R2-lane download peaks at the chunk set itself.
                        val parts = expected.filterNotNull()
                        val actualBytes = parts.sumOf { it.size }
                        if (size in 1..actualBytes.toLong() * 2) {
                            saveDownloadedFileStreamed(name.ifBlank { "download" }, parts)
                        } else null
                    }
                }
                updateState { it.copy(
                    fileDownload = readState().fileDownload.copy(
                        active = false,
                        isError = saved == null,
                        savedTo = saved ?: "",
                        // Round 3 (senderui#41): the final byte count lands in
                        // the state ONCE, so the finished banner is coherent.
                        bytesReceived = _downloadBytes.value,
                        statusText = if (saved != null)
                            "Saved to $saved — cloud copies deleted."
                        else
                            "Chunks were lost in transit (received " +
                                "${synchronized(fileLock) { chunks.size }}/$chunkCount). Try again.",
                    ),
                ) }
                // Cleanup: sweep any leftover chunk docs + wipe the marker.
                // v1.23.62 (RT-H): the R2 lane also sweeps the OBJECTS
                // (best-effort, owner may delete anywhere per the lane's
                // namespace rules; leftovers fall to the Worker's 7-day
                // cron sweep anyway).
                wipeCloudPayload {
                    app.firestoreRepository.clearSignalFileDoneField(signalId)
                    // v1.23.62 (RT-H): sweep the R2 OBJECTS first (best-effort,
                    // owner may delete anywhere per the lane's namespace
                    // rules; leftovers fall to the Worker's 7-day cron) —
                    // the runCatching below stays the lambda's tail so the
                    // wipeCloudPayload contract (Result<Unit>) holds.
                    if (useR2Lane) {
                        for (seq in 0 until chunkCount) {
                            runCatching {
                                com.signal.receiver.firebase.MediaLaneClient.delete(
                                    app, FileTransfer.r2ChunkKey(kidDid, signalId, seq)
                                )
                            }
                        }
                    }
                    runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                }
                gate.cancel()
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().fileDownload.active) {
                            updateState { it.copy(
                                fileDownload = readState().fileDownload.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }

        // 20 min hard ceiling for the whole transfer.
        scope.launch(gate) {
            kotlinx.coroutines.delay(20 * 60_000L)
            if (readState().fileDownload.active && gate.isActive) {
                updateState { it.copy(
                    fileDownload = readState().fileDownload.copy(
                        active = false, isError = true,
                        statusText = "Download timed out (partial: " +
                            "${_downloadBytes.value} bytes). Try again.",
                    ),
                ) }
                // v1.23.77 (deep-audit D-9): CANCEL THE GATE. The old ceiling
                // only wrote the error banner — the still-attached chunk
                // consumers (gate-scoped launches above) kept running, so a
                // LATE chunk flipped the banner back to "Streaming…" after
                // the honest timeout. Same gate.cancel() discipline the
                // done-marker and failure observers above already use.
                gate.cancel()
            }
        }
    }

    /** Cancel the active download (before or during the transfer). */
    fun cancelDownload() {
        fileDownloadJob?.cancel()
        fileDownloadJob = null
        updateState { it.copy(fileDownload = FileDownloadUiState()) }
    }

    /** Dismiss the finished-download banner. */
    fun clearDownloadBanner() {
        updateState { it.copy(fileDownload = FileDownloadUiState()) }
    }

    // ------------------------------------------------------------ photo peek

    /**
     * v1.16.0 PHOTO PEEK — ask the kid for an in-app preview of ONE image.
     * Same cold-wake pushes as a download (fresh pushes land ~2 s after the
     * process wakes; the service is idempotent per signal doc), then collect
     * the single preview chunk + done marker, decode it and show it inline.
     *
     * v1.17.0: [posMs] >= 0 asks for the VIDEO frame at that position (the
     * scrub slider) — appended to the wire as "|pos=<ms>"; every other peek
     * (photo / video opening thumb / audio) sends the plain path, exactly
     * the v1.16.0 bytes, so an OLD kid still answers photo peeks.
     */
    fun peek(entry: FileEntry, posMs: Long = -1L) {
        if (readState().targetDeviceId.isBlank() || entry.isDir) return
        val isImage = FileBrowser.isImageFileName(entry.name)
        val isVideo = FileBrowser.isVideoFileName(entry.name)
        val isAudio = FileBrowser.isAudioFileName(entry.name)
        if (!isImage && !isVideo && !isAudio) return
        // Only a VIDEO can be scrubbed — the slider only exists for videos.
        val scrub = isVideo && posMs >= 0
        filePeekJob?.cancel()
        lastPeekedEntry = entry
        val gate = newGate()
        filePeekJob = gate

        scope.launch(gate) {
            updateState { it.copy(
                filePeek = FilePeekUiState(
                    active = true,
                    name = entry.name,
                    kind = when { isVideo -> "video"; isAudio -> "audio"; else -> "image" },
                    fullSizeBytes = entry.size,
                    statusText = when {
                        scrub -> "Seeking to ${formatPosMs(posMs)}…"
                        else -> "Opening from the other phone…"
                    },
                ),
            ) }
            var sentAny = false
            // Audit round (high, senderui#14): same ONE-id cold-wake as
            // download/browse — every push carries [wakeId], the kid's
            // dedupe collapses the deliveries, and the peek collector
            // attaches once.
            val wakeId = "fp_" + java.util.UUID.randomUUID().toString().replace("-", "")
            var peekCollected = false
            for (push in 1..FileTransfer.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = when { isVideo -> "Video peek"; isAudio -> "Audio peek"; else -> "Photo peek" },
                        message = if (scrub) "${entry.path}|pos=$posMs" else entry.path,
                        type = SignalType.file_peek,
                        targetDeviceId = readState().targetDeviceId,
                        clientSignalId = wakeId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    updateState { it.copy(
                        filePeek = readState().filePeek.copy(
                            statusText = if (push == 1)
                                "Opening from the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${FileTransfer.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    if (!peekCollected) {
                        peekCollected = true
                        collectPeekChunks(wakeId, gate)
                    }
                }.onFailure { t ->
                    if (!sentAny) {
                        updateState { it.copy(
                            filePeek = readState().filePeek.copy(
                                active = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
                        return@launch
                    }
                }
                if (push == FileTransfer.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
                if (readState().filePeek.photoBase64 != null ||
                    readState().filePeek.isError || !gate.isActive
                ) break
            }
        }
    }

    /** Collect the preview chunks of one peek + react to done/failed. */
    private fun collectPeekChunks(signalId: String, gate: Job) {
        val peekLock = Any()
        val chunks = sortedMapOf<Int, ByteArray>()

        // v1.22.3 (audit H8): same channel hop as collectFileChunks — the
        // decode must never runBlocking() the Firestore event thread.
        val decodePipe = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
        scope.launch(gate + Dispatchers.IO) {
            for (msg in decodePipe) {
                val plain = PayloadCrypto.decodePayload(msg.second)
                if (plain == null) continue
                val dup = synchronized(peekLock) {
                    if (chunks.containsKey(msg.first)) true
                    else { chunks[msg.first] = plain; false }
                }
                if (dup) continue
                // v1.23.77 (deep-audit D-9): same in-flight-decode guard as the
                // download consumer — the 90 s peek ceiling's verdict must not
                // be flipped back to "Streaming…" by a chunk that was already
                // decoding when the gate died.
                if (!gate.isActive) return@launch
                updateState { it.copy(
                    filePeek = readState().filePeek.copy(
                        statusText = "Streaming…",
                    ),
                ) }
                app.firestoreRepository.deleteLiveChunk(signalId, msg.first)
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    if (chunkKind != "file") return@observeLiveChunks
                    // Round 2 fix (sendervm#4): same enqueue-edge chunk window
                    // as the download lane — the peek marker's count is already
                    // F-09-validated, but the notification consumer itself
                    // accepted any DISTINCT seq into the map (hostile flood →
                    // unbounded buffered bytes). Delete the doc, store nothing.
                    if (seq < 0 || seq >= FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
                        app.firestoreRepository.deleteLiveChunk(signalId, seq)
                        return@observeLiveChunks
                    }
                    synchronized(peekLock) {
                        if (chunks.containsKey(seq)) return@observeLiveChunks
                    }
                    decodePipe.trySend(seq to data)
                },
            ).collect { }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalFileDone(signalId).collect { payload ->
                if (payload == null) return@collect
                // v1.17.0: the done marker now also carries the media facts
                // (kind / durMs / w / h / posMs). Old kids send none of those
                // — every read is opt* and falls back to image/0/0x0, so the
                // v1.16.0 photo flow is byte-compatible.
                val done = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = PayloadCrypto.decodePayload(payload) ?: return@withContext null
                        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
                        DoneMarker(
                            name = o.optString("name"),
                            size = o.optLong("size"),
                            chunks = o.optInt("chunks"),
                            kind = o.optString("kind", "image"),
                            durMs = o.optLong("durMs", 0L),
                            w = o.optInt("w", 0),
                            h = o.optInt("h", 0),
                            posMs = o.optLong("posMs", -1L),
                        )
                    }.getOrNull()
                }
                if (done == null) return@collect

                // v1.23.46 (full-project audit F-09): reject an absurd
                // done-marker BEFORE anything allocates. The download path
                // got this ceiling in v1.23.32 (H-05, mirrored from
                // FileService's own 64-chunk cap) but the PEEK path never
                // did — a corrupt or hostile marker with chunks=200000
                // sailed straight into the expectation-list allocation and
                // OOM-killed the owner app. The kid's peek sender is capped
                // at FILE_PEEK_MAX_BYTES (~15 chunks), so 64 rejects only
                // garbage.
                if (done.chunks < 0 || done.chunks > FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
                    updateState { it.copy(
                        filePeek = readState().filePeek.copy(
                            active = false, isError = true,
                            statusText = "The preview was lost in transit. Try again.",
                        ),
                    ) }
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileDoneField(signalId)
                        runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                    }
                    gate.cancel()
                    return@collect
                }
                // v1.17.0: a metadata-only answer (audio without album art,
                // or a video whose codec gave no frame) sends ZERO chunks by
                // design — complete immediately with the facts and no image.
                if (done.chunks == 0) {
                    updateState { it.copy(
                        filePeek = readState().filePeek.copy(
                            active = false, isError = false,
                            photoBase64 = null,
                            previewBytes = 0,
                            kind = done.kind,
                            durationMs = done.durMs,
                            width = done.w,
                            height = done.h,
                            posMs = done.posMs,
                            statusText = "",
                        ),
                    ) }
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileDoneField(signalId)
                        runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                    }
                    gate.cancel()
                    return@collect
                }

                val settled = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    while (true) {
                        val have = synchronized(peekLock) { chunks.size }
                        if (have >= done.chunks) return@withTimeoutOrNull true
                        kotlinx.coroutines.delay(250L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true

                val assembled = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    // v1.23.46 (audit F-09): the settle verdict FIRST — the
                    // old code built the (0 until done.chunks) expectation
                    // list BEFORE consulting it, the exact H-05 shape the
                    // download path fixed in v1.23.32 (with the ceiling
                    // above this can no longer allocate anything huge, but
                    // the order is wrong regardless: never build a list the
                    // settle window has already rejected).
                    if (!settled) return@withContext null
                    val expected = synchronized(peekLock) {
                        (0 until done.chunks).map { chunks[it] }
                    }
                    if (expected.any { it == null } || expected.isEmpty()) null
                    else {
                        // v1.22.3 (audit H9): pre-sized ByteArrayOutputStream
                        // instead of the O(n^2) reduce { acc + b }.
                        val parts = expected.filterNotNull()
                        val bos = java.io.ByteArrayOutputStream(parts.sumOf { it.size })
                        for (b in parts) bos.write(b)
                        bos.toByteArray()
                    }
                }

                if (assembled != null && done.size in 1..assembled.size.toLong() * 2) {
                    val b64 = android.util.Base64.encodeToString(assembled, android.util.Base64.NO_WRAP)
                    updateState { it.copy(
                        filePeek = readState().filePeek.copy(
                            active = false, isError = false,
                            photoBase64 = b64,
                            previewBytes = assembled.size.toLong(),
                            kind = done.kind,
                            durationMs = done.durMs,
                            width = done.w,
                            height = done.h,
                            posMs = done.posMs,
                            statusText = "",
                        ),
                    ) }
                } else {
                    updateState { it.copy(
                        filePeek = readState().filePeek.copy(
                            active = false, isError = true,
                            statusText = "The preview was lost in transit. Try again.",
                        ),
                    ) }
                }
                wipeCloudPayload {
                    app.firestoreRepository.clearSignalFileDoneField(signalId)
                    runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                }
                gate.cancel()
            }
        }

        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().filePeek.active) {
                            updateState { it.copy(
                                filePeek = readState().filePeek.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }

        // Peek should be FAST — a stuck request must not linger like a big
        // download can.
        scope.launch(gate) {
            kotlinx.coroutines.delay(90_000L)
            if (readState().filePeek.active && gate.isActive) {
                updateState { it.copy(
                    filePeek = readState().filePeek.copy(
                        active = false, isError = true,
                        statusText = "Preview timed out. Try again (or use DOWNLOAD).",
                    ),
                ) }
                // v1.23.77 (deep-audit D-9): cancel the gate, exactly like the
                // download ceiling above — otherwise a late peek chunk
                // rewrites the banner back to "Streaming…" after the honest
                // 90 s verdict.
                gate.cancel()
            }
        }
    }

    /** Cancel the active peek (before or during the transfer). */
    fun cancelPeek() {
        filePeekJob?.cancel()
        filePeekJob = null
        updateState { it.copy(filePeek = FilePeekUiState()) }
    }

    /** Dismiss the arrived preview / close the viewer. */
    fun clearPeekViewer() {
        updateState { it.copy(filePeek = FilePeekUiState()) }
    }

    /** "SAVE FULL COPY" in the viewer — a normal download of the ORIGINAL
     *  file (full quality, saved to Downloads). */
    fun downloadPeeked() {
        lastPeekedEntry?.let { download(it) }
    }

    /**
     * v1.17.0: the video slider settled — re-peek the SAME file for the
     * frame at [posMs]. Only valid for a video (the slider only exists
     * there); guarded again inside so a stale call can never browse-spam.
     */
    fun scrubVideoPeek(posMs: Long) {
        val entry = lastPeekedEntry ?: return
        if (!FileBrowser.isVideoFileName(entry.name)) return
        if (posMs < 0) return
        peek(entry, posMs)
    }

    /** "1:23" / "0:07" + the peek done-marker/listing types + the file
     *  decoders + mime guess — v1.22.7: all moved to SenderVmDecoders.kt
     *  (pure). */

    /**
     * v1.23.70 (audit #25 — OOM): the assembled-copy eliminator. The old
     * download path held every chunk in the `chunks` map (unavoidable
     * without a disk-spooling consumer), then ADDED a pre-sized
     * ByteArrayOutputStream copy of the whole file and a THIRD copy from
     * toByteArray() — a 64 MB R2-lane download peaked at ~192 MB+ of heap
     * and OOM-killed low-RAM owner phones. The parts now stream STRAIGHT
     * into the MediaStore / Downloads sink, one write each, no whole-file
     * buffer: peak stays at the chunk set itself (~1x). (v1.23.77 deep-audit
     * D-10: the single-shot [saveDownloadedFile] wrapper that used to
     * delegate here with one part had zero callers since this streaming
     * rewrite — deleted.)
     */
    private fun saveDownloadedFileStreamed(name: String, parts: List<ByteArray>): String? {
        return try {
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "download" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, guessMimeType(safeName))
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = app.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                try {
                    val os = resolver.openOutputStream(uri)
                        ?: error("openOutputStream returned null")
                    os.use { for (b in parts) it.write(b) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    "Downloads/$safeName"
                } catch (t: Exception) {
                    // v1.23.33 (audit L-18): the IS_PENDING row used to stay
                    // orphaned in MediaStore on every write failure (and on a
                    // null stream) — invisible to the user, lingering for
                    // days. Delete it; the caller reports the miss honestly.
                    runCatching { resolver.delete(uri, null, null) }
                    android.util.Log.w("SenderVM", "download save failed: ${t.message}")
                    null
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var target = File(dir, safeName)
                var i = 1
                val base = File(safeName).nameWithoutExtension
                val ext = File(safeName).extension
                while (target.exists()) {
                    target = if (ext.isNotBlank()) File(dir, "$base($i).$ext") else File(dir, "$base($i)")
                    i++
                }
                // Round 2 fix (files handoff, senderui lane): temp + rename —
                // the pre-Q path used to stream STRAIGHT into the final
                // Downloads name, so a mid-write process death or a full
                // disk left a PARTIAL file with the real name (the owner
                // sees a corrupt "photo.jpg" that never completes). The
                // Q+ lane's IS_PENDING already gave atomicity; this brings
                // the legacy lane to the same contract: a .part scratch
                // file, an atomic same-filesystem rename, .part deleted on
                // any failure.
                val scratch = File(dir, "${target.name}.part")
                try {
                    scratch.outputStream().use { os -> for (b in parts) os.write(b) }
                    if (!scratch.renameTo(target)) {
                        runCatching { scratch.delete() }
                        android.util.Log.w("SenderVM", "download save (pre-Q): rename to Downloads failed")
                        return null
                    }
                } catch (t: Throwable) {
                    runCatching { scratch.delete() }
                    android.util.Log.w("SenderVM", "download save (pre-Q) failed: ${t.message}")
                    return null
                }
                target.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Rough mime guess — v1.22.7: moved to SenderVmDecoders.kt (pure). */

    /**
     * v1.23.33 (audit H-21 phase 2): the ViewModel's onCleared contract —
     * drop the browse + download listeners (chunk docs left in the cloud
     * are swept by the kid's late sweep).
     * v1.23.70 (audit #25): filePeekJob joins the cancellation — a peek
     * left running past onCleared kept its observers attached (and its
     * 90 s watchdog alive) for a screen the user already left.
     */
    fun cancelJobs() {
        filesJob?.cancel()
        fileDownloadJob?.cancel()
        filePeekJob?.cancel()
    }
}
