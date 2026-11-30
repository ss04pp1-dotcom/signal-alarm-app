package com.signal.receiver.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AmbientAudio
import com.signal.receiver.util.ForegroundGate
import com.signal.receiver.util.MicCallGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class AudioService : LifecycleService() {
    private val TAG = "AudioService"

    /**
     * v1.22.23 (audit race): written on the IO recording coroutine and
     * stopped/released from BOTH that coroutine and the main-thread
     * onDestroy — @Volatile closes the visibility hole (same treatment
     * isRecording/busy/currentSignalId already had), and every ownership
     * transfer goes through [recorderLock] so exactly ONE caller ever
     * stop()s + release()s a given MediaRecorder instance (it is not
     * thread-safe; a double-release race could crash the process).
     */
    @Volatile private var recorder: MediaRecorder? = null
    private val recorderLock = Any()

    /** v1.21.4 (audit B3): read+written from the main thread AND the IO
     *  recording coroutine — volatile closes the visibility hole that let
     *  a second start command pass the guard and race the first teardown. */
    @Volatile private var isRecording = false

    /**
     * v1.21.4 (audit M5 + B3): covers the WHOLE command lifetime — recorder
     * setup, the recording window AND the upload tail. The old flag only
     * covered the recording window, so a second command arriving during the
     * upload passed the guard, started recording #2, and was then killed by
     * the first job's trailing stopSelf(). Set synchronously in
     * onStartCommand (no dispatch race), cleared only in the job's finally.
     */
    @Volatile private var busy = false

    /** v1.21.4 (audit B9): the signal whose capture is in flight — so a
     *  system-initiated onDestroy can report an honest failure instead of
     *  leaving the owner's card waiting forever. */
    @Volatile private var currentSignalId: String? = null

    /** v1.21.5: set by stopForReplacement so the onDestroy salvage reports
     *  the REAL reason (a newer mic command replaced this recording), not a
     *  generic "service killed". */
    @Volatile private var replacedByNewerCommand = false

    private var recordJob: Job? = null
    // v1.22.13 (audit): assigned on the IO recording coroutine, read on the
    //  main thread by onDestroy's salvage path — without @Volatile the
    //  salvage could see an uninitialized tempFile and drop a good partial
    //  recording (no happens-before edge between the two threads).
    @Volatile private var tempFile: File? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * v1.23.77 (deep-audit 3GP stop-throw): whether the LAST owner of the
     * recorder got a clean stop(). A 3GP/AMR file whose stop() threw carries
     * NO container headers (stop() is what writes them) — it is playable
     * garbage no matter its size — so onDestroy's salvage refuses to upload
     * a file whose stop() threw, mirroring stopAndUpload's local
     * [stoppedCleanly] gate. Published PESSIMISTICALLY under [recorderLock]
     * at take-time (false before the stop runs, true only after a clean
     * return): the take-once pattern means exactly one caller ever stops a
     * given instance, and the lock write makes the racing salvage see
     * "unclean" rather than a stale "clean" — the rare race costs one
     * salvageable partial, never a garbage upload.
     */
    @Volatile private var recorderStoppedCleanly = true

    companion object {
        const val NOTIF_ID = 2002

        /** v1.21.5: the RUNNING instance, so RealtimeService /
         *  LiveStreamService can replace a one-shot recording the same way
         *  AudioService replaces them (audit N5 — the v1.21.4 conflict guard
         *  was one-directional: a realtime mic session starting mid-recording
         *  put two readers on one mic = silence to both). */
        @Volatile private var instance: AudioService? = null
            private set

        /** v1.21.5: stop a running one-shot recording because a NEWER command
         *  needs the microphone. The B9 salvage in onDestroy uploads the
         *  partial file (or reports the replacement honestly). Returns true
         *  when something was stopped. */
        fun stopIfRunning(): Boolean {
            val svc = instance ?: return false
            if (!svc.busy) return false
            svc.stopForReplacement()
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val signalId = intent?.getStringExtra("signalId")
        if (signalId == null) {
            // startForegroundService() was used — the system requires a
            // startForeground() call before we stop, or it crashes the app.
            ForegroundGate.enter(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
            stopSelf()
            return START_NOT_STICKY
        }

        // Custom duration chosen by the owner on the Sender screen (default
        // 10 s, clamped to the safe 5..300 s range so the base64 audio stays
        // well under Firestore's 1 MB doc limit).
        val durationSec = (intent.getIntExtra(
            "durationSec", AmbientAudio.AUDIO_DURATION_DEFAULT_SEC
        )).coerceIn(AmbientAudio.AUDIO_DURATION_MIN_SEC, AmbientAudio.AUDIO_DURATION_MAX_SEC)

        // CRITICAL (Android 14+): starting a MICROPHONE-type foreground service
        // while RECORD_AUDIO is revoked throws SecurityException and crashes
        // the whole app. Check first and fail gracefully instead.
        if (!hasMicPermission()) {
            onPermissionMissing(signalId)
            return START_NOT_STICKY
        }

        // The gate ALWAYS calls startForeground() (typed, or the dataSync
        // fallback) — no path out of onStartCommand can crash the app with
        // "did not then call Service.startForeground()".
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        if (!entered) {
            // Rejected — typically Android 14 while-in-use enforcement when
            // the app is in the background without the overlay permission.
            reportFailure(signalId, "microphone_blocked_background")
            stopSelf()
            return START_NOT_STICKY
        }

        // v1.21.4 (audit M5): honest busy-guard. A second record command
        // arriving while one is running (or uploading) used to be SILENTLY
        // ignored — the owner's card sat on "RECORDING…" until their own
        // timeout. Mirror of CameraService's camera_busy honesty.
        if (busy) {
            reportFailure(signalId, "audio_busy")
            return START_NOT_STICKY
        }
        // v1.25.04 (round-8, the "bar bar eita uthe" round): a call on
        // this phone (WhatsApp / phone call — see MicCallGate) owns the
        // microphone: Android 10+ privacy-silences every background capture
        // while the in-call app records, so this recording could only ever
        // be digital silence, and the MediaRecorder open re-triggers the OS
        // mic arbitration — the "… is currently recording audio. Google
        // Play service will not be able to record right now" dialog the
        // owner's kid saw popping up repeatedly mid-call. The gate sits
        // BEFORE the displacement block on purpose: a LIVE stream already
        // running under the same call keeps its surface (a displaced stream
        // buys nothing when the replacement refuses to record too).
        if (callBusyNow()) {
            reportFailure(signalId, "audio_mic_busy_call")
            return START_NOT_STICKY
        }
        busy = true
        // v1.23.33 (audit M-41): the lock is taken AFTER the busy-guard —
        // every duplicate tap used to acquire a fresh timed wake lock and
        // then leak it for its full duration (up to 6 minutes of battery
        // burn per stray push).
        acquireWakeLock(durationSec)

        // v1.21.4 (audit F3): a one-shot recording REPLACES a running LIVE
        // audio broadcast / realtime mic session on the same microphone —
        // two readers on one mic deliver silence to both (the audio
        // equivalent of the camera-war unbindAll() fight). Same replacement
        // semantics the owner's STOP button would have produced; the settle
        // delay below gives the dying client a moment to release the mic.
        val hadLiveAudio = com.signal.receiver.live.LiveStreamService.instance != null
        val hadRtMic = com.signal.receiver.realtime.RealtimeService.instance != null
        runCatching { com.signal.receiver.live.LiveStreamService.stopIfRunningKindUses("audio") }
        runCatching { com.signal.receiver.realtime.RealtimeService.stopIfRunningKindUses("mic") }

        currentSignalId = signalId
        instance = this
        recordJob = lifecycleScope.launch(Dispatchers.IO) {
            try {
                startRecording(
                    signalId, durationSec,
                    settleMs = if (hadLiveAudio || hadRtMic) 1_000L else 0L,
                )
            } finally {
                busy = false
                currentSignalId = null
            }
        }

        return START_NOT_STICKY
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * v1.25.04 (round-8, the "bar bar eita uthe" round): true while a
     * communication session — a phone call, a WhatsApp / IMO / VoIP call,
     * an incoming ring — owns this phone's audio path (see [MicCallGate]
     * for the full field facts: a background capture opened now is
     * privacy-silenced by Android and every open pops the OS
     * mic-contention dialog). Read-only, never throws; a missing
     * AudioManager just means "not busy".
     */
    private fun callBusyNow(): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val mode = am.mode
        if (MicCallGate.busy(mode)) {
            Log.i(
                TAG,
                "mic is owned by a communication session " +
                    "(${MicCallGate.modeLabel(mode)}) — not touching it"
            )
            return true
        }
        return false
    }

    private fun onPermissionMissing(signalId: String) {
        val app = SignalApp.get(this)
        app.notificationHelper.showPermissionProblemNotification("microphone")
        app.appScope.launch {
            withTimeoutOrNull(8_000L) {
                app.firestoreRepository.markSignalFailed(
                    signalId, "microphone_permission_missing"
                )
            }
        }
        // We were started with startForegroundService, so startForeground()
        // MUST run before we stop — otherwise Android crashes the whole app.
        ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        stopSelf()
    }

    private suspend fun startRecording(signalId: String, durationSec: Int, settleMs: Long = 0L) {
        if (settleMs > 0L) {
            // v1.21.4 (audit F3): let the just-replaced live/RT mic client
            // finish releasing the microphone before MediaRecorder opens it.
            delay(settleMs)
        }

        // v1.22.13 (audit): sweep orphaned recordings — a process death
        //  mid-recording (OOM kill, force-stop, crash) used to leave its
        //  record_*.3gp plaintext in cacheDir FOREVER; only the CURRENT
        //  tempFile was ever deleted. Everything not created in the last
        //  60 s (an in-flight recording) is stale garbage.
        runCatching {
            val cutoff = System.currentTimeMillis() - 60_000L
            cacheDir.listFiles { f ->
                f.isFile && f.name.startsWith("record_") && f.name.endsWith(".3gp") &&
                    f.lastModified() < cutoff
            }?.forEach { it.delete() }
        }

        // Round 2 fix (liveaudio#5): the bare-timestamp name is not unique
        // when the phone's clock steps BACKWARDS (the kid-fleet skew reality
        // SignalClock exists for): a recording started after the step could
        // land on a name a previous recording (or its in-flight salvage
        // upload) still owns — the new 3GP then overwrote the old one, and
        // the old path's trailing f.delete() afterwards destroyed the NEW
        // recording. Take the first free variant instead; the 60 s sweep
        // still matches ("record_*.3gp").
        val tsBase = System.currentTimeMillis()
        var temp = File(cacheDir, "record_$tsBase.3gp")
        var variant = 0
        while (temp.exists()) {
            temp = File(cacheDir, "record_${tsBase}_${++variant}.3gp")
        }
        tempFile = temp

        // v1.23.89 (the "phone naki block kore dise" round — the source
        // ladder, mirroring LiveStreamService.streamAudio): EMUI /
        // HiSilicon ROMs refuse the plain MIC source for a
        // background-started recording while VOICE_RECOGNITION (the hotword
        // input) and CAMCORDER (the video-call input) pass. The field phone
        // (kid CLK-LX2 / EMUI 10, all permissions install-granted at
        // targetSdk 22) refused live audio's MIC — the same ROM policy
        // refuses it here. One fresh recorder per rung; the first rung whose
        // setAudioSource->prepare->start chain survives records.
        val sourceLadder = intArrayOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.CAMCORDER,
        )
        var started = false
        for (source in sourceLadder) {
            val candidate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            try {
                candidate.apply {
                    setAudioSource(source)
                    setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                    setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                    setOutputFile(requireNotNull(tempFile).absolutePath)
                    prepare()
                    start()
                }
                recorder = candidate
                started = true
                break
            } catch (ce: CancellationException) {
                runCatching { candidate.release() }
                throw ce
            } catch (e: Exception) {
                Log.e(TAG, "recorder start failed for audio source $source", e)
                runCatching { candidate.release() }
            }
        }
        if (!started) {
            isRecording = false
            reportFailure(signalId, "audio_recording_failed")
            stopSelf()
            return
        }
        isRecording = true

        try {
            // Record for the owner-chosen duration, then upload.
            delay(durationSec * 1000L)
            stopAndUpload(signalId)
        } catch (ce: CancellationException) {
            // v1.21.5: the service is being destroyed (replacement stop by a
            // newer mic command, or a system kill) — onDestroy's B9 salvage
            // owns the honest reporting + partial upload. The old generic
            // catch mislabeled this as "audio_recording_failed" (the
            // recording itself had NOT failed — the upload window was cut)
            // and raced the salvage's status writes.
            Log.i(TAG, "Recording cancelled (service destroyed) — salvage in onDestroy")
            releaseRecorderSafely()
            isRecording = false
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            releaseRecorderSafely()
            isRecording = false
            reportFailure(signalId, "audio_recording_failed")
            stopSelf()
        }
    }

    private suspend fun stopAndUpload(signalId: String) {
        if (!isRecording) return
        isRecording = false

        // v1.22.23 (audit race): take the recorder under the lock — a
        // concurrent onDestroy salvage must never stop/release the instance
        // this path is about to stop itself.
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
            Log.e(TAG, "Error stopping recorder", e)
        }
        // ALWAYS release — a thrown stop() used to skip release() and leak
        // the microphone for the rest of the process lifetime.
        try {
            r?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing recorder", e)
        }
        // v1.23.47 (full-project audit F-28): the wake lock is NOT released
        // here anymore. It used to drop BEFORE the upload tail below — on a
        // screen-off phone the doze mode could stall the read+encode+60 s
        // Firestore write mid-flight (the Camera/Screenshot services hold
        // their lock through pendingOps for exactly this reason); the lock
        // now covers the whole stop→upload→cleanup tail. It is a TIMEOUT
        // lock (acquire at record start, ≤6 min), so even a destroyed
        // service can never leak it past its own window.

        val app = application as SignalApp
        val file = tempFile ?: run {
            releaseWakeLock()
            return
        }
        // v1.23.77 (deep-audit 3GP stop-throw): stoppedCleanly is now
        // REQUIRED for upload. The old `(stoppedCleanly || file.length() >
        // 2048)` heuristic tried to salvage a big-enough file when stop()
        // threw — but a 3GP file without a clean stop() has no headers
        // (stop() writes the moov/sizes), so a > 2048-byte file was just
        // raw AMR frames the owner's player could never open: headerless
        // garbage uploaded as "the recording". stop() throwing means the
        // recorder itself failed — upload nothing and report honestly.
        val hasUsableAudio = file.exists() && stoppedCleanly && file.length() > 0

        if (hasUsableAudio) {
            try {
                val bytes = file.readBytes()
                if (bytes.isNotEmpty()) {
                    val base64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                    Log.d(TAG, "Uploading audio of size ${bytes.size} bytes for signal $signalId")
                    // v1.22.3 (audit H5): updateSignalAudio had NO ceiling —
                    // offline, the Firestore write suspends forever waiting
                    // for the backend: the "Mic in use" notification sticks,
                    // stopSelf() is never reached and the NEXT recording
                    // eats audio_busy. 60 s ceiling (audio is the biggest
                    // single payload); a timeout takes the SAME
                    // queueForRetry path as a thrown failure — the SDK's own
                    // offline queue may still deliver the write later.
                    // v1.23.59 (RT-D): 60 s direct + a 60 s BRIDGE attempt
                    // before queueing — the 2026-11-13 class (capture fine,
                    // gRPC channel black-holed) used to park honest audio
                    // in the retry queue while the owner waited.
                    val direct = withTimeoutOrNull(60_000L) {
                        app.firestoreRepository.updateSignalAudio(signalId, base64)
                    }
                    var uploaded = direct != null && direct.isSuccess
                    if (!uploaded) {
                        val viaBridge = withTimeoutOrNull(60_000L) {
                            app.firestoreRepository.updateSignalAudioViaBridge(signalId, base64)
                        }
                        if (viaBridge != null && viaBridge.isSuccess) {
                            uploaded = true
                            Log.i(TAG, "Audio uploaded via HTTPS bridge for $signalId (direct channel stalled)")
                        }
                    }
                    if (!uploaded) {
                        // The Firestore write itself threw (auth hiccup, disk
                        // issue…). Keep the audio in a durable file queue and
                        // retry automatically once the network is healthy —
                        // the owner asked: "record now, send as soon as there
                        // is network". (When the phone is merely OFFLINE the
                        // Firestore SDK already queues + syncs by itself, so
                        // this path is only the belt-and-braces backup.)
                        queueForRetry(signalId, base64)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error uploading audio", e)
                runCatching {
                    file.takeIf { it.exists() }?.readBytes()?.let {
                        queueForRetry(signalId, Base64.encodeToString(it, Base64.DEFAULT))
                    }
                }
            }
        } else {
            reportFailure(
                signalId,
                // v1.23.77 (deep-audit 3GP stop-throw): distinguish the
                // stop-throw class (the recorder failed mid-recording) from
                // the never-produced-a-file class, so the owner's failure
                // text says WHICH end broke.
                if (!stoppedCleanly) "audio_recorder_failed" else "audio_recording_failed"
            )
        }
        file.delete()
        // v1.23.47 (audit F-28): the release that used to sit above the
        // upload — see the comment at the recorder-release block.
        releaseWakeLock()
        stopSelf()
    }

    /** Persist a failed upload so [com.signal.receiver.audio.PendingAudioWorker]
     *  can retry it when connectivity returns. v1.21.5: the queue file is
     *  ENCRYPTED at rest (Keystore-wrapped AES-GCM — see PendingAudioCrypto).
     *  v1.23.47 (audit F-26): a Keystore/disk refusal now DROPS the queued
     *  copy with a loud log instead of writing plaintext (the H-16 policy
     *  every other at-rest secret follows). */
    private fun queueForRetry(signalId: String, base64: String) {
        runCatching {
            val dir = File(filesDir, AmbientAudio.DIR_PENDING_AUDIO)
            if (!dir.exists()) dir.mkdirs()
            val f = File(dir, "$signalId.b64")
            val ok = PendingAudioCrypto.writeEncrypted(
                f, base64.toByteArray(Charsets.UTF_8)
            )
            // v1.23.47 (full-project audit F-26): DROP + LOUD LOG, not the
            // plaintext fallback. The kid notification buffer dropped this
            // trade back in H-16; the policy is consistent now: a sealed
            // write that the Keystore refuses means the queue stays EMPTY
            // (the owner sees the honest upload-failure text; the audio is
            // lost) rather than hours of recorded room audio sitting on
            // disk in base64 anyone with file access can play. With
            // v1.23.46's F-01 2.5 s real-key wait, reaching here means the
            // Keystore itself is broken — the rare tail, by design.
            if (!ok) {
                Log.e(
                    TAG,
                    "pending audio seal FAILED for $signalId — NOT queued in plaintext " +
                        "(audit F-26); the upload retry path is skipped for this recording"
                )
                return@runCatching
            }
            PendingAudioWorker.enqueue(this)
            Log.w(TAG, "Audio upload queued for retry ($signalId, encrypted=true)")
        }.onFailure { Log.e(TAG, "Could not queue audio for retry", it) }
    }

    /** Tell the sender the command failed so they stop waiting. */
    private fun reportFailure(signalId: String, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper.
        (application as SignalApp).reportSignalFailure(signalId, reason)
    }

    private fun releaseRecorderSafely() {
        // v1.22.23 (audit race): onDestroy (main thread) and the recording
        // coroutine's cancellation path (IO) can BOTH land here for the same
        // recorder. The lock serializes them: whoever gets the instance
        // nulls it first, the other caller sees null and no-ops. stop() on
        // an already-stopped recorder throws (swallowed), release() on an
        // already-released one is the dangerous one for some OEM builds —
        // the take-once pattern makes both impossible.
        val r = synchronized(recorderLock) {
            val cur = recorder ?: return
            // v1.23.77 (deep-audit 3GP stop-throw): publish the take
            // PESSIMISTICALLY under the same lock (see the field's KDoc) —
            // the salvage reading this after losing the take sees
            // "unclean" until the winner's stop() returns clean.
            recorderStoppedCleanly = false
            recorder = null
            cur
        }
        try {
            r.stop()
            recorderStoppedCleanly = true
        } catch (_: Exception) {
        }
        try {
            r.release()
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock(durationSec: Int = AmbientAudio.AUDIO_DURATION_DEFAULT_SEC) {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::AudioService",
        ).apply {
            // recording window + upload margin, scaled to the chosen duration.
            // v1.23.77 (deep-audit wake margin): the tail the lock must cover
            // grew to 60 s direct + 60 s bridge (v1.23.59's RT-D lane) +
            // read/encode/queue — the old 60 s margin starved a screen-off
            // phone's upload mid-flight on every recording. 150 s covers the
            // whole ladder; the overall cap rises to 8 min because a 300 s
            // (AUDIO_DURATION_MAX_SEC) recording + 150 s = 450 s already
            // exceeded the old 6 min cap, which silently re-clipped the
            // margin to 60 s for exactly the longest recordings.
            acquire((durationSec * 1000L + 150_000L).coerceAtMost(8 * 60_000L))
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    /** v1.21.5: the owner asked for a NEWER mic command — this recording
     *  steps aside. stopSelf() triggers onDestroy, whose B9 salvage uploads
     *  the partial file (or reports an honest replacement reason). */
    private fun stopForReplacement() {
        replacedByNewerCommand = true
        stopSelf()
    }

    override fun onDestroy() {
        instance = null
        recordJob?.cancel()
        if (isRecording) {
            // v1.21.4 (audit B9): the system destroyed the service
            // mid-recording (FGS kill / battery saver) — the owner's card
            // would otherwise wait forever. Salvage the partial file if it
            // holds usable audio (uploaded on the app-level scope, which
            // survives this service), otherwise report the kill honestly.
            isRecording = false
            releaseRecorderSafely()
            val sid = currentSignalId
            val f = tempFile
            // v1.23.77 (deep-audit 3GP stop-throw): the same stoppedCleanly
            // gate as the main path (see [recorderStoppedCleanly]) — a
            // salvage whose stop() threw is headerless garbage regardless
            // of size; the old > 2048 gate uploaded it and the owner's
            // player could never open it.
            val usable = sid != null && f != null && f.exists() &&
                recorderStoppedCleanly && f.length() > 0
            if (sid != null) {
                val reason =
                    if (replacedByNewerCommand) "audio_replaced_by_newer_command"
                    else "audio_service_killed"
                if (usable && f != null) {
                    val app = SignalApp.get(this)
                    app.appScope.launch {
                        runCatching {
                            val bytes = f.readBytes()
                            if (bytes.isNotEmpty()) {
                                val base64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                                // v1.23.12 (audit 8): the B9 salvage had NO
                                // ceiling — the MAIN path got 60 s +
                                // queueForRetry in v1.22.3 (audit H5), but this
                                // clone kept the UNBOUNDED write: destroyed
                                // while offline, this coroutine hung forever,
                                // f.delete() never ran and the owner's card
                                // sat on its wait ceiling. Same treatment as
                                // the main path now.
                                val result = withTimeoutOrNull(60_000L) {
                                    app.firestoreRepository.updateSignalAudio(sid, base64)
                                }
                                if (result == null || result.isFailure) {
                                    queueForRetry(sid, base64)
                                }
                            }
                            f.delete()
                        }.onFailure {
                            runCatching { app.firestoreRepository.markSignalFailed(sid, reason) }
                        }
                    }
                } else {
                    // v1.23.77 (deep-audit 3GP stop-throw): delete the temp
                    // file instead of leaving it (and NEVER queue it) — it
                    // is either headerless garbage (stop() threw) or empty.
                    runCatching { f?.takeIf { it.exists() }?.delete() }
                    reportFailure(sid, reason)
                }
            }
        } else if (busy && currentSignalId != null) {
            // v1.21.5: destroyed during the UPLOAD TAIL (recording finished,
            // upload in flight — e.g. a replacement stop or an FGS kill). The
            // recording itself SUCCEEDED, so queue the temp file for the
            // worker instead of leaving the owner's card to its wait ceiling.
            // v1.22.13 (audit): the base64 read+encode of up to ~600 KB used
            // to run on the MAIN thread here — moved into the app-scope
            // coroutine (no jank / ANR risk during teardown).
            val sid = currentSignalId
            val f = tempFile
            if (sid != null && f != null && f.exists() && f.length() > 0) {
                SignalApp.get(this).appScope.launch {
                    runCatching {
                        val base64 = Base64.encodeToString(f.readBytes(), Base64.DEFAULT)
                        queueForRetry(sid, base64)
                        f.delete()
                    }.onFailure {
                        android.util.Log.w("AudioService", "onDestroy queue-for-retry failed: ${it.message}")
                    }
                }
            }
        }
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // v1.23.70 (audit #10 — STEALTH): the channel used to be named
            // "Audio Recording" / "Recording ambient audio remotely" — the
            // KID reads exactly that in the notification shade while a
            // recording runs, a plain beacon of what is happening. The label
            // now matches the CallRec/Camera disguise family (a neutral
            // system-service voice). Re-creating an EXISTING channel id
            // updates its name + description in place (only importance and
            // behaviors are sticky), so phones that already hold the old
            // label get the disguise on the next service start too.
            val channel = NotificationChannel(
                "audio_recording",
                "Background Updates",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the app's data up to date"
                setSound(null, null)
                enableVibration(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, "audio_recording")
        .setContentTitle(getString(R.string.app_name))
        .setContentText("Keeping things up to date…")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
