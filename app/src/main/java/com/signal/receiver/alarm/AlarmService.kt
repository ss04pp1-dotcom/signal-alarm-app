package com.signal.receiver.alarm

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.getSystemService
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalType
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.receiver.AlarmActionReceiver
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.ui.alarm.AlarmActivity
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Constants
import com.signal.receiver.util.ForegroundGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that drives the alarm while the user is being alerted.
 *
 * Why a foreground service:
 *  - The alarm must continue playing even when the app is in the background
 *    or the screen is off. A foreground service, with a sticky notification,
 *    is the only Android-blessed way to keep audio + vibration running
 *    indefinitely without the OS killing us under Doze.
 *  - The foreground service type is "mediaPlayback" so on Android 14+ the
 *    runtime still allows us to play audio while in the background.
 *
 * Lifecycle:
 *  - startForegroundService(Intent) → onStartCommand with START_ALARM action
 *  - We immediately call startForeground with the alarm notification. The
 *    notification carries a full-screen intent that launches AlarmActivity,
 *    plus a STOP action button.
 *  - Audio + vibration run until STOP_ALARM or SNOOZE_ALARM is received
 *    (from the activity button, the notification button, or a broadcast).
 *  - On STOP, we release audio, cancel vibration, cancel the notification,
 *    and stopSelf() — the service terminates and the user sees nothing.
 *
 * Concurrency: the service holds a wake lock so the CPU does not go to sleep
 * mid-alarm. Released in stop().
 */
class AlarmService : LifecycleService() {

    private val tag = "AlarmService"
    private lateinit var audio: AlarmAudioManager
    private lateinit var vibration: VibrationManager
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var settingsStore: SettingsStore

    private var wakeLock: PowerManager.WakeLock? = null
    private var currentSignal: Signal? = null

    // v1.22.25 (audit 1.7): the settings-load coroutine in startAlarm was
    // fire-and-forget — an ACTION_STOP arriving inside its suspension window
    // finished first, then the continuation started audio/vibration AFTER
    // the service had already stopped. Track it so stop paths can cancel it.
    private var startJob: Job? = null

    // v1.22.25 (audit 1.1): the auto-stop safety clock (see
    // scheduleAutoStop).
    private val mainHandler = Handler(Looper.getMainLooper())
    private var autoStopRunnable: Runnable? = null

    // v1.23.42 (owner request "stop button kete gele alarm o bondho hoye
    // jabe"): the KID stop-UI relaunch ladder's tick, posted on the same
    // main handler as the auto-stop clock. Null while no ladder runs.
    private var kidStopUiRunnable: Runnable? = null

