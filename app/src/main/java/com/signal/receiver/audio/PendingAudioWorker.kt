package com.signal.receiver.audio

import android.content.Context
import android.util.Log
import com.google.firebase.firestore.FirebaseFirestoreException
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AmbientAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Durable retry queue for audio uploads that failed while the phone had no
 * usable network (or the Firestore write itself threw).
 *
 * Files live in filesDir/pending_audio/{signalId}.b64 — one per failed
 * upload. The worker runs ONLY when a network connection exists (WorkManager
 * constraint), re-uploads every queued file, deletes it on success, and asks
 * WorkManager to retry later if anything still fails.
 *
 * Note: for the common "phone simply offline" case the Firestore SDK's own
 * offline persistence already queues + auto-syncs the write — this worker is
 * the belt-and-braces layer for when the write itself threw.
 */
class PendingAudioWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // v1.23.33 (kid ANR batch): no dispatcher hop existed — the Keystore
        // decrypt + Base64 + AES re-encrypt ran on CoroutineWorker's default
        // dispatcher; explicit IO now (the same hop CallRecUploadWorker has
        // always had).
        val app = SignalApp.get(applicationContext)
        val dir = File(applicationContext.filesDir, AmbientAudio.DIR_PENDING_AUDIO)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".b64") }
        if (files.isNullOrEmpty()) return@withContext Result.success()

        var remaining = 0
        for (f in files) {
            val signalId = f.name.removeSuffix(".b64")
            // v1.21.5: queue files are ENCRYPTED at rest (PendingAudioCrypto);
            // entries written by pre-v1.21.5 builds fall back to the legacy
            // plaintext read so an update never strands them.
            // v1.22.13 (audit): a MARKED file whose decrypt fails (lost /
            // rotated Keystore key) is CORRUPT — the old code read the
            // CIPHERTEXT as "plaintext", uploaded garbage to the cloud as
            // the audio payload, and silently lost a real recording. Drop
            // the entry instead; the owner's next recording re-requests.
            // Round 2 fix (callrec handoff): KeyUnavailable (transient
            // Keystore) keeps the file — the re-list-before-success pass
            // (liveaudio#5) sees it remain and yields Result.retry(), so
            // the sealed entry decrypts on a later pass instead of being
            // deleted as garbage.
            var keyless = false
            val base64 = runCatching {
                when (val r = PendingAudioCrypto.readEnvelope(f)) {
                    is PendingAudioCrypto.ReadResult.Decrypted ->
                        r.bytes.toString(Charsets.UTF_8)
                    PendingAudioCrypto.ReadResult.NotEncrypted ->
                        f.readText() // legacy plaintext (pre-v1.21.5)
                    PendingAudioCrypto.ReadResult.Corrupt -> {
                        Log.w(
                            TAG,
                            "queued audio for $signalId failed to decrypt " +
                                "(Keystore key lost?) — dropping, never uploading ciphertext"
                        )
                        null
                    }
                    PendingAudioCrypto.ReadResult.KeyUnavailable -> {
                        keyless = true
                        null
                    }
                }
            }.getOrNull()
            if (keyless) {
                Log.w(TAG, "Keystore busy — keeping queued audio for $signalId")
                continue
            }
            if (base64.isNullOrBlank()) {
                // Corrupt queue entry — drop it rather than retry forever.
                runCatching { f.delete() }
                continue
            }
            // v1.23.33 (audit M-40): a 60 s ceiling per upload — a
            // connected-but-unreachable Firebase network used to suspend
            // doWork INDEFINITELY, and the unique worker jammed the whole
            // queue behind it (the same class of hang H5 fixed for the
            // recording itself). A timeout counts as remaining++.
            val result = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                app.firestoreRepository.updateSignalAudio(signalId, base64)
                // kotlin.Result — CoroutineWorker's inherited
                // ListenableWorker.Result shadowed the bare name here and
                // turned the fallback into failure(Data) [CI compile fix].
            } ?: kotlin.Result.failure<Unit>(Exception("pending audio upload timed out"))
            // v1.23.59 (RT-D): the bridge lane — the same encrypted audio
            // through /api/sig-bridge/write when the direct write fails.
            // The 2026-11-13 class (gRPC channel black-holed on the BD
            // carrier NAT) is exactly when this queue backs up: every
            // retry hit the same dead channel. A NOT_FOUND / DENIED from
            // the bridge means the doc is gone/refuses — treat it like the
            // direct terminal verdicts and drop the entry (the Worker's
            // 404 shape covers "superseded").
            var uploaded = result.isSuccess
            var bridgeFailure: kotlin.Result<Unit>? = null
            if (!uploaded) {
                val viaBridge = kotlinx.coroutines.withTimeoutOrNull(60_000L) {
                    app.firestoreRepository.updateSignalAudioViaBridge(signalId, base64)
                }
                if (viaBridge != null && viaBridge.isSuccess) {
                    uploaded = true
                    Log.i(TAG, "Pending audio uploaded via HTTPS bridge for $signalId")
                } else {
                    // null = the bridge call itself timed out (retryable);
                    // non-null failure = the bridge ANSWERED (inspect it).
                    bridgeFailure = viaBridge
                }
            }
            if (uploaded) {
                runCatching { f.delete() }
                Log.i(TAG, "Pending audio uploaded for $signalId")
            } else {
                // PRIVACY FLOW: the owner's NEXT recording deletes the old
                // signal doc in Firestore. If ours is already deleted
                // (NOT_FOUND), this audio is no longer wanted anywhere —
                // drop the queue entry instead of retrying forever.
                // v1.17.4: PERMISSION_DENIED is terminal too — if the
                // deployed rules stop allowing the write, retrying every
                // backoff cycle forever just burns battery and the queue
                // file stays on disk indefinitely (the audit's "jam").
                val fe = result.exceptionOrNull() as? FirebaseFirestoreException
                var terminal = fe?.code == FirebaseFirestoreException.Code.NOT_FOUND ||
                    fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED
                // v1.23.69 (stability round): the v1.23.59 comment PROMISED
                // bridge terminal verdicts but the code only inspected the
                // DIRECT lane's exception. On the dead-gRPC class this
                // queue exists for, the direct lane TIMES OUT (never
                // NOT_FOUND) while the owner's next recording has already
                // deleted the doc — the bridge's honest 404 shape
                // ("sig-bridge rejected: not_found") was ignored, so the
                // entry retried forever: a 2-minute work cycle at every
                // backoff step, the file never dropped, pure battery burn.
                var goneViaBridge = false
                if (!terminal) {
                    val bm = bridgeFailure?.exceptionOrNull()?.message
                    if (bm != null && bm.contains("sig-bridge rejected") &&
                        bm.contains("not_found")
                    ) {
                        terminal = true
                        goneViaBridge = true
                    }
                    // v1.23.70 (audit #19): the OTHER terminal bridge 4xx
                    // shapes. "forbidden: not a paired kid session" is a
                    // permanent verdict for this payload (the session is
                    // not a kid session — retrying the same token cannot
                    // change it), and "bad_field: ..." is our own
                    // shape-bug class — both used to retry forever (a
                    // 2-minute work cycle at every backoff step, the file
                    // never dropped). 429 rate_limited and 401 stay
                    // retryable — those clear on their own.
                    if (!terminal && bm != null && bm.contains("sig-bridge rejected")) {
                        if (bm.contains("forbidden") || bm.contains("bad_field")) {
                            terminal = true
                        }
                    }
                }
                if (terminal) {
                    runCatching { f.delete() }
                    val gone = fe?.code == FirebaseFirestoreException.Code.NOT_FOUND || goneViaBridge
                    Log.w(
                        TAG,
                        "Signal doc ${if (gone) "gone (superseded)" else "rejects the write (permission)"} — dropping queued audio for $signalId"
                    )
                } else {
                    remaining++
                }
            }
        }
        // Round 2 fix (liveaudio#7): re-list before declaring success. A
        // queue file saved while THIS run was already past its listing used
        // to strand: enqueue saw the run RUNNING -> KEEP, the run finished
        // success() with the new file on disk, and nothing re-armed the
        // worker — the audio sat unuploaded until some LATER failed
        // recording enqueued again. Any file that appeared (or remains)
        // means one more pass.
        val stillPending = runCatching {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".b64") }
        }.getOrNull()
        return@withContext if (remaining == 0 && stillPending.isNullOrEmpty()) {
            Result.success()
        } else {
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "PendingAudioWorker"

        /** Enqueue (or refresh) the retry work. Safe to call repeatedly.
         *
         *  v1.22.14 (audit): KEEP → REPLACE. KEEP meant a work sitting in a
         *  LONG exponential backoff (30 s doubling, hours after a few
         *  failures) kept its stale schedule forever — a freshly saved queue
         *  file (or a process start with the network back) sat unuploaded
         *  until the old backoff finally expired. REPLACE re-arms the worker
         *  immediately; cancelling a mid-flight run is safe: the loop is
         *  idempotent (a write that already landed server-side just gets
         *  re-uploaded byte-identically on the next pass).
         *  v1.23.77 (deep-audit, the CallRecUploadWorker v1.23.70 audit #11
         *  fix ported): but REPLACE ALSO cancels a RUNNING upload
         *  mid-write — AudioService saves a failed upload's queue file and
         *  re-arms while the PREVIOUS recording's upload is still inside
         *  its 60 s-per-file ladder, killing it; the next run re-lists the
         *  queue and re-uploads everything from zero (data-safe, pure
         *  progress + battery waste). The policy is chosen per state now:
         *  KEEP while a run is actually RUNNING (it re-arms itself via
         *  Result.retry anyway), REPLACE otherwise (the v1.22.14 backoff
         *  re-arm survives untouched). The state check rides the app scope
         *  (never the caller's thread). */
        fun enqueue(context: Context) {
            runCatching {
                val wm = WorkManager.getInstance(context)
                val app = SignalApp.get(context)
                app.appScope.launch(Dispatchers.IO) {
                    val running = runCatching {
                        wm.getWorkInfosForUniqueWork(AmbientAudio.WORK_NAME_PENDING_AUDIO)
                            .get(3, java.util.concurrent.TimeUnit.SECONDS)
                    }.getOrNull()
                        ?.any { it.state == WorkInfo.State.RUNNING } == true
                    if (running) {
                        Log.i(TAG, "pending audio upload already RUNNING — KEEP (no mid-upload cancel)")
                    }
                    wm.enqueueUniqueWork(
                        AmbientAudio.WORK_NAME_PENDING_AUDIO,
                        if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
                        OneTimeWorkRequestBuilder<PendingAudioWorker>()
                            .setConstraints(
                                Constraints.Builder()
                                    .setRequiredNetworkType(NetworkType.CONNECTED)
                                    .build()
                            )
                            .setBackoffCriteria(
                                BackoffPolicy.EXPONENTIAL,
                                30_000L, TimeUnit.MILLISECONDS, // 30 s initial backoff
                            )
                            .build(),
                    )
                }
            }
        }
    }
}
