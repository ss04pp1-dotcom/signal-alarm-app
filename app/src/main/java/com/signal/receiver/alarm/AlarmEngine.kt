package com.signal.receiver.alarm

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.signal.receiver.model.Signal
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.Constants

/**
 * Thin facade for triggering and stopping alarms.
 *
 * UI components (HomeScreen "Test Alarm" button, AlarmActivity STOP button,
 * Settings screen, signal handler) all go through here so the wiring for
 * foreground service start + intent extras lives in one place.
 *
 * This is intentionally a non-Coroutine, plain-old-object API: callers
 * frequently use it from button onClick handlers where we don't want the
 * caller to manage a scope.
 */
class AlarmEngine(
    private val context: Context,
    val settingsStore: SettingsStore,
) {

    /** Lazy singletons so the service can share the same instances. */
    val audioManager: AlarmAudioManager by lazy { AlarmAudioManager(context) }
    val vibrationManager: VibrationManager by lazy { VibrationManager(context) }

    /** Start the alarm for a real (received) signal. */
    fun startForSignal(signal: Signal) {
        val intent = baseStartIntent(signal).apply {
            action = Constants.ACTION_START_ALARM
            removeExtra(Constants.EXTRA_TEST)
        }
        // v1.23.44 (trio audit AL-1): stamp the dispatch so the pending-stop
        // latch arms ONLY for a stop that can actually land on something
        // (see AlarmService.notePendingStop).
        AlarmService.noteStartDispatch()
        ContextCompat.startForegroundService(context, intent)
    }

    /** Start the alarm for a local TEST — does not contact Firebase. */
    fun startForTest() {
        val testSignal = Signal(
            signalId = "test_${System.currentTimeMillis()}",
            type = com.signal.receiver.model.SignalType.both,
            title = "TEST ALARM",
            message = "This is a local test. Tap STOP to silence.",
            sender = "Local",
            createdAt = System.currentTimeMillis(),
            targetDeviceId = "",
        )
        val intent = baseStartIntent(testSignal).apply {
            action = Constants.ACTION_START_ALARM
            putExtra(Constants.EXTRA_TEST, true)
        }
        // v1.23.44 (trio audit AL-1): same dispatch stamp as startForSignal.
        AlarmService.noteStartDispatch()
        ContextCompat.startForegroundService(context, intent)
    }

    /** Stop any running alarm immediately. */
    fun stop() {
        // v1.22.25 (audit 1.2): routine teardown signals (stop live audio /
        // realtime / file / location) used to cold-start the alarm service
        // just to be told to stop — flashing a CHANNEL_ALARM notification
        // for a fraction of a second and, on the Android 12+ fallback-listener
        // path, bouncing through the overlay trampoline for nothing. Only
        // dispatch the stop when there IS something to stop: a ringing alarm
        // or an armed snooze.
        //
        // v1.23.12 (audit 4): BUT that guard had a hole — a STOP landing in
        // the window between startForSignal() dispatching
        // startForegroundService() and the service setting _running=true
        // (several hundred ms) saw "nothing to stop" and DROPPED the
        // command; the siren then rang to its 5-min cap while the owner
        // tapped a dead STOP button. stop() now ALSO records a timestamped
        // pending-stop latch, and startAlarm() consumes a FRESH one (<=10 s,
        // SCOPED to the alarm that was ringing — v1.23.32 audit H-11) before
        // the siren ever starts. In-memory only — it covers the
        // startup race, not process death (the PERSISTED snooze flag covers
        // that half; see AlarmService).
        AlarmService.notePendingStop()
        if (!AlarmService.needsStop(context)) return
        // Send a stop intent to the service.
        val stopIntent = Intent(context, AlarmService::class.java).apply {
            action = Constants.ACTION_STOP_ALARM
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, stopIntent)
        } else {
            context.startService(stopIntent)
        }
    }

    /**
     * Snooze the running alarm (re-fires after SNOOZE_DURATION_MS).
     *
     * v1.23.44 (trio audit AL-5): [payload] carries the calling screen's
     * alarm extras. A COLD-service snooze (service dead, the AlarmActivity
     * still up — its SNOOZE button is the only snooze caller) used to land
     * on a FRESH instance where currentSignal==null, so the re-fire rang as
     * a generic "ALARM" with an EMPTY signalId (a later remote STOP / status
     * write then targeted a ghost) and a stale TEST marker. The payload now
     * rides this intent through to the re-fire PI (see
     * AlarmService.signalFromSnoozeExtras).
     */
    fun snooze(payload: Intent? = null) {
        val snoozeIntent = Intent(context, AlarmService::class.java).apply {
            action = Constants.ACTION_SNOOZE_ALARM
            // v1.23.44 (AL-5): the full alarm payload, mirroring
            // baseStartIntent / AlarmActionReceiver.PAYLOAD_EXTRAS.
            listOf(
                Constants.EXTRA_SIGNAL_ID,
                Constants.EXTRA_TITLE,
                Constants.EXTRA_MESSAGE,
                Constants.EXTRA_SIGNAL_TYPE,
                Constants.EXTRA_SENDER,
            ).forEach { key ->
                payload?.getStringExtra(key)?.let { putExtra(key, it) }
            }
            val ts = payload?.getLongExtra(Constants.EXTRA_TIMESTAMP, -1L) ?: -1L
            if (ts > 0) putExtra(Constants.EXTRA_TIMESTAMP, ts)
            if (payload?.getBooleanExtra(Constants.EXTRA_TEST, false) == true) {
                putExtra(Constants.EXTRA_TEST, true)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, snoozeIntent)
        } else {
            context.startService(snoozeIntent)
        }
    }

    private fun baseStartIntent(signal: Signal): Intent =
        Intent(context, AlarmService::class.java).apply {
            putExtra(Constants.EXTRA_SIGNAL_ID, signal.signalId)
            putExtra(Constants.EXTRA_SIGNAL_TYPE, signal.type.name)
            putExtra(Constants.EXTRA_TITLE, signal.title)
            putExtra(Constants.EXTRA_MESSAGE, signal.message)
            putExtra(Constants.EXTRA_SENDER, signal.sender)
            putExtra(Constants.EXTRA_TIMESTAMP, signal.createdAt)
        }
}