    // Exposed for testing/inspector.
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    companion object {
        @Volatile private var instance: AlarmService? = null

        // True while a snooze re-fire is scheduled in AlarmManager but has
        // not yet been consumed by a START (see snoozeAlarm /
        // cancelScheduledSnooze).
        @Volatile private var snoozeArmed = false
    /** v1.23.33 (audit M-48): the running alarm's TEST-ness (snooze PI). */
    @Volatile private var currentIsTest = false

        private fun isRunning(): Boolean = instance?._running?.value == true

        // ------------------------------------------------------------------
        // v1.23.12 (audit 4): PENDING-STOP latch — the startup-race half of
        // the "early STOP was dropped" fix. AlarmEngine.stop() records a
        // timestamp even when there is nothing to stop yet; startAlarm()
        // consumes a FRESH one (<=10 s, signal-scoped — v1.23.32 audit
        // H-11) before the siren ever starts.
        // ------------------------------------------------------------------
        @Volatile private var pendingStopAtMs = 0L

        // v1.23.32 (audit H-11): the latch is now SCOPED to the alarm that
        // was ringing when the stop landed (null when nothing rang — the
        // pure startup-race case). Unscoped, every successful STOP left
        // the latch armed for the whole window and the NEXT alarm inside
        // it was silently eaten (startAlarm consumed a stop that was never
        // meant for it).
        @Volatile private var pendingStopTargetId: String? = null

        // v1.23.32 (audit H-11): 60 s was ~100x the startup race this latch
        // exists to cover (startForegroundService dispatch ->
        // onStartCommand, sub-second). 10 s stays generous and stops a
        // stale latch from swallowing fresh alarms.
        private const val PENDING_STOP_FRESH_MS = 10_000L

        /** v1.23.44 (trio audit AL-1): the START-dispatch stamp. The
         *  latch below used to arm UNCONDITIONALLY — with nothing ringing
         *  and no START in flight it armed a NULL-target latch, and
         *  consumePendingStop() reads a null target as "the startup
         *  race", so the NEXT real alarm inside the 10 s window was
         *  silently swallowed and acked "delivered" (the "alarm májhé
         *  májhé bajé na" shape: a failed IDENTIFY's auto-stop, or an
         *  untagged teardown STOP, followed by an ALARM within 10 s).
         *  The latch now arms ONLY when a stop can actually land on
         *  something: a ringing alarm, or a START dispatched within the
         *  last ~15 s — the true startup race (sub-second normally;
         *  generous for a frozen ROM). */
        @Volatile private var lastStartDispatchAtMs = 0L

        /** v1.23.44 (AL-1): sits above the 10 s freshness window so a
         *  stop pressed right after a dispatch stays covered by the
         *  latch until the START's own onStartCommand consumes it. */
        private const val RECENT_START_DISPATCH_MS = 15_000L

        /** v1.23.44 (AL-1): a START is about to be dispatched (engine /
         *  receiver funnels) — a stop landing in the dispatch gap is the
         *  startup race this latch exists for. */
        fun noteStartDispatch() {
            lastStartDispatchAtMs = SystemClock.elapsedRealtime()
        }

        /** Record that the owner asked for a stop RIGHT NOW — consumed by
         *  the next START if it lands inside the startup race window.
         *  v1.23.44 (AL-1): armed only when it can bite something (see
         *  lastStartDispatchAtMs); a stop with nothing running and nothing
         *  in flight is dropped — exactly the case the needsStop() guard
         *  right after it in AlarmEngine.stop() already skips the service
         *  cold-start for. */
        fun notePendingStop() {
            if (!isRunning() &&
                SystemClock.elapsedRealtime() - lastStartDispatchAtMs >
                    RECENT_START_DISPATCH_MS
            ) {
                return
            }
            pendingStopAtMs = SystemClock.elapsedRealtime()
            pendingStopTargetId =
                if (isRunning()) instance?.currentSignal?.signalId else null
        }

        /** The stop has been DELIVERED for real — drop the latch so it can
         *  never swallow a later, unrelated alarm. */
        fun clearPendingStop() {
            pendingStopAtMs = 0L
            pendingStopTargetId = null
        }

        /** Consume + report a FRESH (<=10 s) pending stop aimed at
         *  [startingSignalId] (or at nothing — the startup race). */
        fun consumePendingStop(startingSignalId: String?): Boolean {
            val at = pendingStopAtMs
            if (at == 0L) return false
            val target = pendingStopTargetId
            pendingStopAtMs = 0L
            pendingStopTargetId = null
            if (SystemClock.elapsedRealtime() - at > PENDING_STOP_FRESH_MS) return false
            if (target != null && startingSignalId != null &&
                target != startingSignalId
            ) {
                return false
            }
            return true
        }

        // ------------------------------------------------------------------
        // v1.23.12 (audit 15): the armed-snooze flag is PERSISTED. Process
        // death between snooze and re-fire used to reset the static, so
        // (a) a remote STOP in that window saw needsStop()==false and was
        // dropped, while (b) the AlarmManager re-fire still rang later with
        // no cancel-guard. A tiny prefs file survives the kill; a freshness
        // window (snooze + slack) keeps a stale flag from ever blocking a
        // later alarm. The re-fire PendingIntent itself is cancelled by the
        // STOP path (cancelScheduledSnooze matches on intent + requestCode).
        // ------------------------------------------------------------------
        private const val SNOOZE_PREFS = "alarm_snooze_state"
        private const val KEY_SNOOZE_ARMED_AT = "armedAtMs"
        private const val KEY_SNOOZE_SIGNAL_ID = "signalId"
        // Round 2 fix (alarm#1): marks a snooze armed through the INEXACT
        // setAndAllowWhileIdle path (no SCHEDULE_EXACT_ALARM grant) — the
        // freshness window below must cover Doze's deferral of that path.
        private const val KEY_SNOOZE_INEXACT = "inexact"

        /** Round 2 fix (alarm#1): generous Doze/OEM allowance for an inexact
         *  re-fire (allow-while-idle is rate-limited ~1/9 min and OEM ROMs
         *  defer further) — better a stale-but-live flag than a dropped
         *  remote STOP. */
        private const val SNOOZE_INEXACT_SLACK_MS = 15 * 60_000L

        // Round 2 fix (alarm#low7, accepted+documented): this is a DELIBERATE
        // synchronous SharedPreferences read on the caller's thread — the
        // snooze bookkeeping is consulted from startAlarm / needsStop /
        // cancelScheduledSnooze, several of which run on the MAIN thread.
        // The file holds two/three keys, so the first (only) load is a tiny
        // XML read; moving it off-main would mean a suspend API threading
        // through UI button handlers and the service start path for a
        // sub-millisecond read. ANR risk accepted and documented here.
        private fun snoozePrefs(ctx: Context): SharedPreferences =
            ctx.getSharedPreferences(SNOOZE_PREFS, Context.MODE_PRIVATE)

        private fun persistSnoozeArmed(ctx: Context, signalId: String, inexact: Boolean) {
            snoozePrefs(ctx).edit()
                .putLong(KEY_SNOOZE_ARMED_AT, System.currentTimeMillis())
                .putString(KEY_SNOOZE_SIGNAL_ID, signalId)
                .putBoolean(KEY_SNOOZE_INEXACT, inexact)
                .apply()
        }

        private fun clearPersistedSnooze(ctx: Context) {
            snoozePrefs(ctx).edit().clear().apply()
        }

        /** True while a snooze re-fire is (or was) scheduled — freshness
         *  bounded; a stale flag is cleared and ignored.
         *  Round 2 fix (alarm#1): the window now depends on HOW the re-fire
         *  was armed. The old fixed 5 min + 2 min assumed an EXACT alarm;
         *  on the inexact path (no SCHEDULE_EXACT_ALARM grant —
         *  setAndAllowWhileIdle) Doze can push the re-fire past it, the
         *  flag was then cleared as stale, and the owner's remote STOP saw
         *  needsStop()==false and was silently dropped while the delayed
         *  PendingIntent still rang the phone. An inexact snooze keeps the
         *  flag alive across a generous Doze/OEM allowance; the stale-flag
         *  cost stays bounded (a routine stop cold-starts this service for
         *  a no-op cancel + a brief SILENT contract notification). */
        private fun snoozePossiblyArmed(ctx: Context): Boolean {
            val prefs = snoozePrefs(ctx)
            val at = prefs.getLong(KEY_SNOOZE_ARMED_AT, 0L)
            if (at == 0L) return false
            val slack = if (prefs.getBoolean(KEY_SNOOZE_INEXACT, false))
                SNOOZE_INEXACT_SLACK_MS else 120_000L
            if (System.currentTimeMillis() - at >
                Constants.SNOOZE_DURATION_MS + slack
            ) {
                clearPersistedSnooze(ctx)
                return false
            }
            return true
        }

        /**
         * v1.22.25 (audit 1.2): whether dispatching ACTION_STOP_ALARM would
         * actually stop anything — the ringing alarm OR an armed snooze
         * (in-memory OR persisted-across-process-death, audit 15).
         * AlarmEngine.stop() consults this so a routine SignalType.stop
         * (live audio / realtime / file / location teardown) never
         * cold-starts this service just to be told to stop, which flashed a
         * CHANNEL_ALARM notification for a fraction of a second (and on the
         * Android 12+ fallback-listener path bounced through the overlay
         * trampoline for nothing).
         */
        fun needsStop(context: Context): Boolean =
            isRunning() || snoozeArmed || snoozePossiblyArmed(context)
    }

