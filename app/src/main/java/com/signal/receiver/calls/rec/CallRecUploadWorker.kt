package com.signal.receiver.calls.rec

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.signal.receiver.SignalApp
import com.signal.receiver.util.Constants
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * v1.23.0 KID SIDE — the durable upload queue for call recordings.
 *
 * THE OWNER'S CONTRACT, implemented literally:
 *   "shob call record korbe, internet pawa matro cloud e pathabe, pathano
 *    hoye gele phone theke delete kore dibe"
 *   (record every call; upload as soon as there is internet; delete from
 *   the phone once it has been sent).
 *
 * Files live in filesDir/callrec ({recId}.amr + encrypted {recId}.meta).
 * Per recording the worker:
 *   1. writes EVERY chunk doc ({recId}__c{seq}, 512 KB raw -> enc3 payload
 *      < 900 KB — safely under Firestore's 1 MB doc limit);
 *   2. ONLY THEN writes the meta doc (its presence is what the owner's
 *      sync keys off, so the owner can never see a half recording);
 *   3. on full success deletes BOTH local files — never before.
 *
 * The worker runs under a NetworkType.CONNECTED constraint (re-armed by
 * WorkManager itself whenever connectivity returns) with exponential
 * backoff; every write is idempotent (set() with deterministic ids), so a
 * mid-recording retry just re-pushes the same bytes.
 */
class CallRecUploadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = SignalApp.get(applicationContext)

        // Dead-weight sweep first: audio orphaned by a mid-call process
        // death (no meta was ever written).
        CallRecStore.sweepOrphans(applicationContext)

        val entries = CallRecStore.pendingEntries(applicationContext)
        if (entries.isEmpty()) return@withContext Result.success()

        var remaining = 0
        for ((entry, file) in entries) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                // Empty/gone audio — drop the pair, never block the queue.
                runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                continue
            }
            if (entry.silent && bytes.size < 2048) {
                // Under a second of digital silence — not worth a single
                // write. Dropped locally, honestly.
                runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                continue
            }

            // Chunk plan: ceil(bytes / CHUNK), capped by the safety max
            // (the 2 h recorder cap makes hitting it impossible in
            // practice; the cap exists so a corrupted giant file can
            // never loop the worker forever).
            val needed = ((bytes.size + Constants.CALLREC_CHUNK_BYTES - 1) /
                Constants.CALLREC_CHUNK_BYTES)
            // v1.23.33 (audit M-45): the cap no longer truncates SILENTLY.
            // The old code uploaded the first N chunks but wrote the FULL
            // byte count into the meta — the owner's byte-verify (new in
            // this build) then never matched and the recording stuck in the
            // cloud forever. When the cap bites, the meta now carries
            // exactly what was sent: the recording plays, only shorter,
            // and the log says so.
            val capBitten = needed > Constants.CALLREC_MAX_CHUNKS
            if (capBitten) {
                Log.w(
                    TAG,
                    "recording ${entry.recId} exceeds the chunk cap " +
                        "(${bytes.size} B) — uploading the first " +
                        "${Constants.CALLREC_MAX_CHUNKS} chunk(s) honestly"
                )
            }
            val chunks = needed.coerceAtMost(Constants.CALLREC_MAX_CHUNKS)
            val sentBytes = if (capBitten) {
                chunks * Constants.CALLREC_CHUNK_BYTES
            } else {
                bytes.size
            }

            var failed = false
            for (seq in 0 until chunks) {
                val from = seq * Constants.CALLREC_CHUNK_BYTES
                val to = minOf(from + Constants.CALLREC_CHUNK_BYTES, bytes.size)
                val payload = PayloadCrypto.encryptToPayload(bytes.copyOfRange(from, to))
                val written = withTimeoutOrNull(60_000L) {
                    app.firestoreRepository.writeCallRecChunk(entry.recId, seq, payload)
                }
                if (written == null || written.isFailure) {
                    failed = true
                    break
                }
            }

            if (failed) {
                remaining++
                Log.w(TAG, "chunk upload failed for ${entry.recId} — will retry")
                continue
            }

            // Meta LAST: the owner only ever lists metas, so a visible meta
            // implies a complete recording in the cloud.
            val meta = com.signal.receiver.firebase.FirestoreRepository.CallRecMeta(
                recId = entry.recId,
                did = "", // stamped with the writer's real deviceId inside
                callAt = entry.startedAt,
                number = entry.number,
                name = entry.name,
                dir = entry.dir,
                durSec = entry.durSec,
                bytes = sentBytes.toLong(),
                chunkCount = chunks,
                format = entry.format,
                silent = entry.silent,
                src = entry.src,
                createdAt = System.currentTimeMillis(),
            )
            val metaWritten = withTimeoutOrNull(60_000L) {
                app.firestoreRepository.createCallRecMeta(meta)
            }
            if (metaWritten != null && metaWritten.isSuccess) {
                // SENT — the local copy goes, exactly per the owner's spec.
                CallRecStore.remove(applicationContext, entry.recId)
                Log.i(TAG, "recording ${entry.recId} uploaded ($chunks chunk(s)) — local copy deleted")
            } else {
                remaining++
                Log.w(TAG, "meta upload failed for ${entry.recId} — will retry (chunks are idempotent)")
            }
        }
        return@withContext if (remaining == 0) Result.success() else Result.retry()
    }

    companion object {
        private const val TAG = "CallRecUploadWorker"

        /** Enqueue/refresh. Safe to call repeatedly (REPLACE re-arms an
         *  old long-backoff schedule the same way PendingAudioWorker's
         *  v1.22.14 fix does; a mid-flight run is idempotent). */
        fun enqueue(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    Constants.WORK_NAME_CALLREC_UPLOAD,
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<CallRecUploadWorker>()
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build()
                        )
                        .setBackoffCriteria(
                            BackoffPolicy.EXPONENTIAL,
                            30_000L, java.util.concurrent.TimeUnit.MILLISECONDS,
                        )
                        .build(),
                )
            }
        }
    }
}
