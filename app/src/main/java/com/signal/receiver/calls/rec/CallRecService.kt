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
import com.signal.receiver.util.Constants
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
 */
class CallRecService : LifecycleService() {

    @Volatile private var recorder: MediaRecorder? = null
    private val recorderLock = Any()

    @Volatile private var isRecording = false
    @Volatile private var currentRecId: String? = null
    @Volatile private var currentStartedAt = 0L
    @Volatile private var currentSource = CallRecSources.CHAIN.first()
    @Volatile private var maxAmplitude = 0
    @Volatile private var tempFile: File? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var samplerJob: Job? = null
    private var recordJob: Job? = null

    companion object {
        private const val TAG = "CallRecService"
        const val ACTION_START = "com.signal.receiver.action.CALLREC_START"
        const val ACTION_STOP = "com.signal.receiver.action.CALLREC_STOP"
        const val EXTRA_REC_ID = "extra.callrec.rec_id"
        const val EXTRA_STARTED_AT = "extra.callrec.started_at"
        const val NOTIF_ID = 2006
    }

    override fun onCreate() {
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
                if (isRecording) return START_NOT_STICKY // already on this call
                isRecording = true
                recordJob = lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        startRecording(recId, startedAt)
                    } catch (t: Throwable) {
                        Log.e(TAG, "recording $recId died: ${t.message}")
                        finalizeEntry(recId, startedAt, elapsedMs = 0L, silent = true)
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

    private suspend fun startRecording(recId: String, startedAt: Long) {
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
        val entered = ForegroundGate.enter(
            this, NOTIF_ID, buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
        )
        if (!entered) {
            Log.w(TAG, "typed FGS refused — recording with reduced survival")
        }

        acquireWakeLock()
        currentRecId = recId
        currentStartedAt = startedAt
        currentSource = CallRecSources.next(
            runCatching {
                SignalApp.get(this).settingsStore.data.first().callRecSource
            }.getOrNull() ?: ""
        )
        maxAmplitude = 0
        tempFile = CallRecStore.createAudioFile(this, recId)

        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            r.setAudioSource(CallRecSources.audioSourceConst(currentSource))
            r.setOutputFormat(MediaRecorder.OutputFormat.AMR_WB)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_WB)
            r.setOutputFile(tempFile?.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            isRecording = true
            Log.i(TAG, "recording call $recId (source=$currentSource)")
        } catch (e: Exception) {
            Log.e(TAG, "recorder start failed (source=$currentSource): ${e.message}")
            runCatching { r.release() }
            isRecording = false
            finalizeEntry(recId, startedAt, elapsedMs = 0L, silent = true)
            stopSelf()
            return
        }

        // Amplitude sampler + duration cap. Runs on IO; every iteration is
        // guarded — a sampler crash must never kill a live recording.
        samplerJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive && isRecording) {
                delay(Constants.CALLREC_AMPLITUDE_POLL_MS)
                val cur = recorder ?: break
                runCatching {
                    val a = cur.maxAmplitude
                    if (a > maxAmplitude) maxAmplitude = a
                }
                val elapsed = System.currentTimeMillis() - currentStartedAt
                if (elapsed >= Constants.CALLREC_MAX_DURATION_SEC * 1000L) {
                    Log.i(TAG, "recording $recId hit the ${Constants.CALLREC_MAX_DURATION_SEC / 3600} h safety cap")
                    stopRecordingAndFinalize()
                    break
                }
            }
        }
    }

    // ------------------------------------------------------------ finalize

    fun stopRecordingAndFinalize() {
        if (!isRecording) {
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
        val elapsedMs = System.currentTimeMillis() - startedAt
        val silent = maxAmplitude < Constants.CALLREC_SILENT_AMPLITUDE
        finalizeEntry(recId, startedAt, elapsedMs, silent, stoppedCleanly)
        releaseWakeLock()
        stopSelf()
    }

    /** Persist the meta (CallLog-matched), pin/rotate the audio source and
     *  hand the file to the upload queue. */
    private fun finalizeEntry(
        recId: String,
        startedAt: Long,
        elapsedMs: Long,
        silent: Boolean,
        stoppedCleanly: Boolean = true,
    ) {
        val app = SignalApp.get(this)
        val audio = tempFile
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
            runCatching {
                val since = startedAt - 3_000L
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
                    if (c.moveToFirst()) {
                        number = c.getString(0) ?: ""
                        name = c.getString(1) ?: ""
                        logDur = c.getLong(3)
                        dir = when (c.getInt(4)) {
                            CallLog.Calls.INCOMING_TYPE -> "in"
                            CallLog.Calls.OUTGOING_TYPE -> "out"
                            else -> "unknown"
                        }
                    }
                }
            }
        }

        val durSec = if (logDur > 0) logDur else (elapsedMs / 1000L)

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
                src = currentSource,
            )
            val stored = CallRecStore.finalize(this, entry)
            if (stored) {
                Log.i(
                    TAG,
                    "call $recId finalized: dir=$dir dur=${durSec}s silent=$silent " +
                        "src=$currentSource bytes=${audio.length()}"
                )
                // Source policy: pin what WORKS, rotate past what the ROM
                // mutes — the next call tries the next source in the chain.
                app.appScope.launch {
                    runCatching {
                        app.settingsStore.setCallRecSource(
                            if (silent) CallRecSources.rotate(currentSource) else currentSource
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

        currentRecId = null
        tempFile = null
    }

    // ------------------------------------------------------------- plumbing

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::CallRec",
        ).apply {
            acquire(Constants.CALLREC_MAX_DURATION_SEC * 1000L + 300_000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    override fun onDestroy() {
        samplerJob?.cancel()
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