    override fun onCreate() {
        super.onCreate()
        val app = (application as SignalApp)
        audio = app.alarmEngine.audioManager
        vibration = app.alarmEngine.vibrationManager
        notificationHelper = app.notificationHelper
        settingsStore = app.settingsStore
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        intent ?: run {
            // Service was restarted by the system; no signal attached. We can't
            // continue without a signal payload — stop.
            // v1.23.69 (stability round): a sticky restart after a mid-dispatch
            // process death still carries the startForegroundService() contract —
            // stopping without ever calling startForeground() crashes the whole
            // app (RemoteServiceException), the exact class ForegroundGate exists
            // to kill. LocationService's null-intent branch already did this.
            satisfyForegroundContract()
            stopSelfSafely()
            return START_NOT_STICKY
        }
        when (intent.action) {
            Constants.ACTION_START_ALARM -> startAlarm(intent)
            // v1.22.25 (audit 1.5): a STOP must also kill an ARMED snooze —
            // it used to leave the 5-minute re-fire scheduled, so a remotely
            // stopped alarm rang again.
            Constants.ACTION_STOP_ALARM -> {
                // v1.23.32 (audit H-11): the stop has now been DELIVERED —
                // drop the pending-stop latch too, or it stays armed and
                // eats the next alarm inside the window.
                clearPendingStop()
                satisfyForegroundContract()
                cancelScheduledSnooze()
                stopSelfSafely()
            }
            // v1.22.3 (audit H6): a fresh-service snooze (AlarmActivity up,
            // service killed, user taps SNOOZE -> startForegroundService)
            // skipped the contract satisfaction the STOP/default branches
            // already had — ForegroundServiceDidNotStartInTimeException
            // crash, the exact crash this helper exists to prevent.
            Constants.ACTION_SNOOZE_ALARM -> { satisfyForegroundContract(); snoozeAlarm(intent) }
            else -> { satisfyForegroundContract(); stopSelfSafely() }
        }
        // Round 2 fix (alarm#low1): START_NOT_STICKY. A sticky restart after
        // process death arrives with a NULL intent, which the branch above
        // can only satisfy-contract + stop — pure churn (a notification
        // flash per death). The alarm payload is unrecoverable anyway; the
        // snooze re-fire / FCM paths are the real recovery drivers.
        return START_NOT_STICKY
    }

