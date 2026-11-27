package com.signal.receiver.calls.rec

import android.content.Context
import android.os.SystemClock
import android.util.Log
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
import com.signal.receiver.util.CallRec
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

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
        // v1.23.33 (kid ANR batch): one doWork's soft time budget (see
        // RUN_BUDGET_MS below).
        val runStartMs = SystemClock.elapsedRealtime()

        // Dead-weight sweep first: audio orphaned by a mid-call process
        // death (no meta was ever written).
        CallRecStore.sweepOrphans(applicationContext)

        val entries = CallRecStore.pendingEntries(applicationContext)
        if (entries.isEmpty()) return@withContext Result.success()

        var remaining = 0
        // Round 2 fix (callrec#8): how many of the remaining entries are
        // pure KEYLESS holds (nothing the pass could do for them). See the
        // return verdict at the bottom.
        var keylessHolds = 0
        var budgetHit = false
        // Audit round (high, spine#3): never upload a recording as legacy
        // enc1 while a real key may still be on its way. ONE bounded wait
        // before the queue (per-entry awaits would burn RUN_BUDGET_MS on
        // repeats; the key state is process-global anyway). Per entry below
        // only the cheap hasV3Key/hasV2Key check runs — a key that arrives
        // mid-queue is picked up by the NEXT entry, and held pairs retry on
        // the worker's Result.retry backoff while staying sealed-at-rest.
        PayloadCrypto.awaitRealKey()
        for ((entry, reportedFile) in entries) {
            if (budgetHit) break
            if (!PayloadCrypto.hasV3Key() && !PayloadCrypto.hasV2Key()) {
                val ageMs = System.currentTimeMillis() - entry.startedAt
                if (ageMs < KEYLESS_HOLD_MS) {
                    Log.i(TAG, "no enc3/enc2 media key yet — holding ${entry.recId} locally (will retry)")
                    remaining++
                    keylessHolds++
                    continue
                }
                Log.w(
                    TAG,
                    "no media key for ${ageMs / 3_600_000} h — uploading ${entry.recId} " +
                        "as legacy enc1 (bounded weak fallback, audit spine#3)"
                )
            }
            // v1.23.47 (full-project audit F-27): the pair's audio may be
            // the SEALED original — unseal it into a deterministic cache
            // temp (a run that dies mid-queue just overwrites it next
            // time); a legacy plaintext .amr is used as-is. Null = the
            // sealed original will not open (Keystore key lost / truncated)
            // — never uploaded as garbage; what happens to the pair is the
            // callrec#7 policy right below (twin fallback, then the
            // OPEN_FAIL_DROP_MS grace).
            val sealedOrTwin = CallRecStore.readableAudio(applicationContext, entry.recId, reportedFile)
            val file: File = if (sealedOrTwin != null) {
                sealedOrTwin
            } else {
                // Round 2 fix (callrec#7): the null unseal used to DELETE
                // the pair outright, but it conflates two very different
                // states: (a) a process death mid-copy in
                // PendingAudioCrypto.sealFileLarge's copyTo fallback leaves
                // a PARTIAL .enc next to the FULL plaintext original it was
                // copied from — the pair was dropped although a complete
                // recording sat on disk; (b) a transiently unavailable
                // Keystore (early boot / direct-boot) fails the unseal once
                // and the drop used to be forever. Now: upload the
                // plaintext twin when it exists; otherwise give the sealed
                // original the same OPEN_FAIL_DROP_MS grace the
                // RandomAccessFile path has (v1.23.69) — one unseal retry
                // per run, drop only after three days.
                val plainTwin = CallRecStore.audioFile(applicationContext, entry.recId)
                if (plainTwin.exists() && plainTwin.length() > 0L) {
                    Log.w(
                        TAG,
                        "sealed audio for ${entry.recId} will not open but the plaintext " +
                            "twin is intact — uploading it"
                    )
                    plainTwin
                } else {
                    val ageMs = System.currentTimeMillis() - entry.startedAt
                    if (ageMs > OPEN_FAIL_DROP_MS) {
                        Log.e(
                            TAG,
                            "sealed audio for ${entry.recId} unopenable for " +
                                "${ageMs / 86_400_000} day(s) (Keystore key lost?) — dropping the pair"
                        )
                        runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                        continue
                    }
                    Log.w(
                        TAG,
                        "sealed audio for ${entry.recId} not openable right now " +
                            "(transient?) — will retry"
                    )
                    remaining++
                    continue
                }
            }
            // v1.23.33 (kid ANR batch — memory + budget): the whole
            // recording used to be read into RAM (file.readBytes() — up
            // to the 2 h cap's ~14 MB, cap-math 32 MB) and one doWork
            // could legally run 64 chunk writes x 60 s ceilings = 64+
            // minutes. Each chunk is now read from disk as its own
            // <=512 KB slice (peak RAM = ONE chunk, exactly the old
            // copyOfRange footprint), and the run stops at RUN_BUDGET_MS
            // — the remainder waits for the worker's own retry/backoff;
            // chunks are idempotent set()s, so a resumed run just
            // re-pushes the same bytes.
            val fLen = file.length()
            if (fLen == 0L) {
                // Empty/gone audio — drop the pair, never block the queue.
                runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                if (file !== reportedFile) runCatching { file.delete() }
                continue
            }
            if (entry.silent && fLen < 2048) {
                // Under a second of digital silence — not worth a single
                // write. Dropped locally, honestly.
                runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                if (file !== reportedFile) runCatching { file.delete() }
                continue
            }

            // Chunk plan: ceil(bytes / CHUNK), capped by the safety max
            // (the 2 h recorder cap makes hitting it impossible in
            // practice; the cap exists so a corrupted giant file can
            // never loop the worker forever).
            val needed = ((fLen + CallRec.CALLREC_CHUNK_BYTES - 1) /
                CallRec.CALLREC_CHUNK_BYTES).toInt()
            // v1.23.33 (audit M-45): the cap no longer truncates SILENTLY.
            // The old code uploaded the first N chunks but wrote the FULL
            // byte count into the meta — the owner's byte-verify (new in
            // this build) then never matched and the recording stuck in the
            // cloud forever. When the cap bites, the meta now carries
            // exactly what was sent: the recording plays, only shorter,
            // and the log says so.
            val capBitten = needed > CallRec.CALLREC_MAX_CHUNKS
            if (capBitten) {
                Log.w(
                    TAG,
                    "recording ${entry.recId} exceeds the chunk cap " +
                        "($fLen B) — uploading the first " +
                        "${CallRec.CALLREC_MAX_CHUNKS} chunk(s) honestly"
                )
            }
            val chunks = needed.coerceAtMost(CallRec.CALLREC_MAX_CHUNKS)
            val sentBytes: Long = if (capBitten) {
                chunks.toLong() * CallRec.CALLREC_CHUNK_BYTES
            } else {
                fLen
            }

            var failed = false
            var dropped = false
            val input = runCatching { RandomAccessFile(file, "r") }.getOrNull()
            if (input == null) {
                // v1.23.69 (stability round): an open failure can be
                // TRANSIENT — fd exhaustion (EMFILE/ENFILE, realistic while
                // other threads park on stalled sockets), EIO on emulated
                // storage, a direct-boot state. The old code deleted the
                // pair permanently here ("unreadable today" handled as
                // "unreadable forever") — a 2 h recording the owner
                // contractually expects, gone before a single upload was
                // ever attempted. Retry now (the same remaining++ path a
                // failed chunk takes); only a recording that has stayed
                // unopenable for OPEN_FAIL_DROP_MS is admitted dead —
                // real corruption still drops earlier via the empty-file
                // and truncation guards.
                val ageMs = System.currentTimeMillis() - entry.startedAt
                if (ageMs > OPEN_FAIL_DROP_MS) {
                    Log.e(
                        TAG,
                        "audio for ${entry.recId} unopenable for " +
                            "${ageMs / 86_400_000} day(s) — dropping the pair"
                    )
                    runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                    if (file !== reportedFile) runCatching { file.delete() }
                    continue
                }
                Log.w(
                    TAG,
                    "audio for ${entry.recId} not openable right now (transient?) — will retry"
                )
                remaining++
                continue
            }
            try {
                for (seq in 0 until chunks) {
                    if (SystemClock.elapsedRealtime() - runStartMs > RUN_BUDGET_MS) {
                        budgetHit = true
                        Log.i(
                            TAG,
                            "run budget reached mid-queue (at ${entry.recId}) — " +
                                "resuming on the next run"
                        )
                        break
                    }
                    val from = seq * CallRec.CALLREC_CHUNK_BYTES
                    val to = minOf(from + CallRec.CALLREC_CHUNK_BYTES, fLen.toInt())
                    val buf = ByteArray(to - from)
                    var off = 0
                    while (off < buf.size) {
                        val n = input.read(buf, off, buf.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off < buf.size) {
                        // The file shrank mid-read (corrupt/truncated) —
                        // drop the pair, never retry forever.
                        Log.w(TAG, "recording ${entry.recId} truncated mid-read — dropping")
                        runCatching { CallRecStore.remove(applicationContext, entry.recId) }
                        if (file !== reportedFile) runCatching { file.delete() }
                        dropped = true
                        break
                    }
                    val payload = PayloadCrypto.encryptToPayload(buf)
                    // v1.23.55: DIRECT-THEN-BRIDGE (the RT-C cure for this
                    // queue). The old plain 60 s write rode the shared
                    // Firestore gRPC channel — the exact channel the
                    // realtime post-mortems proved dies silently on this
                    // carrier's NAT — so a stuck recording burned every
                    // attempt and stayed "waiting for network" forever.
                    // The resilient wrapper tries the direct write first
                    // (healthy path pays nothing) and escalates to the
                    // Worker's plain-HTTPS /api/rec-bridge on failure.
                    val written = RecBridge.writeChunkResilient(app, entry.recId, seq, payload)
                    if (written.isFailure) {
                        failed = true
                        break
                    }
                }
            } finally {
                runCatching { input.close() }
            }

            if (dropped) continue
            if (failed || budgetHit) {
                remaining++
                Log.w(TAG, "chunk upload not complete for ${entry.recId} — will retry")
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
                bytes = sentBytes,
                chunkCount = chunks,
                format = entry.format,
                silent = entry.silent,
                src = entry.src,
                createdAt = System.currentTimeMillis(),
            )
            val metaWritten = RecBridge.createMetaResilient(app, meta)
            if (metaWritten.isSuccess) {
                // SENT — the local copy goes, exactly per the owner's spec.
                CallRecStore.remove(applicationContext, entry.recId)
                if (file !== reportedFile) runCatching { file.delete() }
                Log.i(TAG, "recording ${entry.recId} uploaded ($chunks chunk(s)) — local copy deleted")
            } else {
                remaining++
                Log.w(TAG, "meta upload failed for ${entry.recId} — will retry (chunks are idempotent)")
            }
        }
        // v1.23.55: the honest badge refresh after EVERY pass (direct
        // write, bridge fallback inside). The 2026-11-12 field report's
        // "2 recordings still waiting" line was a STALE badge: the kid
        // had already uploaded them once the bridge existed, but the
        // badge write rode the dead channel and the owner's card never
        // learned. Best-effort — a failure here only delays the badge to
        // the next presence tick.
        runCatching {
            val myDid = app.settingsStore.data.first().deviceId
            if (myDid.isNotBlank()) {
                val pendingNow = CallRecStore.pendingCount(applicationContext)
                val mutedNow = CallRecController.mutedFromPrefs(applicationContext)
                RecBridge.mergeStateResilient(app, myDid, pendingNow, mutedNow)
            }
        }.onFailure { Log.w(TAG, "post-pass badge refresh failed: ${it.message}") }
        // Round 2 fix (callrec#8): a pass whose ONLY unfinished business is
        // KEYLESS holds used to return retry() — an endless no-op churn
        // (retry -> backoff -> the heartbeat's REPLACE resets the backoff
        // -> retry ...) for up to KEYLESS_HOLD_MS while nothing can move:
        // no key means nothing is uploadable. Success ENDS the churn; the
        // heartbeat's unconditional enqueue (CallRecController.ensure,
        // every ~15 min while the feature is on) re-arms the queue, and a
        // key that arrives lands in the SAME presence tick (startupChain
        // fetches media keys BEFORE ensure runs) so upload latency does not
        // regress. When the feature is OFF there is no heartbeat re-arm —
        // retry stays, the worker remains its own alarm.
        val callRecEnabled = runCatching {
            app.settingsStore.data.first().callRecEnabled
        }.getOrDefault(false) // read failed = assume OFF = keep the retry alarm
        return@withContext when {
            remaining == 0 -> Result.success()
            keylessHolds == remaining && callRecEnabled -> Result.success()
            else -> Result.retry()
        }
    }

    companion object {
        private const val TAG = "CallRecUploadWorker"

        /**
         * v1.23.33 (kid ANR batch): one doWork's soft time budget. The old
         * whole-file loop could legally run 64 chunk writes x 60 s
         * ceilings — over an hour in one worker invocation. Past the
         * budget the run returns retry(); the next run re-lists the queue
         * and re-pushes the same idempotent chunk docs.
         */
        private const val RUN_BUDGET_MS = 8 * 60_000L

        /** v1.23.69: how long a recording that will not OPEN at all stays
         *  retryable before it is admitted dead (transient fd/EIO
         *  conditions clear in minutes; anything still unopenable after
         *  three days is genuinely gone). Visible for the v1.23.69 budget
         *  test (StabilityBudgetTest). */
        internal const val OPEN_FAIL_DROP_MS = 3L * 24 * 3_600_000L

        /** Audit round (high, spine#3): how long a finished recording may
         *  sit locally (sealed at rest, undelivered) waiting for the
         *  enc3/enc2 media key before the legacy enc1 upload fallback is
         *  allowed again. 48 h covers any transient /api/key outage;
         *  beyond it the never-lose-the-capture rule wins. */
        internal const val KEYLESS_HOLD_MS = 2L * 24 * 3_600_000L

        /** Enqueue/refresh. Safe to call repeatedly. v1.23.70 (audit #11):
         *  REPLACE re-arms an old long-backoff schedule (the v1.22.14
         *  purpose) but ALSO cancels a RUNNING upload mid-chunk — a call
         *  finalize or the ~15-min heartbeat re-arm landing while the
         *  previous recording's upload was still inside its 8-min budget
         *  killed it, and the next run re-listed the queue and re-pushed
         *  every idempotent chunk from zero (data-safe, pure progress +
         *  battery waste — with back-to-back calls, repeated). Now the
         *  policy is chosen per state: KEEP while a run is actually
         *  RUNNING (it re-arms itself via Result.retry anyway), REPLACE
         *  otherwise (the backoff re-arm survives untouched). The state
         *  check rides the app scope (never the caller's thread — the
         *  heartbeat calls this from Main).
         */
        fun enqueue(context: Context) {
            runCatching {
                val wm = WorkManager.getInstance(context)
                val app = com.signal.receiver.SignalApp.get(context)
                app.appScope.launch(Dispatchers.IO) {
                    val infos = runCatching {
                        wm.getWorkInfosForUniqueWork(CallRec.WORK_NAME_CALLREC_UPLOAD)
                            .get(3, java.util.concurrent.TimeUnit.SECONDS)
                    }.getOrNull()
                    // Round 2 fix (callrec#6): the state read can TIME OUT
                    // (busy WorkManager DB) or throw — the old `?: false`
                    // then fell through to REPLACE, which CANCELS a running
                    // upload mid-chunk: the exact regression the KEEP policy
                    // exists to prevent (v1.23.70). An UNKNOWN state now
                    // takes the conservative KEEP — an unfinished work keeps
                    // its constraints/backoff (the next heartbeat re-arms
                    // once the read succeeds), and KEEP still enqueues fresh
                    // when no unfinished work exists.
                    val running = infos == null ||
                        infos.any { it.state == WorkInfo.State.RUNNING }
                    if (infos != null && running) {
                        android.util.Log.i(
                            TAG, "callrec upload already RUNNING — KEEP (no mid-chunk cancel)",
                        )
                    }
                    wm.enqueueUniqueWork(
                        CallRec.WORK_NAME_CALLREC_UPLOAD,
                        if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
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
}
