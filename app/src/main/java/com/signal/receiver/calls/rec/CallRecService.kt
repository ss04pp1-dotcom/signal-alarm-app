package com.signal.receiver.calls.rec

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import android.provider.CallLog
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.CallRec
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * v1.23.0 KID SIDE — the call-recording foreground service.
 *
 * [CallRecController] starts it the moment the telephony stack reports
 * OFFHOOK and stops it at IDLE; everything between is one MediaRecorder
 * session writing AMR-WB into the pending store. On finalize the service
 * matches the system CallLog entry for the real number / direction /
 * duration, writes the encrypted meta, and hands the upload to the
 * WorkManager queue — from that moment the phone deletes nothing until
 * Firestore has acked every chunk (see [CallRecUploadWorker]).
 *
 * STEALTH / NOTIFICATION TRADE-OFF (documented in docs/LIMITATIONS.md):
 * a long-running recording needs a foreground service on every Android
 * version, and on Android 8-12 the system ALWAYS displays its
 * notification. The kid build never holds POST_NOTIFICATIONS, so on 13+
 * the shade stays dark; on the actual kid phone (Android 10) the entry is
 * a single quiet low-importance line carrying the DECOY app name — the
 * same exposure the ambient-audio capture has always had, never naming
 * calls or recording.
 *
 * ROM HONESTY: most ROMs restrict third-party call audio; the recorder
 * samples maxAmplitude for the whole call and flags digital silence in
 * the meta (the owner sees an honest "empty" badge), rotating the audio
 * source for the next call until one carries audio.
 *
 * v1.23.11 IN-CALL RESCUE (owner request: "ek call rec-e fail korle onno
 * method e try korbe"): the rotation no longer waits for the NEXT call.
 * When the current source stays digitally silent past
 * CALLREC_RESCUE_GRACE_MS (8 s), the recorder switches to the next chain
 * source MID-CALL — stop, re-arm, keep recording the SAME call — each
 * source at most once per call. A ROM-muted VOICE_COMMUNICATION now costs
 * the first ~8 s of the call instead of the whole call. The winning
 * attempt's file is promoted onto the {recId}.amr name the upload pairing
 * expects, and its source is pinned exactly like any working source.
 */
class CallRecService : LifecycleService() {

    @Volatile private var recorder: MediaRecorder? = null
    private val recorderLock = Any()

    @Volatile private var isRecording = false
    @Volatile private var currentRecId: String? = null
    @Volatile private var currentStartedAt = 0L

    /** Audit round (high, callrec#12): the CURRENT call's ring-start stamp
     *  (0 = none seen). See [EXTRA_RING_STARTED_AT]. */
    @Volatile private var currentRingStartedAt = 0L
    @Volatile private var currentSource = CallRecSources.CHAIN.first()
    @Volatile private var maxAmplitude = 0
    @Volatile private var tempFile: File? = null

    // v1.23.32 (audit H-13): the recId whose finalizeEntry already ran.
    // The stop-vs-start race can drive BOTH paths into finalize for one
    // call — exactly one meta entry may ever exist per recId.
    @Volatile private var finalizedForRecId: String? = null

    /**
     * v1.23.77 (deep-audit finalize window): a finalize launch is running
     * RIGHT NOW. The finalize deliberately stays on lifecycleScope (moving
     * it to appScope would outlive the service and widen the blast radius —
     * the guard alone closes the data-loss window), which onDestroy
     * CANCELS: a hang-up (or any second ACTION_STOP) landing during the
     * seconds-long finalize used to take stopRecordingAndFinalize's early
     * path (!isRecording -> stopSelf()), tear the service down mid-
     * meta-write, and the orphan sweep then deleted the recording whose
     * meta never landed. AtomicBoolean (not @Volatile Boolean): set from
     * the IO finalize coroutine, read from Main.
     */
    private val finalizeInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // v1.23.11 IN-CALL RESCUE state: when the current attempt went live,
    // and how many source switches remain for THIS call (each chain entry
    // at most once). maxAmplitude is per-ATTEMPT since this release — it
    // resets on every switch, so the finalize-time silent flag describes
    // the file actually shipped (the last attempt), not a mix.
    @Volatile private var attemptStartedAt = 0L
    @Volatile private var rotationsLeft = 0

    // Round 2 fix (callrec#4): acquire/release cross threads (IO start
    // coroutine vs Main onDestroy), and the re-acquire swap below must not
    // interleave with a concurrent release.
    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var samplerJob: Job? = null
    private var recordJob: Job? = null

    companion object {
        private const val TAG = "CallRecService"
        const val ACTION_START = "com.signal.receiver.action.CALLREC_START"
        const val ACTION_STOP = "com.signal.receiver.action.CALLREC_STOP"
        const val EXTRA_REC_ID = "extra.callrec.rec_id"
        const val EXTRA_STARTED_AT = "extra.callrec.started_at"

        /** Audit round (high, callrec#12): when the call's RING started
         *  (0 = none seen). AOSP stamps INCOMING CallLog rows' DATE at
         *  ring start, not at answer — the finalize query's window reaches
         *  back to this stamp so a >3 s ring no longer hides the row. */
        const val EXTRA_RING_STARTED_AT = "extra.callrec.ring_started_at"
        // v1.23.33 (audit L-54): 2007 — it shared 2006 with FileService, and
        // whichever service started second REPLACED the other's foreground
        // notification (the OS keys the notification slot by id).
        const val NOTIF_ID = 2007

        /** v1.23.33 (audit M-44): the LIVE service instance (LocationService's
         *  pattern) — lets CallRecController stop a recording with a direct
         *  in-process call that background-restriction cannot refuse. */
        @Volatile
        var instance: CallRecService? = null
            private set
    }

    override fun onCreate() {
        instance = this

        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!AppMode.KID) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START -> {
                val recId = intent.getStringExtra(EXTRA_REC_ID) ?: return START_NOT_STICKY
                val startedAt = intent.getLongExtra(EXTRA_STARTED_AT, System.currentTimeMillis())
                val ringStartedAt = intent.getLongExtra(EXTRA_RING_STARTED_AT, 0L)
                if (isRecording) return START_NOT_STICKY // already on this call
                // v1.23.57 (full audit K-3): satisfy the startForegroundService
                // contract SYNCHRONOUSLY, like FileService/LocationService —
                // the old path entered foreground only inside the IO
                // coroutine, and a congested dispatcher could blow the 5 s
                // window (ForegroundServiceDidNotStartInTime crashes the
                // process) before the recorder even armed.
                val enteredFgs = ForegroundGate.enter(
                    this, NOTIF_ID, buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
                )
                isRecording = true
                recordJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        startRecording(recId, startedAt, ringStartedAt, enteredFgs)
                    } catch (t: Throwable) {
                        // v1.23.57 (full audit K-2): caller cancellation
                        // PROPAGATES — a STOP landing while startRecording
                        // was still suspended used to resume inside this
                        // catch, run finalizeEntry(silent=true) and persist a
                        // FALSE "ROM muted the mic" badge (the FileService
                        // v1.22.23 fix; this service was missed).
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        Log.e(TAG, "recording $recId died: ${t.message}")
                        finalizeEntry(
                            recId, startedAt, elapsedMs = 0L, silent = true,
                            audioFile = tempFile,
                            ringStartedAt = ringStartedAt,
                        )
                        stopSelf()
                    }
                }
            }
            ACTION_STOP -> {
                stopRecordingAndFinalize()
            }
            else -> {
                // Restarted by the system with a null intent — nothing can be
                // recovered (the recId is gone); just satisfy the FGS
                // contract and go. The orphan sweep cleans any partial file.
                ForegroundGate.enter(
                    this, NOTIF_ID, buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
                )
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- start

    private suspend fun startRecording(
        recId: String,
        startedAt: Long,
        ringStartedAt: Long,
        enteredFgs: Boolean,
    ) {
        if (!hasMicPermission()) {
            Log.w(TAG, "RECORD_AUDIO revoked — call $recId not recorded")
            isRecording = false
            stopSelf()
            return
        }

        // FGS first: on Android 12+ a background start throws (recorded
        // anyway via the plain-service fallback — it may be killed early,
        // a partial recording beats none); on the kid phone (Android 10)
        // this always succeeds. ForegroundGate's dataSync fallback keeps
        // the startForegroundService() contract satisfied on any refusal.
        // (v1.23.57, full audit K-3: the gate itself now runs in
        // onStartCommand; this is only the verdict.)
        if (!enteredFgs) {
            // v1.23.12 (audit 11): the fixed contract — false means BOTH the
            // typed AND the dataSync entry failed, the service never became
            // foreground, and recording on would crash within the 5 s FGS
            // window. Drop this call honestly instead (the next call retries
            // the whole chain from scratch).
            Log.e(TAG, "startForeground failed on both types — call $recId not recorded")
            isRecording = false
            stopSelf()
            return
        }

        acquireWakeLock()
        // v1.23.70 (audit #11 — call-waiting): the shared call state is
        // installed under the SAME lock the finalize tail uses to clear
        // it — see the tail comment in [finalizeEntry]. A second call
        // (call waiting / instant redial) taking the service over while
        // call A's finalize is still in its multi-second CallLog retries
        // must atomically replace the pair, and A's finalize must then
        // recognize the state is no longer A's and leave it alone.
        synchronized(recorderLock) {
            currentRecId = recId
            currentStartedAt = startedAt
            // Audit round (high, callrec#12): same atomic install as the
            // pair above — a call-waiting takeover replaces the ring stamp
            // together with the recId/startedAt pair it belongs to.
            currentRingStartedAt = ringStartedAt
        }
        currentSource = CallRecSources.next(
            runCatching {
                SignalApp.get(this).settingsStore.data.first().callRecSource
            }.getOrNull() ?: ""
        )

        // v1.23.12 (audit 6): START-FAILURE CHAIN RETRY. The v1.23.11
        // in-call rescue only watched a recorder that was ALREADY LIVE (a
        // silent source mid-call) — a source whose prepare()/start() THREW
        // (ROM refuses VOICE_CALL outright, mic routing hiccup) ended the
        // whole recording before the sampler ever ran, even though the next
        // chain source would have worked. The start path now walks the same
        // VOICE_COMMUNICATION -> MIC -> VOICE_RECOGNITION -> VOICE_CALL
        // chain, each source at most once per call: attempt 1 writes the
        // normal {recId}.amr, later attempts the {recId}.pN.amr scratch
        // names the v1.23.11 promote/orphan-sweep machinery already owns.
        var file = CallRecStore.createAudioFile(this, recId)
        var attemptsUsed = 0
        var started = false
        while (!started) {
            val src = currentSource
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            try {
                r.setAudioSource(CallRecSources.audioSourceConst(src))
                r.setOutputFormat(MediaRecorder.OutputFormat.AMR_WB)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_WB)
                r.setOutputFile(file.absolutePath)
                r.prepare()
                r.start()
                recorder = r
                started = true
                Log.i(
                    TAG,
                    "recording call $recId (source=$src, chain attempt ${attemptsUsed + 1}/" +
                        "${CallRecSources.CHAIN.size})"
                )
            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "recorder start failed (source=$src, attempt ${attemptsUsed + 1}): ${e.message}"
                )
                runCatching { r.release() }
                runCatching { file.delete() }
                attemptsUsed++
                if (attemptsUsed >= CallRecSources.CHAIN.size) break
                currentSource = CallRecSources.rotate(src)
                file = CallRecStore.rescueAudioFile(this, recId, attemptsUsed)
            }
        }
        // v1.23.70 (audit #11): same lock discipline as the recId install
        // above — the finalize tail clears this pair atomically with it.
        synchronized(recorderLock) { tempFile = file }
        attemptStartedAt = System.currentTimeMillis()
        maxAmplitude = 0
        // The in-call silence rescue gets whatever sources the start chain
        // did NOT burn (each chain entry still at most once per call).
        rotationsLeft = (CallRecSources.CHAIN.size - 1 - attemptsUsed).coerceAtLeast(0)
        if (!started) {
            // Every chain source refused to start — the honest empty drop
            // (no meta entry; the owner sees nothing for an unrecordable
            // call, same as a sub-1-second call today).
            Log.e(TAG, "all ${CallRecSources.CHAIN.size} sources failed to start — call $recId dropped")
            isRecording = false
            finalizeEntry(recId, startedAt, elapsedMs = 0L, silent = true, ringStartedAt = ringStartedAt)
            stopSelf()
            return
        }

        // v1.23.32 (audit H-13): reconcile a STOP that landed while this
        // coroutine was inside the NON-SUSPENDING MediaRecorder setup loop
        // above. stopRecordingAndFinalize() ran on the main thread back
        // then, saw recorder==null and finalized "nothing" — but a
        // cancellation can never interrupt this loop (no suspension
        // points), so the recorder that went live a moment later would
        // hold the mic open FOREVER with nobody left to stop it. Close it
        // here, honestly, and finalize the sliver that was captured.
        if (!isRecording) {
            val late = synchronized(recorderLock) {
                val cur = recorder
                recorder = null
                cur
            }
            if (late != null) {
                var clean = true
                try {
                    late.stop()
                } catch (e: Exception) {
                    clean = false
                    Log.e(TAG, "late recorder stop failed: ${e.message}")
                }
                runCatching { late.release() }
                Log.i(TAG, "STOP raced the recorder setup for $recId — late recorder closed")
                // Round 2 fix (callrec#3): the captured sliver used to be
                // ORPHANED, not finalized — the inline finalizeEntry call
                // ran inside the CANCELLED recordJob (the stop path had
                // already cancel()ed it, so the first suspension point —
                // the CallLog retry delay — aborted the meta write), and
                // audioFile defaulted to null so even an uninterrupted
                // run promoted nothing; the file waited for the orphan
                // sweep. Mirror the stop path: guarded launch on a FRESH
                // lifecycle coroutine with the file snapshot passed in;
                // the launch's tail owns the wakelock/stopSelf teardown.
                // The snapshot rides recorderLock: the stop path's finalize
                // tail clears tempFile under the same lock.
                val lateFile = synchronized(recorderLock) { tempFile }
                lifecycleScope.launch(Dispatchers.IO) {
                    finalizeInFlight.set(true)
                    try {
                        finalizeEntry(
                            recId, startedAt,
                            elapsedMs = System.currentTimeMillis() - startedAt,
                            silent = maxAmplitude < CallRec.CALLREC_SILENT_AMPLITUDE,
                            stoppedCleanly = clean,
                            audioFile = lateFile,
                            ringStartedAt = ringStartedAt,
                        )
                        if (!isRecording) {
                            releaseWakeLock()
                            stopSelf()
                        }
                    } finally {
                        finalizeInFlight.set(false)
                    }
                }
                return
            }
            // late == null: the stop path already took the recorder and
            // finalized this call — the once-per-recId guard inside
            // finalizeEntry makes any duplicate a no-op anyway.
            tempFile = null
            releaseWakeLock()
            stopSelf()
            return
        }

        // Amplitude sampler + duration cap + IN-CALL RESCUE. Runs on IO;
        // every iteration is guarded — a sampler crash must never kill a
        // live recording.
        samplerJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && isRecording) {
                delay(CallRec.CALLREC_AMPLITUDE_POLL_MS)
                val cur = recorder ?: break
                runCatching {
                    val a = cur.maxAmplitude
                    if (a > maxAmplitude) maxAmplitude = a
                }
                val elapsed = System.currentTimeMillis() - currentStartedAt
                if (elapsed >= CallRec.CALLREC_MAX_DURATION_SEC * 1000L) {
                    Log.i(TAG, "recording $recId hit the ${CallRec.CALLREC_MAX_DURATION_SEC / 3600} h safety cap")
                    stopRecordingAndFinalize()
                    break
                }
                // v1.23.11 IN-CALL RESCUE: this attempt has produced nothing
                // above the silence floor for a full grace window — the
                // ROM is muting THIS source. Switch to the next chain
                // source right now, inside the same call (each source at
                // most once). A switch failure ends the recording via the
                // normal finalize with the previous (closed) partial —
                // the honest-silent badge, never a silent drop.
                if (rotationsLeft > 0 &&
                    maxAmplitude < CallRec.CALLREC_SILENT_AMPLITUDE &&
                    System.currentTimeMillis() - attemptStartedAt >=
                        CallRec.CALLREC_RESCUE_GRACE_MS
                ) {
                    if (!rotateSourceInCall()) {
                        stopRecordingAndFinalize()
                        break
                    }
                }
            }
        }
    }

    /**
     * v1.23.11 IN-CALL SOURCE RESCUE — swap the audio source on a LIVE
     * call. Runs inside the sampler coroutine (IO) under [recorderLock],
     * so a concurrent stopRecordingAndFinalize either lands BEFORE the
     * swap (this sees isRecording=false and no-ops) or AFTER it (it then
     * finalizes the NEW attempt's file and source — both updated under
     * the same lock). The replacement writes a SCRATCH name
     * ({recId}.pN.amr) because the recorder keeps its output open — the
     * closed silent partial is deleted only after the new recorder is
     * live, and finalize promotes the winner onto {recId}.amr.
     *
     * Returns true when the call keeps recording (swap done or nothing
     * to do); false when the replacement could not start — the caller
     * finalizes with the previous closed partial instead.
     */
    private fun rotateSourceInCall(): Boolean {
        val recId = currentRecId ?: return false
        val next = CallRecSources.rotate(currentSource)
        var switched = false
        synchronized(recorderLock) {
            if (!isRecording) return true // call ended mid-check — nothing to do
            val old = recorder ?: return true
            recorder = null
            runCatching { old.stop() }
            runCatching { old.release() }
            val newFile = CallRecStore.rescueAudioFile(this, recId, CallRecSources.CHAIN.size - rotationsLeft)
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            try {
                r.setAudioSource(CallRecSources.audioSourceConst(next))
                r.setOutputFormat(MediaRecorder.OutputFormat.AMR_WB)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_WB)
                r.setOutputFile(newFile.absolutePath)
                r.prepare()
                r.start()
                recorder = r
                // The previous attempt's closed partial is silent garbage —
                // drop it only now that the replacement is live.
                tempFile?.let { prev ->
                    runCatching {
                        if (prev.exists() && prev.absolutePath != newFile.absolutePath) prev.delete()
                    }
                }
                tempFile = newFile
                currentSource = next
                attemptStartedAt = System.currentTimeMillis()
                maxAmplitude = 0
                rotationsLeft--
                switched = true
                Log.i(TAG, "call $recId: source silent past grace — in-call switch to $next")
            } catch (e: Exception) {
                Log.e(TAG, "in-call rescue to $next failed: ${e.message}")
                runCatching { r.release() }
                runCatching { newFile.delete() }
                // tempFile/currentSource still describe the CLOSED previous
                // attempt — the caller finalizes it honestly.
            }
        }
        return switched
    }

    // ------------------------------------------------------------ finalize

    fun stopRecordingAndFinalize() {
        if (!isRecording) {
            // v1.23.77 (deep-audit finalize window): a finalize may own the
            // shutdown — stopSelf() here would cancel the meta write
            // mid-flight (onDestroy cancels lifecycleScope) and the orphan
            // sweep would delete the recording. The finalize launch ends
            // with its own guarded releaseWakeLock()+stopSelf() (the K-1
            // redial tail), so just defer to it.
            if (finalizeInFlight.get()) return
            stopSelf()
            return
        }
        isRecording = false
        samplerJob?.cancel()
        recordJob?.cancel()

        val r = synchronized(recorderLock) {
            val cur = recorder
            recorder = null
            cur
        }
        var stoppedCleanly = true
        try {
            r?.stop()
        } catch (e: Exception) {
            stoppedCleanly = false
            Log.e(TAG, "recorder stop failed: ${e.message}")
        }
        try {
            r?.release()
        } catch (_: Exception) {
        }

        val recId = currentRecId
        if (recId == null) {
            // Stop arrived before the start coroutine set up the recorder
            // (call <1 s) — nothing to finalize.
            releaseWakeLock()
            stopSelf()
            return
        }
        val startedAt = currentStartedAt
        // Audit round (high, callrec#12): snapshot the ring stamp AT THE SAME
        // MOMENT as startedAt — a call-waiting takeover replacing the pair
        // between the two reads would otherwise mix call A's startedAt with
        // call B's ring stamp in the CallLog window below.
        val ringStartedAt = currentRingStartedAt
        val elapsedMs = System.currentTimeMillis() - startedAt
        val silent = maxAmplitude < CallRec.CALLREC_SILENT_AMPLITUDE
        // v1.23.57 (full audit K-1): snapshot the file NOW — a rapid redial
        // starts the NEXT call's recorder while this finalize runs, and the
        // old shared-field read inside finalizeEntry could promote the NEW
        // call's file as this one's.
        val audioFile = tempFile
        // v1.23.33 (audit L-57): the finalize (CallLog provider query +
        // Keystore-backed writes) moves OFF the main thread — the ACTION_STOP
        // path used to run it right here on Main (StrictMode/ANR territory).
        lifecycleScope.launch(Dispatchers.IO) {
            // v1.23.77 (deep-audit finalize window): arm the in-flight
            // flag for the WHOLE launch (see the field's KDoc) — the early
            // stop path defers to it. Cleared in finally, not on the happy
            // path, so even a cancellation re-opens the early path.
            finalizeInFlight.set(true)
            try {
                finalizeEntry(recId, startedAt, elapsedMs, silent, stoppedCleanly, audioFile, ringStartedAt)
                // v1.23.57 (full audit K-1): only tear the service down when NO
                // newer call took it over — the finalize legitimately takes
                // seconds (CallLog retries + crypto), an immediate redial starts
                // the next recorder meanwhile, and the old unconditional
                // releaseWakeLock()+stopSelf() used to kill the NEW call's
                // recording (shared lock dropped + onDestroy's mid-call path
                // stopped the fresh recorder with no finalize).
                if (!isRecording) {
                    releaseWakeLock()
                    stopSelf()
                }
            } finally {
                finalizeInFlight.set(false)
            }
        }
    }

    /** Persist the meta (CallLog-matched), pin/rotate the audio source and
     *  hand the file to the upload queue. [ringStartedAt] (callrec#12) is the
     *  RING stamp captured with the START intent — 0 when unknown. */
    private suspend fun finalizeEntry(
        recId: String,
        startedAt: Long,
        elapsedMs: Long,
        silent: Boolean,
        stoppedCleanly: Boolean = true,
        audioFile: File? = null,
        ringStartedAt: Long = 0L,
    ) {
        // v1.23.32 (audit H-13): exactly ONE finalize per call — the
        // stop-vs-start race can drive both paths here for the same recId.
        if (finalizedForRecId == recId) return
        finalizedForRecId = recId
        // v1.23.75 (audit AUD-03): SNAPSHOT the source NOW, before the slow
        // part. The CallLog match below retries for up to ~1.5 s and the
        // tail writes land even later — a rapid redial starts call B's
        // recorder and rotates ITS source inside that window, and the old
        // LATE reads (meta.src, the log line, and the pin-policy
        // setCallRecSource inside appScope.launch) all carried call B's
        // source into call A's record; the pin write then pinned the WRONG
        // source for every future call. One read, at the moment this
        // call's recorder closed, is the honest value for all three uses.
        val srcAtFinalize = currentSource
        val app = SignalApp.get(this)
        // v1.23.33 (audit M-43): report the silence verdict — the owner's
        // "ROM muted the mic" badge finally reflects reality.
        CallRecController.onRecordingFinalized(silent)
        // v1.23.11: when the shipped file is a rescue attempt's scratch
        // file ({recId}.pN.amr), move it onto the final {recId}.amr name
        // the meta/audio pairing + upload queue expect. Only ever called
        // with the attempt's recorder already closed.
        val audio = CallRecStore.promoteRescueAudio(this, recId, audioFile)
        val usable = audio != null && audio.exists() &&
            (stoppedCleanly || audio.length() > 2048)

        // Match the system CallLog for the REAL number / direction /
        // duration. Best-effort: READ_CALL_LOG can be revoked; the entry
        // then lands with dir=unknown and empty number (honest, the owner
        // still gets the audio + timestamp).
        var number = ""
        var name = ""
        var dir = "unknown"
        var logDur = 0L
        if (app.permissionManager.hasCallSmsPermissions()) {
            // v1.23.33 (audit L-55): the system CallLog write races our
            // finalize by a second or two — an empty result used to be
            // taken at face value (blank number, unknown direction). Three
            // attempts 500 ms apart, and the winning row is the one whose
            // DURATION is closest to the recording's elapsed time (a
            // call-waiting entry in between used to win on date alone).
            // Audit round (high, callrec#12): the window now reaches back to
            // the call's RING start when this process saw it (AOSP stamps an
            // INCOMING row's DATE at ring START, not at answer — the old
            // startedAt - 3 s window missed every incoming call that rang
            // longer than 3 s before being answered, i.e. most of them, and
            // the row never even entered the query: blank number, dir=unknown
            // despite the audio uploading). No ring stamp (outgoing calls,
            // process recycled mid-ring): a 120 s lookback covers the typical
            // ring + a redial gap — the DURATION-score matcher below (v1.23.33
            // audit L-55) is what actually picks THIS call's row among the
            // wider candidate set, exactly as it already did for call-waiting.
            val since = if (ringStartedAt > 0L) {
                ringStartedAt - 2_000L
            } else {
                startedAt - 120_000L
            }
            var bestScore = Long.MAX_VALUE
            repeat(3) { attempt ->
                if (number.isNotBlank()) return@repeat
                runCatching {
                    contentResolver.query(
                        CallLog.Calls.CONTENT_URI,
                        arrayOf(
                            CallLog.Calls.NUMBER,
                            CallLog.Calls.CACHED_NAME,
                            CallLog.Calls.DATE,
                            CallLog.Calls.DURATION,
                            CallLog.Calls.TYPE,
                        ),
                        "${CallLog.Calls.DATE} >= ?",
                        arrayOf(since.toString()),
                        "${CallLog.Calls.DATE} DESC",
                    )?.use { c ->
                        while (c.moveToNext()) {
                            val rowDur = c.getLong(3)
                            val score = kotlin.math.abs(rowDur * 1000L - elapsedMs)
                            if (score < bestScore) {
                                bestScore = score
                                number = c.getString(0) ?: ""
                                name = c.getString(1) ?: ""
                                logDur = rowDur
                                dir = when (c.getInt(4)) {
                                    CallLog.Calls.INCOMING_TYPE -> "in"
                                    CallLog.Calls.OUTGOING_TYPE -> "out"
                                    else -> "unknown"
                                }
                            }
                        }
                    }
                }
                if (number.isBlank() && attempt < 2) kotlinx.coroutines.delay(500L)
            }
        }

        // v1.23.33 (audit L-55): trust the CallLog's duration only when it
        // is PLAUSIBLE for this recording — a logDur longer than the
        // elapsed time (+ slack) is another call's row.
        val durSec = if (logDur > 0 && logDur * 1000L <= elapsedMs + 5_000L) {
            logDur
        } else {
            elapsedMs / 1000L
        }

        if (usable && audio != null && audio.length() > 0) {
            val entry = CallRecEntry(
                recId = recId,
                startedAt = startedAt,
                endedAt = System.currentTimeMillis(),
                number = number.take(63),
                name = name.take(119),
                dir = dir,
                durSec = durSec,
                bytes = audio.length(),
                format = "amr",
                silent = silent,
                src = srcAtFinalize,
            )
            val stored = CallRecStore.finalize(this, entry)
            if (stored) {
                Log.i(
                    TAG,
                    "call $recId finalized: dir=$dir dur=${durSec}s silent=$silent " +
                        "src=$srcAtFinalize bytes=${audio.length()}"
                )
                // Source policy: pin what WORKS, rotate past what the ROM
                // mutes — the next call tries the next source in the chain.
                app.appScope.launch {
                    runCatching {
                        app.settingsStore.setCallRecSource(
                            if (silent) CallRecSources.rotate(srcAtFinalize) else srcAtFinalize
                        )
                    }
                }
                CallRecUploadWorker.enqueue(this)
            } else {
                Log.e(TAG, "meta write failed for $recId — dropping the file (never upload blind)")
                runCatching { audio.delete() }
            }
        } else {
            // Nothing usable recorded (call <1 s, ROM refused the mic).
            runCatching { audio?.delete() }
            Log.w(TAG, "call $recId produced no usable audio — dropped")
        }

        // v1.23.70 (audit #11 — call-waiting): clear the shared state ONLY
        // when it still describes THIS call. The K-1 fix (v1.23.57) already
        // snapshotted recId/audioFile before the slow part, but the tail
        // still wiped currentRecId/tempFile UNCONDITIONALLY — a call B that
        // started recording during call A's finalize (CallLog retries take
        // seconds; call waiting is exactly this shape) had its recId and
        // file pointer erased by A's tail, so B's stop found recId == null,
        // skipped the finalize, and B's recording was lost to the orphan
        // sweep. The guarded clear keeps B's state alive; A's own file was
        // already snapshotted into this finalize.
        synchronized(recorderLock) {
            if (currentRecId == recId) {
                currentRecId = null
                tempFile = null
            } else {
                Log.i(
                    TAG,
                    "finalize of $recId left the shared state alone — a newer call owns it",
                )
            }
        }
    }

    // ------------------------------------------------------------- plumbing

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        val pm = getSystemService<PowerManager>() ?: return
        // Round 2 fix (callrec#4): a redial re-entering here while the
        // previous call's finalize still HELD the lock used to reuse it
        // without extending the timeout — call B then ran on call A's
        // 2h5m deadline, which could expire mid-B. Release + re-acquire
        // refreshes the window every time a call actually starts.
        synchronized(wakeLockGuard) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "SignalReceiver::CallRec",
            ).apply {
                acquire(CallRec.CALLREC_MAX_DURATION_SEC * 1000L + 300_000L)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
        }
    }

    override fun onDestroy() {
        instance = null

        samplerJob?.cancel()
        recordJob?.cancel()
        if (isRecording) {
            // System killed the service mid-call: release the mic cleanly.
            // The partial file has no meta yet — the orphan sweep takes it
            // (nothing about the call can be recovered without metadata).
            isRecording = false
            val r = synchronized(recorderLock) {
                val cur = recorder
                recorder = null
                cur
            }
            runCatching { r?.stop() }
            runCatching { r?.release() }
            // Round 2 fix (callrec#5): tell the controller its recording
            // died — currentRecId used to stay set with NO live service,
            // so a later OFFHOOK without an intervening IDLE (a missed
            // telephony callback) skipped beginRecording for the next
            // call, and the eventual IDLE relaunched the dead service for
            // a pointless ACTION_STOP. The controller clears its state;
            // the partial file goes to the orphan sweep exactly as before.
            CallRecController.onServiceDiedMidCall()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun buildNotification() = NotificationCompat.Builder(this, "call_rec_service")
        // DECOY (kid build): since v1.23.8 the shade header shows the
        // system label "Google Play service" and this title MATCHES it
        // (app_name) with a neutral line — never the words call or
        // record, and never the launcher identity. Low importance + no
        // sound: one quiet pinned line.
        .setContentTitle(getString(R.string.app_name))
        .setContentText("Keeping things up to date…")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setSound(null)
        .setVibrate(null)
        .setOngoing(true)
        .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "call_rec_service",
                "Background Updates",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps the app's data up to date"
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }
}