    /**
     * STOP / SNOOZE / unknown actions arrive through startForegroundService()
     * (see AlarmEngine). If the service was NOT already in the foreground,
     // stopping without ever calling startForeground() makes the system crash
     * the whole app ("did not then call Service.startForeground()"). This
     * satisfies the contract with a mediaPlayback-typed entry (matching the
     * ringing alarm's own FGS type; FOREGROUND_SERVICE_MEDIA_PLAYBACK is an
     * install-time permission) that lives for a fraction of a second before
     * the service stops — ForegroundGate falls back to the zero-runtime-
     * permission dataSync type if the typed entry is rejected.
     * Round 2 fix (alarm#low2): the doc used to claim a "zero-permission
     * dataSync entry" while the code has always passed MEDIA_PLAYBACK —
     * the comment now matches the code (which is correct as-is).
     */
    private fun satisfyForegroundContract() {
        if (_running.value) return // already foreground from startAlarm()
        ForegroundGate.enter(
            this, Constants.NID_ALARM_FOREGROUND,
            notificationHelper.buildAlarmForegroundForService(
                Signal(
                    signalId = "_stop", type = SignalType.stop,
                    title = "", message = "", sender = null,
                    createdAt = 0L, targetDeviceId = "",
                ),
                isTest = false,
                // Round 2 fix (alarm#low3): the contract notification lives
                // <1 s and is NEVER the ringing alarm — its full-screen
                // intent (cold STOP/SNOOZE entry with the screen off) could
                // flash AlarmActivity for a moment on the owner's phone.
                // Suppress it; only a ringing alarm takes over the screen.
                withFullScreenIntent = false,
            ),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
    }

    private fun startAlarm(intent: Intent) {
        // A START consumes any armed snooze (this IS the re-fire, or a fresh
        // alarm superseding one) — in-memory AND persisted (audit 15).
        // v1.23.69 (stability round): CONSUME means CANCEL the armed
        // PendingIntent too. The old code only flipped the flag + cleared
        // the persisted twin — the AlarmManager entry survived, so after
        // (1) alarm A rings and is snoozed [PI_A armed for +5 min],
        // (2) a fresh alarm B STARTs [the record of A is erased here],
        // (3) the owner STOPs [cancelScheduledSnooze can no longer name
        // A], PI_A still fired 5 minutes later: a stopped phone re-rang a
        // dead alarm with no bookkeeping left to explain it.
        // AlarmManager.cancel matches on action + component + request
        // code — NOT extras — so rebuilding the PI for the REMEMBERED id
        // cancels the armed entry (blank persisted id = the legacy slot).
        runCatching {
            val supersededId = snoozePrefs(this)
                .getString(KEY_SNOOZE_SIGNAL_ID, null)?.takeIf { it.isNotBlank() } ?: ""
            getSystemService<android.app.AlarmManager>()?.cancel(
                AlarmActionReceiver.pendingIntent(
                    this, Constants.ACTION_START_ALARM, signalId = supersededId
                )
            )
        }
        snoozeArmed = false
        clearPersistedSnooze(this)
        // v1.23.12 (audit 4): a STOP that raced this service's startup was
        // latched by AlarmEngine.stop() — honor a FRESH one BEFORE the siren
        // starts: the owner already changed their mind, so satisfy the FGS
        // contract and leave quietly instead of ringing to the 5-min cap.
        // v1.23.32 (audit H-11): the latch is signal-scoped — only a stop
        // aimed at THIS alarm (or at nothing, the startup race) can
        // silence it; a stale stop from an earlier alarm no longer does.
        val startingSignalId = intent.getStringExtra(Constants.EXTRA_SIGNAL_ID)
            ?: "local_${System.currentTimeMillis()}"
        if (consumePendingStop(startingSignalId)) {
            Log.i(tag, "pending STOP consumed before the siren started — not ringing")
            satisfyForegroundContract()
            stopSelfSafely()
            return
        }
        // Round 2 fix (alarm#5): _running flips true HERE — it used to be
        // set ~100 lines below, after the ForegroundGate entry + notification
        // build + start-job launch. A remote STOP (the FCM handler runs on a
        // different thread) landing inside that gap saw needsStop()==false —
        // and its pending-stop latch had already been consumed at the top of
        // startAlarm — so the STOP was dropped and the siren rang to its
        // 5-min cap. From here on a STOP sees a running alarm and is
        // dispatched; its onStartCommand queues behind this one on the main
        // thread and tears the freshly-started siren down. Every later
        // early-exit (!entered) still routes through stopSelfSafely(), which
        // resets _running.
        _running.value = true
        val signal = Signal(
            signalId = startingSignalId,
            type = SignalType.fromWire(intent.getStringExtra(Constants.EXTRA_SIGNAL_TYPE))
                ?: SignalType.alarm,
            title = intent.getStringExtra(Constants.EXTRA_TITLE) ?: getString(R.string.alarm_title),
            message = intent.getStringExtra(Constants.EXTRA_MESSAGE) ?: "",
            sender = intent.getStringExtra(Constants.EXTRA_SENDER),
            createdAt = intent.getLongExtra(Constants.EXTRA_TIMESTAMP, System.currentTimeMillis()),
            targetDeviceId = "", // local start — no device id needed
        )
        currentSignal = signal
        val isTest = intent.getBooleanExtra(Constants.EXTRA_TEST, false)
        // v1.23.33 (audit M-48): the snooze PI carries the test marker —
        // a snoozed TEST alarm used to re-fire as a REAL one.
        currentIsTest = isTest

        // Acquire wake lock for the duration of the alarm.
        acquireWakeLock()

        // Start foreground officially with mediaPlayback service type.
        // The notification carries the full-screen intent that launches
        // AlarmActivity. This is the canonical pattern on Android 14+.
        // ForegroundGate falls back to dataSync if the typed entry is rejected,
        // so a startForeground failure can never crash the app.
        val n = notificationHelper.buildAlarmForegroundForService(signal, isTest)
        val entered = ForegroundGate.enter(
            this, Constants.NID_ALARM_FOREGROUND, n,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
        if (!entered) {
            Log.e(tag, "startForeground failed — stopping instead of crashing")
            stopSelfSafely()
            return
        }

        // Run audio + vibration. Tracked (audit 1.7) so stop paths can
        // cancel a start that is still suspended on the settings read.
        // v1.23.44 (trio audit AL-2): the previous START's job used to be
        // ORPHANED here — the field was overwritten without a cancel, so
        // a replacement START(B) arriving while job(A) was still suspended
        // on the cold settings read left A un-cancelled: the later STOP
        // cancelled only B (the field), A then resumed AFTER the teardown
        // and fired audio.start() past a dead service — an unstoppable
        // siren with no notification / auto-stop / kid stop UI until
        // process death. Cancel A before arming B; and after every
        // suspension the job re-checks _running so no late continuation
        // can outlive a stop either way.
        startJob?.cancel()
        startJob = null
        startJob = lifecycleScope.launch {
            // Round 2 fix (alarm#6): DataStore's .first() is NOT
            // exception-free (IOException on a failed read, CorruptionException
            // on a damaged file) and lifecycleScope carries no CrashGuard
            // handler — unguarded, a read failure killed this coroutine and
            // the process mid-start: FGS + wakelock up, siren never fired.
            // Degrade to defaults (system default sound ladder, vibration on)
            // so the alarm still rings when its settings cannot be read.
            val settings = runCatching { settingsStore.data.first() }.getOrNull()
            // v1.22.3 (audit correctness): the persisted Alarm Volume setting
            // is finally APPLIED (it used to be ignored — every alarm forced
            // MAX regardless of the Settings slider).
            // Round 2 fix (alarm#4, doc): SUPERSEDED by the v1.23.55 owner
            // rule (see AlarmAudioManager.applyAlarmStreamVolume) — the
            // volume argument is passed through for call-site compatibility
            // but the alarm stream is forced to MAX regardless; the Settings
            // slider that writes alarmVolume is a known dead control.
            // v1.23.33 (kid ANR batch): the siren ladder — the RingtoneManager
            // provider query plus up to three SYNCHRONOUS MediaPlayer.prepare()
            // candidates — used to run on this service's MAIN dispatcher (the
            // classic frozen-siren ANR on a slow/cold provider). It runs on IO
            // now; vibration stays inline (one binder call).
            withContext(Dispatchers.IO) {
                // v1.23.44 (AL-2): re-check after the suspension window —
                // a stop that raced this start must never be overridden by
                // a late audio.start.
                if (!_running.value) return@withContext
                audio.start(settings?.alarmSoundUri?.ifBlank { null }, settings?.alarmVolume ?: 100)
            }
            // v1.23.44 (AL-2): same guard for the inline half.
            if (_running.value) vibration.start(settings?.vibrationEnabled ?: true)
        }
        // v1.22.25 (audit 1.1): arm the safety cap.
        scheduleAutoStop()
        // v1.22.26 (user request "let the kid stop it"): on KID builds the
        // siren must be silence-able ON DEVICE. The v1.22.6 stealth contract
        // keeps POST_NOTIFICATIONS off (granting it would surface every
        // silent capture FGS in the shade), so on Android 13+ the
        // notification's STOP action is invisible — the ringing itself now
        // brings up the full-screen stop UI.
        // v1.23.42: that launch is a LADDER now (see startKidStopUiLoop) —
        // the kid dismissing the screen (HOME, a launcher swipe) can no
        // longer leave the siren ringing with no visible stop button.
        if (AppMode.KID) startKidStopUiLoop()
    }

    /**
     * v1.22.26 (user request): KID builds ring with NO visible notification
     * on Android 13+ (POST_NOTIFICATIONS deliberately ungranted — see the
     * v1.22.6 note in NativePermissionChain), which left the holder no
     * on-device way to silence the siren; only the owner's remote STOP or
     * the 5-minute auto-stop ended it. The ringing alarm brings up the
     * AlarmActivity stop UI directly from this foreground service:
     *
     *  - Overlay ("Display over other apps") is a hard kid-onboarding step,
     *    and an overlay-holding app is exempt from the Android 10+
     *    background-activity-start restriction, so the launch is legal even
     *    with the screen off / phone locked (AlarmActivity is showWhenLocked
     *    + turnScreenOn, so the kid can stop it without unlocking).
     *  - No overlay (holder skipped the step) -> no UI; the 5-minute
     *    [Constants.ALARM_AUTO_STOP_MS] cap remains the safety net, and the
     *    STOP notification still covers Android <= 12 phones where it needs
     *    no runtime permission.
     *  - While the siren blares, stealth is already moot — the kid HEARS it.
     *    The UI carries no snooze (the kid must not re-arm the siren).
     *
     * v1.23.42 (owner request "stop button kete gele alarm o bondho hoye
     * jabe — stop button na thakle kokhono kono vabei alarm bajbe na"):
     * the ONE-SHOT launch is now a RE-LAUNCH LADDER — every
     * [Constants.KID_STOP_UI_RELAUNCH_MS] while [_running] is true, the
     * screen is re-launched (singleInstance = the existing instance is
     * simply brought forward / refreshed). The kid pressing HOME (or any
     * other dismissal) can no longer leave the siren ringing with no stop
     * button in reach: the button is back within ~2 s until the alarm is
     * actually STOPPED. This also retires the v1.22.26 back-gesture-stops
     * design: the stop UI is no longer strandable, so back no longer needs
     * to double as a stop (AlarmActivity swallows it on the kid UI).
     * Screen-off ticks are skipped (PowerManager.isInteractive) — the
     * siren itself keeps playing from this service either way, and the
     * next interactive tick covers the screen the moment it wakes.
     */
    private fun startKidStopUiLoop() {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(tag, "Kid stop UI skipped — no overlay permission (5-min auto-stop remains the net)")
            return
        }
        stopKidStopUiLoop()
        val r = object : Runnable {
            override fun run() {
                if (!_running.value) return
                val sig = currentSignal ?: return
                val pm = getSystemService<PowerManager>()
                if (pm?.isInteractive != false) launchKidStopUi(sig)
                mainHandler.postDelayed(this, Constants.KID_STOP_UI_RELAUNCH_MS)
            }
        }
        kidStopUiRunnable = r
        r.run() // first tick now (the v1.22.26 single-shot launch), then ~2 s
    }

    /** v1.23.42: stand the ladder down — every path that ends the ringing
     *  (STOP delivered, snooze armed, auto-stop cap, service death) must
     *  stop re-launching the kid stop UI, or a stopped alarm would keep
     *  yanking the screen up. */
    private fun stopKidStopUiLoop() {
        kidStopUiRunnable?.let { mainHandler.removeCallbacks(it) }
        kidStopUiRunnable = null
    }

    private fun launchKidStopUi(signal: Signal) {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(tag, "Kid stop UI skipped — no overlay permission (5-min auto-stop remains the net)")
            return
        }
        val intent = Intent(this, AlarmActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(Constants.EXTRA_SIGNAL_ID, signal.signalId)
            putExtra(Constants.EXTRA_SIGNAL_TYPE, signal.type.name)
            putExtra(Constants.EXTRA_TITLE, signal.title)
            putExtra(Constants.EXTRA_MESSAGE, signal.message)
            putExtra(Constants.EXTRA_TIMESTAMP, signal.createdAt)
            putExtra(Constants.EXTRA_KID_STOP_UI, true)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.w(tag, "Kid stop UI launch failed: ${it.message}") }
    }

