package com.signal.receiver.files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.LiveStream
import com.signal.receiver.util.ForegroundGate
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileInputStream

/**
 * v1.12.0 — FILE MANAGER service (kid side).
 *
 * Two actions, one service — both requested by the owner's phone:
 *
 *  - BROWSE: list ONE directory of the shared storage in real time (fresh
 *    read on every request — NO database, nothing stored locally) and write
 *    the encrypted listing into the signal doc. Fast (milliseconds), but it
 *    runs in the service anyway so the SAME warm-hold that fixed live-stream
 *    restarts (v1.10.9) also keeps folder-to-folder browsing snappy: without
 *    it, the ROM freezes this process ~30 s after each command and the next
 *    folder tap sits in the push queue for minutes.
 *
 *  - DOWNLOAD: stream ONE file back in encrypted chunks using the SAME
 *    {id}__c{seq} chunk docs live streams use (kind = "file"), then write a
 *    "done" marker into the signal doc so the owner knows the byte count.
 *    Chunks are written SEQUENTIALLY (each awaited) so the done marker can
 *    never land before its chunks. Self-capping: 20 MB / 64 chunks on the
 *    Firestore lane, 64 MB / 8 chunks on the v1.23.62 R2 media lane.
 *    (Round 2 fix (files#5): doc drift — the header still said only
 *    "20 MB / 64 chunks", two lanes after v1.23.62.)
 *
 * Same lifecycle armor as LiveStreamService (the lessons of v1.10.8-v1.11.0,
 * applied from day one):
 *  - dataSync foreground service (no runtime permission needed) + notification
 *  - PARTIAL_WAKE_LOCK while a download runs (EMUI freezes background work)
 *  - generation counter so an OLD run's finally never kills a NEWER run
 *  - 4-minute warm-hold after every action (restart-friendliness)
 *  - late chunk sweep (+60 s) so abandoned downloads never pile up in Firestore
 *  - stale-stop guard (createdAt compare) via [stopFromRemote]
 */
class FileService : LifecycleService() {

    companion object {
        private const val TAG = "FileService"
        private const val NOTIF_ID = 2006
        private const val CHANNEL_ID = "file_service"

        const val EXTRA_ACTION = "fileAction"
        const val ACTION_BROWSE = "browse"
        const val ACTION_DOWNLOAD = "download"
        /** v1.16.0 PHOTO PEEK — decode + compress ONE image on this phone and
         *  stream back only the preview (owner shows it inline). */
        const val ACTION_PEEK = "peek"
        const val EXTRA_PATH = "path"
        /** Chunk-doc kind marker for file downloads (live streams use
         *  audio/video/screen). The owner filters on this. */
        const val KIND_FILE = "file"

        /** Handle for SignalHandler's `stop` routing. */
        @Volatile var instance: FileService? = null
            private set

        /**
         * Stop a running download (stale-stop guarded by the STOP signal's
         * creation time, exactly like LiveStreamService.stopIfRunning).
         */
        fun stopIfRunning(stopCreatedAtMs: Long = 0L) {
            instance?.stopFromRemote(stopCreatedAtMs)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var workJob: Job? = null
    private var graceJob: Job? = null

    /** When the RUNNING action's own signal was created (stale-stop guard). */
    @Volatile private var startedAtMs = 0L

    /**
     * v1.22.23 (audit perf): how many live-chunk docs THIS action has
     * published ("{signalId}__c{seq}", seq from 0 — download loop and the
     * peek's single chunk). The +5 min sweep passes it to
     * deleteAllLiveChunks so the cleanup is a pure deterministic batch
     * delete — the old sweep QUERIED the chunks back first, downloading
     * the whole 20 MB it had just uploaded (double mobile data).
     * Over-stating is harmless (deleting an id that never landed is a
     * no-op); a REPLACED action resets the counter under a new generation,
     * and the old sweep's generation check then falls back to the query
     * path (correctness first). Read at sweep time (+5 min), so even
     * in-flight writes have long finished.
     */
    @Volatile private var writtenChunkCount = 0

    /** Bumped on every action start (old-finally vs newer-run guard). */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val signalId = intent?.getStringExtra("signalId")
        val action = intent?.getStringExtra(EXTRA_ACTION)
        val path = intent?.getStringExtra(EXTRA_PATH)
        if (signalId == null || action == null) {
            // Satisfy the startForegroundService() contract before bailing.
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs())
            stopSelfClean()
            return START_NOT_STICKY
        }

        // Defence in depth — SignalHandler verified the storage permission
        // before launching the trampoline; re-check here (it can be revoked
        // between the two moments).
        val app = SignalApp.get(this)
        if (!app.permissionManager.hasAllFilesAccess()) {
            ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs())
            reportFailure(signalId, "file_access_missing")
            stopSelfClean()
            return START_NOT_STICKY
        }