    private fun snoozeAlarm(snoozeIntent: Intent? = null) {
        // Stop the sound + vibration. The service then STOPS ENTIRELY (the
        // v1.22.25 stopSelfSafely below removes the foreground notification
        // too) — the re-fire is carried by the AlarmManager PendingIntent,
        // not by a surviving notification. (Comment corrected v1.23.12:
        // it used to claim the notification stays.)
        audio.stop()
        vibration.stop()
        // Schedule a re-fire in SNOOZE_DURATION_MS via exact alarm (allowed: alarm permission).
        // The FULL signal payload rides along so the re-fired alarm keeps its
        // original title / message / type — a snoozed alarm used to ring with
        // the generic "ALARM" title and an empty message.
        // v1.23.44 (trio audit AL-5): a COLD-service snooze (fresh
        // instance, currentSignal==null — the alarm screen outlived the
        // service) reconstructs the signal from the payload the screen
        // sent along, instead of re-firing a generic "ALARM" with an
        // empty id (a later remote STOP / status then targeted a ghost)
        // and a STALE TEST marker (currentIsTest still held the previous
        // alarm's value across the cold start).
        val warm = currentSignal
        val sig = warm ?: signalFromSnoozeExtras(snoozeIntent)
        val isTest = if (warm != null) currentIsTest
            else snoozeIntent?.getBooleanExtra(Constants.EXTRA_TEST, false) ?: false
        val pending = AlarmActionReceiver.pendingIntent(
            this, Constants.ACTION_START_ALARM,
            signalId = sig?.signalId ?: "",
            title = sig?.title,
            message = sig?.message,
            signalType = sig?.type?.name,
            timestamp = sig?.createdAt ?: System.currentTimeMillis(),
            isTest = isTest,
        )
        // v1.23.33 (audit I-15): the package's ONLY `!!` — getSystemService
        // is nullable and a stub/removed service would have crashed the
        // snooze path outright. Bail out honestly instead.
        val am = getSystemService<android.app.AlarmManager>() ?: run {
            Log.w("AlarmService", "AlarmManager unavailable — cannot schedule snooze re-fire")
            stopSelfSafely()
            return
        }
        val triggerAt = System.currentTimeMillis() + Constants.SNOOZE_DURATION_MS
        // Round 2 fix (alarm#1): remember WHICH path armed the re-fire — the
        // inexact one can be deferred by Doze past the old 7-min freshness
        // window (see snoozePossiblyArmed).
        val inexact = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()
        if (inexact) {
            am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            am.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                triggerAt,
                pending,
            )
        }
        Log.i(tag, "Snoozed; will re-fire at $triggerAt")
        snoozeArmed = true
        // v1.23.42: the relaunch ladder must die with the ringing.
        stopKidStopUiLoop()
        // v1.23.12 (audit 15): persist the armed state — a process kill
        // between now and the re-fire must not strand an unstoppable ring.
        // Round 2 fix (alarm#1): the arming PATH rides along — the inexact
        // one widens the freshness window (see snoozePossiblyArmed).
        persistSnoozeArmed(this, sig?.signalId ?: "", inexact)
        cancelAutoStop()
        _running.value = false
        stopSelfSafely()
    }

    /** v1.23.44 (trio audit AL-5): rebuild the snoozed signal from the
     *  payload a COLD snooze carried (see AlarmEngine.snooze). Null when
     *  the intent carried nothing decodable — the legacy generic re-fire
     *  (and its honest local_<ts> id fallback) is then unchanged. */
    private fun signalFromSnoozeExtras(intent: Intent?): Signal? {
        if (intent == null) return null
        val id = intent.getStringExtra(Constants.EXTRA_SIGNAL_ID)
        val title = intent.getStringExtra(Constants.EXTRA_TITLE)
        if (id.isNullOrBlank() && title == null) return null
        return Signal(
            signalId = id ?: "",
            type = SignalType.fromWire(intent.getStringExtra(Constants.EXTRA_SIGNAL_TYPE))
                ?: SignalType.alarm,
            title = title ?: getString(R.string.alarm_title),
            message = intent.getStringExtra(Constants.EXTRA_MESSAGE) ?: "",
            sender = intent.getStringExtra(Constants.EXTRA_SENDER),
            createdAt = intent.getLongExtra(
                Constants.EXTRA_TIMESTAMP, System.currentTimeMillis()
            ),
            targetDeviceId = "",
        )
    }

    /**
     * v1.22.25 (audit 1.5): remove an ARMED snooze from AlarmManager.
     * AlarmManager.cancel matches on the Intent (action + component) and
     * the request code — NOT on extras — so the pending intent rebuilt
     * here cancels the one scheduled in snoozeAlarm() even though this
     * service instance never saw it (the service dies between snooze and
     * stop; a fresh instance serves the STOP).
     */
    private fun cancelScheduledSnooze() {
        snoozeArmed = false
        // v1.23.73 (audit AUD-01): read the persisted twin's id BEFORE the
        // clear — the v1.23.33 M-48 slot list read it AFTER
        // clearPersistedSnooze wiped the same file, so the persisted slot's
        // PendingIntent was NEVER cancelled: a STOP that arrived after a
        // process death cancelled only the current/legacy slots and the
        // snooze alarm re-fired five minutes later on a phone the owner
        // believed stopped.
        val persistedId = runCatching {
            snoozePrefs(this).getString(KEY_SNOOZE_SIGNAL_ID, null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        // v1.23.12 (audit 15): clear the persisted twin too — a STOP after
        // a process death must find (and cancel) the armed snooze.
        clearPersistedSnooze(this)
        val am = getSystemService<android.app.AlarmManager>() ?: return
        // v1.23.33 (audit M-48): the PI slot is per-signalId now — cancel
        // every slot this instance can name: the current signal, the
        // persisted twin's id, and the legacy empty-id slot.
        val ids = listOfNotNull(
            currentSignal?.signalId?.takeIf { it.isNotBlank() },
            persistedId,
            "",
        ).distinct()
        ids.forEach { id ->
            am.cancel(
                AlarmActionReceiver.pendingIntent(this, Constants.ACTION_START_ALARM, signalId = id)
            )
        }
    }

    /**
     * v1.22.25 (audit 1.1): the siren's hard safety cap. Kid (sold-device)
     * builds deliberately show NO alarm notification and NO full-screen
     * activity (stealth, v1.22.6/7) — when such a phone loses connectivity
     * mid-alarm there is no on-device stop path and the owner's STOP cannot
     * arrive. [Constants.ALARM_AUTO_STOP_MS] in, the service stops itself.
     * The cap sits under the 10-minute wake lock so this Handler always
     * runs with the CPU held.
     */
    private fun scheduleAutoStop() {
        cancelAutoStop()
        val r = Runnable {
            Log.i(tag, "Auto-stop safety timeout (${Constants.ALARM_AUTO_STOP_MS} ms) — stopping the siren")
            stopSelfSafely()
        }
        autoStopRunnable = r
        mainHandler.postDelayed(r, Constants.ALARM_AUTO_STOP_MS)
    }

    private fun cancelAutoStop() {
        autoStopRunnable?.let { mainHandler.removeCallbacks(it) }
        autoStopRunnable = null
    }

    private fun stopSelfSafely() {
        sendBroadcast(Intent(Constants.ACTION_ALARM_STOPPED).setPackage(packageName))
        // v1.22.25 (audit 1.7): a start still suspended on the settings read
        // must never fire audio/vibration after this point.
        startJob?.cancel()
        startJob = null
        cancelAutoStop()
        // v1.23.42: the siren is over — the kid stop UI must stop coming
        // back (the ACTION_ALARM_STOPPED broadcast above already closes any
        // screen that is up).
        stopKidStopUiLoop()
        runCatching { audio.stop() }
        runCatching { vibration.stop() }
        runCatching { wakeLock?.release() }
        wakeLock = null
        notificationHelper.cancelAlarmForeground()
        _running.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService<PowerManager>() ?: return
        // v1.17.4: dropped the ON_AFTER_RELEASE flag — it only means anything
        // for screen-brightening wake lock levels (FULL/SCREEN_*), and with
        // PARTIAL_WAKE_LOCK it is dead weight (harmless, but confusing).
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "SignalReceiver::AlarmService",
        ).apply { acquire(60_000L * 10) /* 10 minutes cap */ }
    }

    override fun onDestroy() {
        // Round 2 fix (alarm#low4): a SYSTEM-initiated destroy (OOM / OEM
        // killer mid-siren) used to skip the ACTION_ALARM_STOPPED broadcast —
        // only stopSelfSafely() sent it, so the kid stop screen (and any
        // AlarmActivity) sat on a stale "ringing" UI nothing could close.
        // _running is still true exactly when the system killed a live
        // alarm; broadcast so the screens close themselves.
        if (_running.value) {
            runCatching {
                sendBroadcast(
                    Intent(Constants.ACTION_ALARM_STOPPED).setPackage(packageName)
                )
            }
        }
        instance = null
        cancelAutoStop()
        // v1.23.42: no leaked relaunch ticks past a dead service.
        stopKidStopUiLoop()
        runCatching { audio.stop() }
        runCatching { vibration.stop() }
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        _running.value = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null // not bindable
    }
}