        val entered = ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs())
        if (!entered) {
            // v1.23.12 (audit 11): the fixed contract — false means BOTH the
            // typed and the dataSync entry failed (not "running via fallback"
            // as the old log line assumed). A non-foreground service started
            // via startForegroundService crashes within the 5 s window —
            // fail this action honestly instead.
            Log.e(TAG, "startForeground failed on both types — failing the file action")
            reportFailure(signalId, "foreground_service_refused")
            stopSelf()
            return START_NOT_STICKY
        }

        // One action at a time: a previous run (if any) is replaced.
        workJob?.cancel()
        graceJob?.cancel()
        graceJob = null
        instance = this
        // v1.22.23 (audit perf): per-action chunk counter for the ZERO-DATA
        // sweep — see the field's own comment below.
        writtenChunkCount = 0
        startedAtMs = intent.getLongExtra("createdAt", 0L).takeIf { it > 0 }
            ?: System.currentTimeMillis()

        val myGen = generation.incrementAndGet()
        // v1.23.33 (audit L-53): capture THIS action's lock object — the
        // finally below used to release only on a generation match, so a
        // REPLACED action leaked its lock until the 5-minute timeout; and
        // releasing the shared field would have killed the REPLACEMENT's
        // lock instead. The local reference releases exactly ours.
        //
        // v1.23.47 (full-project audit F-28): ACQUIRE BEFORE CAPTURE. The
        // L-53 capture used to run BEFORE the coroutine's
        // acquireWakeLock() — on the FIRST action myLock was null (the
        // field was still empty), the finally released NOTHING, and the
        // fresh 50-minute lease burned to its timeout with the field still
        // pointing at the held lock. The lock is taken HERE (download/peek
        // only — browse stays lock-free as before), so the capture below is
        // guaranteed to see the object its own finally will release.
        if (action == ACTION_DOWNLOAD || action == ACTION_PEEK) {
            acquireWakeLock()
        }
        val myLock = wakeLock
        // Download reads + uploads run on IO (the v1.11.0 lesson: never let
        // blocking file/network work near the main thread). Browse is quick
        // but rides the same lane for consistency.
        workJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (action == ACTION_DOWNLOAD) {
                    runDownload(signalId, path)
                } else if (action == ACTION_PEEK) {
                    // Decoding a 12-48 MP photo is real CPU work — the wake
                    // lock was already taken above (F-28).
                    runPeek(signalId, path)
                } else {
                    runBrowse(signalId, path)
                }
            } catch (t: Throwable) {
                // v1.22.23 (audit): a CANCELLED action is NOT a failure — the
                // owner tapping into another folder (or a stop signal)
                // cancels the previous actionJob, and the old catch wrote a
                // bogus "file_read_failed" onto THAT action's signal doc.
                // Rethrow so the coroutine ends as normal cancellation;
                // only genuine crashes take the honest-failure path.
                if (t is CancellationException) throw t
                // v1.22.13 (full-project audit): runPeek's
                // MediaMetadataRetriever.setDataSource THROWS on a corrupt
                // peeked file and BitmapFactory can OOM on huge decodes —
                // with only try/finally the exception escaped into
                // lifecycleScope and killed the whole process in the
                // background (CameraService/LiveStreamService got this catch
                // in v1.22.3's audit H4; this service was missed). Report an
                // honest failure the owner's watcher can display.
                Log.e(TAG, "file action crashed: ${t.message}")
                runCatching { reportFailure(signalId, "file_read_failed") }
            } finally {
                runCatching { myLock?.let { if (it.isHeld) it.release() } }
                if (wakeLock === myLock) wakeLock = null
                scheduleEndOfAction(signalId, myGen)
            }
        }
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------- browse

    /**
     * List one directory and write the encrypted listing into the signal
     * doc. The path arrives in the signal's message field; null/blank/"root"
     * means the storage root. Never fails silently — every bad outcome gets
     * a reason the owner's phone can display.
     */
    private suspend fun runBrowse(signalId: String, path: String?) {
        val app = SignalApp.get(this)
        val listing = FileBrowser.listDirectory(this, path)
        if (listing == null) {
            val reason = when {
                !FileBrowser.isSafeDirectory(path ?: FileBrowser.storageRoot()) &&
                    path != null && path.isNotBlank() && path.trim() != FileBrowser.PATH_ROOT ->
                    "file_path_rejected"
                else -> "file_browse_failed"
            }
            reportFailure(signalId, reason)
            return
        }
        val ok = runCatching {
            // v1.23.76 (audit FR-12): direct-then-bridge — the bare
            // updateSignalFileList call parked forever on a stalled
            // Firestore channel (no listing AND no honest failure, and
            // this workJob's finally never ran). The resilient twin
            // bounds the direct write (20 s) and falls back to the
            // HTTPS bridge exactly like the fileDone marker already
            // does; reportFailure now only fires when BOTH lanes
            // refused.
            app.firestoreRepository.updateSignalFileListResilient(signalId, listing.json)
        }.isSuccess
        if (!ok) reportFailure(signalId, "file_browse_failed")
        Log.i(TAG, "Browse ${listing.path}: ${listing.total} entries " +
            "(truncated=${listing.truncated})")
    }

    // ----------------------------------------------------------- download

    /**
     * Stream ONE file back as encrypted chunk docs (kind = "file"), then
     * write the done marker. Sequential writes keep the marker honest: when
     * the owner sees it, every chunk of the file is already in Firestore.
     */
    private suspend fun runDownload(signalId: String, rawPath: String?) {
        val app = SignalApp.get(this)

        // v1.23.62 (RT-H): the owner appends "|r2=1" when IT speaks the
        // R2 lane AND this kid's device doc reported >= 1.23.62 — the
        // payload then rides the Worker's R2 media objects (keys "<did>/
        // <signalId>/<seq>") instead of Firestore chunk docs, and only a
        // TINY empty notification doc per chunk keeps the owner's progress
        // UX alive. No flag (old owner, or version unknown) = the exact
        // v1.23.61 Firestore bytes.
        val (path, useR2Lane) = FileTransfer.stripR2Flag(rawPath.orEmpty())

        if (path.isBlank()) {
            reportFailure(signalId, "file_path_rejected")
            return
        }
        // v1.23.33 (audit M-46): the ONE shared jail (FileBrowser.jailedFile)
        // — this was the third drifting copy of the check.
        val file = FileBrowser.jailedFile(path) ?: run {
            reportFailure(signalId, "file_path_rejected")
            return
        }
        if (!file.isFile || !file.canRead()) {
            reportFailure(signalId, "file_read_failed")
            return
        }
        val size = try { file.length() } catch (_: Exception) { 0L }
        if (size <= 0L) {
            // v1.23.70 (audit #25): an EMPTY file is not a read failure —
            // its own honest reason (the owner's text says exactly what is
            // wrong instead of "could not read (moved or protected)").
            reportFailure(signalId, if (file.exists()) "file_empty" else "file_read_failed")
            return
        }
        // v1.23.62 (RT-H): the lane picks BOTH the chunk size and the file
        // ceiling — the R2 lane has no Firestore 1 MB doc cap to honor.
        // (Long on BOTH branches — the Firestore const is an Int.)
        //
        // Audit round (high, spine#3): bounded key wait BEFORE the first
        // chunk encrypts — a fresh install whose /api/key has not answered
        // yet used to write every chunk as legacy enc1 (static APK key =
        // obfuscation only). One wait covers the whole chunk ladder.
        PayloadCrypto.awaitRealKey()
        val chunkBytes: Long = if (useR2Lane) FileTransfer.R2_FILE_CHUNK_BYTES
            else FileTransfer.FILE_DOWNLOAD_CHUNK_BYTES.toLong()
        val maxBytes = if (useR2Lane) FileTransfer.R2_FILE_MAX_BYTES
            else FileTransfer.FILE_DOWNLOAD_MAX_BYTES
        if (size > maxBytes) {
            reportFailure(signalId, "file_too_large")
            return
        }
        val expectedChunks = ((size + chunkBytes - 1) / chunkBytes).toInt()
        if (expectedChunks > FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
            reportFailure(signalId, "file_too_large")
            return
        }

        Log.i(TAG, "Download ${file.name}: $size bytes in $expectedChunks chunks" +
            if (useR2Lane) " (R2 media lane)" else "")

        // The R2 lane needs this phone's did for the object-key namespace
        // (the Worker enforces it against the kid token's did claim).
        val myDid = if (useR2Lane) {
            app.settingsStore.data.first().deviceId
        } else ""

        val buffer = ByteArray(chunkBytes.toInt())
        try {
            FileInputStream(file).use { input ->
                var seq = 0
                while (true) {
                    // v1.23.33 (audit L-60): FILL-READ loop — a single
                    // short read used to consume a whole chunk slot, so a
                    // valid <=20 MB file could exceed the chunk cap on a
                    // slow storage stack and fail with a false
                    // "file_too_large".
                    var off = 0
                    while (off < buffer.size) {
                        val n = input.read(buffer, off, buffer.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off == 0) break
                    if (seq >= FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS) {
                        reportFailure(signalId, "file_too_large")
                        return
                    }
                    val slice = if (off == buffer.size) buffer else buffer.copyOf(off)
                    // Sequential (awaited) write — the done marker must never
                    // overtake a chunk. A single failure aborts the whole
                    // download with a clear reason.
                    // v1.22.3 (audit H5): 45 s ceiling per chunk — offline,
                    // the FIRST write used to suspend forever and the whole
                    // service stuck mid-download, forever.
                    // v1.23.60 (RT-E): the resilient ladder — direct 20 s
                    // then the HTTPS bridge, sticky per stream — so a
                    // black-holed gRPC channel costs ONE stall, not one per
                    // chunk (the download no longer dies halfway while the
                    // bytes sit in memory).
                    //
                    // v1.23.62 (RT-H) splits the two lanes:
                    //  FIRESTORE lane (old): the payload itself rides the
                    //   chunk doc (base64 of the slice) — 45 s per chunk,
                    //   unchanged bytes.
                    //  R2 lane: the payload goes to /api/media/put FIRST
                    //   (120 s budget — 8 MB on a slow uplink is honest
                    //   work; a 409 already_exists from a retried upload of
                    //   the same key counts as DONE, the create-only
                    //   contract), and only then a TINY EMPTY notification
                    //   doc (same writeLiveChunkResilient ladder) tells the
                    //   owner the seq exists. The notification never lies:
                    //   it is written only after the object landed.
                    val wrote = if (useR2Lane) {
                        val envelope = PayloadCrypto.encryptToPayload(slice)
                        val key = FileTransfer.r2ChunkKey(myDid, signalId, seq)
                        val put = withTimeoutOrNull(FileTransfer.R2_FILE_PUT_BUDGET_MS) {
                            com.signal.receiver.firebase.MediaLaneClient.put(app, key, envelope)
                        }
                        when {
                            put == null -> false
                            // v1.23.75 (audit MED-01): the client folds the
                            // create-only 409 already_exists into SUCCESS —
                            // the string-sniff that used to live only here is
                            // every retried-upload caller's birthright now.
                            put.isSuccess -> true
                            else -> false
                        } && withTimeoutOrNull(45_000L) {
                            app.firestoreRepository.writeLiveChunkResilient(signalId, seq, KIND_FILE, "")
                        }?.isSuccess == true
                    } else {
                        val b64 = Base64.encodeToString(slice, Base64.DEFAULT)
                        withTimeoutOrNull(45_000L) {
                            app.firestoreRepository.writeLiveChunkResilient(signalId, seq, KIND_FILE, b64)
                        }?.isSuccess == true
                    }
                    if (!wrote) {
                        reportFailure(signalId, "file_upload_failed")
                        return
                    }
                    seq++
                    // v1.22.23: chunk published — the sweep's zero-data
                    // delete count (over-stating is a harmless no-op).
                    writtenChunkCount = seq
                    if (off < buffer.size) break // EOF reached — done
                }
                // All chunks landed — tell the owner the byte count + chunk
                // count so the assemble step can verify completeness. The
                // R2 lane stamps "lane":"r2" (diagnostics only — the owner
                // already knows from the flag it sent; an old owner's
                // done-parse ignores the extra key).
                val done = org.json.JSONObject()
                    .put("name", file.name)
                    .put("size", size)
                    .put("chunks", seq)
                    .apply { if (useR2Lane) put("lane", "r2") }
                    .toString()
                val marked = withTimeoutOrNull(45_000L) {
                    app.firestoreRepository.updateSignalFileDoneResilient(signalId, done)
                }?.isSuccess == true
                if (!marked) reportFailure(signalId, "file_upload_failed")
                Log.i(TAG, "Download complete: $seq chunks")
            }
        } catch (e: Exception) {
            Log.w(TAG, "download failed: ${e.message}")
            reportFailure(signalId, "file_read_failed")
        }
    }

    // --------------------------------------------------------------- peek

    /**
     * v1.16.0 PHOTO PEEK — decode ONE image here, compress it to a
     * <=1080px JPEG, and stream it back as a single chunk + done marker
     * (the exact same wire shape a download uses, so the owner's existing
     * collectors work unchanged). The owner's app then shows the preview
     * INLINE — the whole point: no download, no gallery hop, and a 3-5 MB
     * camera photo costs one ~200 KB chunk instead of the full file.
     *
     * v1.17.0 VIDEO + AUDIO PEEK — same single-chunk wire, extended done
     * marker: a video answers with a frame thumbnail (at the opening 10%
     * mark, or at an owner-scrubbed position via "|pos=<ms>") plus duration
     * and resolution; an audio file answers with duration and its embedded
     * album art when present. A missing frame/art is NOT an error — the
     * metadata alone still tells the owner what the file is; only an
     * unreadable container (no duration) fails honestly.
     */
    private suspend fun runPeek(signalId: String, rawPath: String?) {
        val app = SignalApp.get(this)

        if (rawPath.isNullOrBlank()) {
            reportFailure(signalId, "file_path_rejected")
            return
        }
        // v1.17.0 SCRUB: optional "|pos=<ms>" appended by the owner's video
        // slider. Stripped BEFORE the jail; absent on every photo peek
        // (byte-compatible with v1.16.0 kids) and on a video's opening thumb.
        val markerAt = rawPath.indexOf("|pos=")
        val scrubPosMs = if (markerAt >= 0) {
            rawPath.substring(markerAt + 5).trim().toLongOrNull() ?: -1L
        } else -1L
        val pathOnly = (if (markerAt >= 0) rawPath.substring(0, markerAt) else rawPath).trim()

        val isImage = FileBrowser.isImageFileName(pathOnly)
        val isVideo = FileBrowser.isVideoFileName(pathOnly)
        val isAudio = FileBrowser.isAudioFileName(pathOnly)
        if (!isImage && !isVideo && !isAudio) {
            // v1.23.33 (audit L-60): the honest per-kind reason — a
            // VIDEO/AUDIO peek used to fail as "image_unsupported".
            reportFailure(signalId, "file_unsupported")
            return
        }
        // v1.23.33 (audit M-46): the ONE shared jail (FileBrowser.jailedFile)
        // — this was the fourth drifting copy of the canonicalize-and-prefix
        // check.
        val file = FileBrowser.jailedFile(pathOnly) ?: run {
            reportFailure(signalId, "file_path_rejected")
            return
        }
        if (!file.isFile || !file.canRead()) {
            reportFailure(signalId, "file_read_failed")
            return
        }

        var preview: ByteArray? = null
        var kind = "image"
        var durMs = 0L
        var w = 0
        var h = 0

        if (isImage) {
            // v1.16.0 path, unchanged.
            preview = compressPreview(file)
            if (preview == null) {
                reportFailure(signalId, "image_decode_failed")
                return
            }
        } else {
            // v1.17.0: video / audio metadata + frame / album art.
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                durMs = retriever.extractMetadata(
                    android.media.MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull() ?: 0L
                if (durMs <= 0L) {
                    reportFailure(signalId, "media_read_failed")
                    return
                }
                if (isVideo) {
                    kind = "video"
                    w = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                    )?.toIntOrNull() ?: 0
                    h = retriever.extractMetadata(
                        android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                    )?.toIntOrNull() ?: 0
                    // Opening thumb: the 10% mark (or 3 s, whichever is
                    // smaller) — past any black intro, before the outro.
                    val atMs = if (scrubPosMs >= 0) scrubPosMs.coerceAtMost(durMs)
                    else (durMs / 10L).coerceAtMost(3_000L)
                    val frame = runCatching {
                        retriever.getFrameAtTime(
                            atMs * 1000L,
                            android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                        )
                    }.getOrNull()
                    // v1.17.4 (audit): recycle the source bitmap — the
                    // preview pipeline keeps its OWN compressed copy; the
                    // full-res frame was pure garbage waiting for the GC
                    // (repeated peeks on a low-RAM phone pile up).
                    if (frame != null) {
                        preview = compressBitmapPreview(frame)
                        frame.recycle()
                    }
                    // frame == null (unsupported codec) is NOT fatal — the
                    // metadata alone still answers "what is this file".
                } else {
                    kind = "audio"
                    val artBytes = runCatching { retriever.embeddedPicture }.getOrNull()
                    if (artBytes != null && artBytes.isNotEmpty()) {
                        val bmp = runCatching {
                            android.graphics.BitmapFactory.decodeByteArray(artBytes, 0, artBytes.size)
                        }.getOrNull()
                        // v1.17.4 (audit): same recycle discipline as the
                        // video frame above.
                        if (bmp != null) {
                            preview = compressBitmapPreview(bmp)
                            bmp.recycle()
                        }
                    }
                }
            } finally {
                runCatching { retriever.release() }
            }
        }

        if (preview != null && preview.size > FileTransfer.FILE_PEEK_MAX_BYTES) {
            // compressBitmapPreview caps at the chunk budget; this is the
            // belt-and-braces that keeps the wire honest if that ever slips.
            preview = null
        }

        if (preview != null) {
            val b64 = Base64.encodeToString(preview, Base64.DEFAULT)
            // v1.22.3 (audit H5): 45 s ceiling — same offline-hang fix as
            // the download path. v1.23.60 (RT-E): the resilient ladder —
            // direct 20 s then the HTTPS bridge.
            val wrote = withTimeoutOrNull(45_000L) {
                app.firestoreRepository.writeLiveChunkResilient(signalId, 0, KIND_FILE, b64)
            }?.isSuccess == true
            if (!wrote) {
                reportFailure(signalId, "file_upload_failed")
                return
            }
            // v1.22.23: the peek's single chunk (seq 0) is the whole count.
            writtenChunkCount = 1
        }
        val done = org.json.JSONObject()
            .put("name", file.name)
            .put("size", (preview?.size ?: 0).toLong())
            .put("chunks", if (preview != null) 1 else 0)
            .put("kind", kind)
            .put("durMs", durMs)
            .put("w", w)
            .put("h", h)
        if (scrubPosMs >= 0) done.put("posMs", scrubPosMs)
        val marked = withTimeoutOrNull(45_000L) {
            app.firestoreRepository.updateSignalFileDoneResilient(signalId, done.toString())
        }?.isSuccess == true
        if (!marked) reportFailure(signalId, "file_upload_failed")
        Log.i(
            TAG,
            "Peek ${file.name} [$kind]: ${file.length()} B -> ${preview?.size ?: 0} B preview, " +
                "dur=${durMs}ms"
        )
    }

    /**
     * v1.17.0: compress an in-memory Bitmap (a video frame or album art)
     * into a peek-sized JPEG — the same cap ladder as photo previews:
     * downscale to <=[FileTransfer.FILE_PEEK_MAX_DIM_PX], quality 85 -> 60 -> 40,
     * dimension halves until it fits one chunk. Null only when it genuinely
     * cannot fit (never for a sane frame).
     */
    private fun compressBitmapPreview(src: android.graphics.Bitmap): ByteArray? {
        var dim = FileTransfer.FILE_PEEK_MAX_DIM_PX
        repeat(3) {
            var scaled = src
            try {
                if (maxOf(scaled.width, scaled.height) > dim) {
                    val ratio = dim.toFloat() / maxOf(scaled.width, scaled.height)
                    val w = (scaled.width * ratio).toInt().coerceAtLeast(1)
                    val h = (scaled.height * ratio).toInt().coerceAtLeast(1)
                    scaled = runCatching {
                        android.graphics.Bitmap.createScaledBitmap(scaled, w, h, true)
                    }.getOrDefault(scaled)
                }
                for (q in intArrayOf(85, 60, 40)) {
                    val bos = java.io.ByteArrayOutputStream()
                    if (scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, bos)) {
                        val out = bos.toByteArray()
                        if (out.size <= FileTransfer.FILE_PEEK_MAX_BYTES) return out
                    }
                }
                dim /= 2
                if (dim < 200) return null
            } finally {
                // v1.17.4 (audit): release every INTERMEDIATE bitmap this
                // iteration created (never the caller's source — the caller
                // recycles that itself).
                if (scaled !== src) runCatching { scaled.recycle() }
            }
        }
        return null
    }

    /**
     * Decode + downscale + recompress ONE image into a peek-sized JPEG.
     * Memory-safe on 48 MP shots: bounds pass first, inSampleSize decode,
     * then an exact scaled bitmap. Quality steps down (85 -> 60 -> 40) and
     * the target dimension halves (1080 -> 540) until the result fits one
     * chunk; a normal photo settles at the first step.
     */
    private fun compressPreview(file: File): ByteArray? {
        val bounds = android.graphics.BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var dim = FileTransfer.FILE_PEEK_MAX_DIM_PX
        repeat(3) {
            val sample = maxOf(1, maxOf(bounds.outWidth, bounds.outHeight) / dim)
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = maxOf(1, Integer.highestOneBit(sample * 2 - 1))
            }
            val raw = android.graphics.BitmapFactory.decodeFile(file.absolutePath, opts)
                ?: return null
            val scaled = if (maxOf(raw.width, raw.height) > dim) {
                val ratio = dim.toFloat() / maxOf(raw.width, raw.height)
                val w = (raw.width * ratio).toInt().coerceAtLeast(1)
                val h = (raw.height * ratio).toInt().coerceAtLeast(1)
                try {
                    val s = android.graphics.Bitmap.createScaledBitmap(raw, w, h, true)
                    if (s !== raw) raw.recycle()
                    s
                } catch (_: OutOfMemoryError) { raw }
            } else raw

            for (q in intArrayOf(85, 60, 40)) {
                val bos = java.io.ByteArrayOutputStream()
                if (scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, bos)) {
                    val out = bos.toByteArray()
                    if (out.size <= FileTransfer.FILE_PEEK_MAX_BYTES) {
                        if (scaled !== raw) scaled.recycle()
                        else raw.recycle()
                        return out
                    }
                }
            }
            if (scaled !== raw) scaled.recycle() else raw.recycle()
            dim /= 2 // 1080 -> 540 -> 270; a real image never needs step 3
            if (dim < 200) return null
        }
        return null
    }

    // --------------------------------------------------------------- misc

    fun stopFromRemote(stopCreatedAtMs: Long = 0L) {
        lifecycleScope.launch(Dispatchers.Default) {
            // Stale-stop guard — a STOP created BEFORE this action's signal
            // belongs to an older request and must not kill this one.
            if (stopCreatedAtMs > 0 && startedAtMs > 0 && stopCreatedAtMs < startedAtMs) {
                Log.i(TAG, "Ignoring stale stop (created before this action)")
                return@launch
            }
            workJob?.cancel()
        }
    }

    private fun reportFailure(signalId: String, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper.
        SignalApp.get(this).reportSignalFailure(signalId, reason)
    }

    /** Plain dataSync service — no runtime permission gate applies. */
    private fun typedFgs(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else 0

    private fun acquireWakeLock() {
        // Round 2 fix (files#1): the R-LOCK pattern LiveStreamService got in
        // v1.23.52 (realtime audit LV-2) — a REPLACING download/peek reaches
        // here while the OLD action's lock is still held (its L-53/F-28
        // finally has not run yet). The old `if (wakeLock?.isHeld == true)
        // return` made action B INHERIT A's lock object, and A's finally then
        // released it mid-B (and nulled the field) — B's whole upload ran
        // with no CPU lease on exactly the dozing ROMs this lock exists for.
        // Release what is held and take a FRESH lease every action; each
        // action's own finally releases exactly the object it captured.
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        val pm = getSystemService<PowerManager>() ?: return
        // v1.23.33 (kid ANR batch): the lease used to be 5 min while the
        // LEGAL worst case is 64 chunks x 45 s of slow-but-succeeding
        // writes ≈ 48 min — the CPU lock lapsed mid-download on aggressive
        // ROMs while the service stayed foreground. 50 min covers the worst
        // case; a fast download still releases it early in the work
        // finally (unchanged).
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::FileService",
        ).apply { acquire(50 * 60_000L) }
    }

    private fun stopSelfClean() {
        instance = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Same end-of-action hygiene as LiveStreamService: late chunk sweep at
     * +5 min (v1.22.23 audit: was +60 s — a 20 MB download on a slow
     * network or a backgrounded owner app routinely outlived 60 s, and the
     * kid then deleted chunks the owner was STILL downloading, killing the
     * transfer mid-flight; the sweep is chunk-deletion timing, independent
     * of the CPU lease — see acquireWakeLock) and the 4-minute grace warm-hold
     * that keeps the process
     * responsive for the owner's NEXT command (the v1.10.9 restart fix,
     * applied to file browsing).
     */
    private fun scheduleEndOfAction(signalId: String, gen: Int) {
        val app = runCatching { SignalApp.get(this) }.getOrNull()
        if (app != null) {
            app.appScope.launch {
                delay(5 * 60_000L)
                // v1.22.23: generation-guarded count — a REPLACED action has
                // since reset the counter under a newer generation, so this
                // old sweep falls back to the query path instead of using
                // the new action's count.
                val count = if (generation.get() == gen) {
                    writtenChunkCount.takeIf { it > 0 }
                } else {
                    null
                }
                runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId, count) }
                    .onFailure { Log.w(TAG, "late chunk sweep failed: ${it.message}") }
            }
        }
        if (generation.get() == gen) {
            // v1.17.4: the log text claimed the release happened HERE, but
            // the actual release runs in the work coroutine's finally (see
            // onStartCommand) — this block only confirms the generation
            // match for the warm-hold decision below.
            Log.i(TAG, "action over (wake lock already released by the work finally)")
        }
        if (graceJob?.isActive == true) return
        graceJob = lifecycleScope.launch {
            delay(LiveStream.LIVE_WARM_HOLD_MS)
            if (workJob?.isActive == true) {
                Log.i(TAG, "warm-hold superseded by a newer action — not stopping")
                return@launch
            }
            Log.i(TAG, "grace warm-hold over — stopping service")
            stopSelfClean()
        }
    }

    override fun onDestroy() {
        workJob?.cancel()
        graceJob?.cancel()
        graceJob = null
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        instance = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.camera_service_channel), // reuse the neutral label
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.camera_service_channel) }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle(getString(R.string.camera_service_title))
        .setContentText(getString(R.string.camera_service_text))
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_MIN)
        .setOngoing(true)
        .build()
}
