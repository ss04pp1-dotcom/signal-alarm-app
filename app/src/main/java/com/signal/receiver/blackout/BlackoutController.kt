package com.signal.receiver.blackout

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.graphics.Color
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.signal.receiver.SignalApp
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * v1.23.63 BLACKOUT — kid side.
 *
 * THE OWNER'S RULE, implemented literally:
 *   "overlay abar armed — owner tule na dewa porjonto phone obbohoborjog"
 *   (once the holder touches the driven phone, the blackout ARMS:
 *    the phone stays unusable until the OWNER removes it).
 *
 * ONE full-screen true-black overlay window (TYPE_APPLICATION_OVERLAY —
 * the app's first real overlay window; the "Display over other apps"
 * grant every install already demands), TOUCHABLE, with an eat-all
 * touch listener: while ARMED, every touch below its layer is eaten —
 * the phone is unusable. A showWhenLocked BlackoutActivity covers the
 * keyguard (SystemUI renders ABOVE app overlays, so the clock/PIN pad
 * needed its own cover), and a best-effort dpm.lockNow() lands with
 * every standalone arm.
 *
 * THE HONEST CAPTURE STORY (v1.23.63 research outcome, verified against
 * AOSP): there is NO public API to exclude a window from screen
 * capture while keeping it visible — View/Window/WindowManager have no
 * setExcludeFromScreenCapture (that name is Chromium's Windows/macOS
 * API), and SurfaceControl's layer-level SKIP_SCREENSHOT is @hide. So
 * an armed phone's captures (the owner's one-shot screenshots AND the
 * live control feed) show the black overlay too. That black feed is
 * the ARM's PROOF, not a bug: the owner watches it confirm the phone
 * is locked down, and RELEASES (blackout OFF) to bring both the phone
 * and the feed back. The control session's own stealth therefore
 * stays the proven v1.22 dim-wake treatment (near-zero brightness) —
 * a black overlay during the DRIVE would blind the owner's feed along
 * with the holder, and a see-through curtain is not buildable on
 * public Android.
 *
 * HOW ARM HAPPENS:
 *  - Owner-initiated: the blackout_toggle FCM signal ("on"/"off", the
 *    callrec_toggle wire shape). The owner arms (bedtime: phone black +
 *    locked) or releases from the Monitor tab or the control screen.
 *  - Holder-initiated: ScreenshotService.onMotionEvent (kid a11y config
 *    carries flagRequestMotionEvents, API 34+; the passive-observe flag —
 *    events still reach the apps below) sees a REAL touch while a
 *    control session is live → ARM (no lockNow there: the display must
 *    stay lit so the owner's feed keeps proving the arm; the session's
 *    finally re-arms with the lock).
 *
 * SESSION INTERPLAY: a control session START lifts an armed overlay (the
 * owner regains driving; the armed FLAG survives); the finally re-arms
 * (with lockNow — the display is going dark with the session anyway).
 *
 * SLOW PATH (the phoneMuted discipline): the owner's blackoutOn device-doc
 * field is the source of truth (merge-written BEFORE the signal fires),
 * [ensure] syncs + re-asserts at every presence tick, so a toggle the
 * phone missed while offline applies within ~15 min, an OEM-purged
 * overlay heals, and a rebooted phone re-arms. The KID also publishes
 * blackoutOn=true when a touch-ARM lands while the owner's field is
 * unset (own-doc write, allowed by the rules — the identity freeze list
 * does not include it) so the owner's Monitor tab shows the real armed
 * state even without a live session.
 *
 * HONEST LIMITS (documented, not hidden):
 *  - SystemUI renders ABOVE app overlays: the notification shade's quick
 *    tiles and the power menu stay reachable-looking; the keyguard is
 *    covered by the BlackoutActivity instead. A long-press power REBOOT
 *    escapes (BootReceiver re-arms within seconds of boot). Emergency
 *    dial from the keyguard keeps working — a safety feature, not a hole.
 *  - HIDE_OVERLAY_WINDOWS apps (banking et al.) may hide app overlays
 *    over their own windows.
 *  - The touch tripwire needs Android 14+ (onMotionEvent); on older
 *    devices the manual blackout button works exactly the same, and on
 *    future platforms that drop the flagRequestMotionEvents XML value
 *    the tripwire simply goes quiet.
 *
 * Fully isolated: every entry point is wrapped; a crash here can never
 * touch the monitoring stack sharing the tick. Needs only the overlay
 * grant the setup flow already demands (checked honestly by the signal
 * handler) + the device admin for the ARM-time lockNow (best-effort —
 * an armed overlay with no admin still blocks; the lock is belt-and-
 * braces).
 */
object BlackoutController {

    private const val TAG = "BlackoutController"

    /** The visual states: no overlay, or the ARMED blackout. */
    enum class Mode { NONE, ARMED }

    @Volatile var mode: Mode = Mode.NONE
        private set

    /** Mirrors [mode] for the activity's finish watch (an ARM lifts the
     *  overlay for a control session while the armed FLAG stays true —
     *  the activity must follow the MODE, not the flag). */
    val modeFlow = MutableStateFlow(Mode.NONE)

    /** Mirrors the persisted armed flag; the slow path + UI read it. */
    val armed = MutableStateFlow(false)

    /** The kid-side ARM line the owner's control screen surfaces live. */
    const val ARM_LINE = "ctlarm"

    /**
     * All window operations are confined to this dedicated thread (the
     * callers arrive from FCM dispatch, presence ticks, the realtime
     * session coroutines and the accessibility main looper — one FIFO
     * looper keeps add/remove race-free, the patternThread lesson).
     */
    private val ctlThread = HandlerThread("blackout-ctl").apply { start() }
    private val ctlHandler = Handler(ctlThread.looper)

    /** The one overlay view. */
    @Volatile private var overlayView: View? = null

    /** Wall-clock (uptime) of the last injected gesture — the onMotionEvent
     *  correlation filter's primary timing half. */
    @Volatile private var lastInjectUptimeMs = 0L

    /** True while a control session is live (RealtimeService sets it). */
    @Volatile private var sessionActive = false

    // ------------------------------------------------------------ public

    /**
     * Apply (or clear) the blackout. Called from the blackout_toggle
     * signal handler (fast path) and from [ensure] when the device-doc
     * field disagrees with the local flag (slow path). Never throws.
     *
     * [lockNow]: standalone arms lock the display immediately (the owner
     * asked for a black, unusable phone — locking is part of that); an
     * arm landing while a control session is live does NOT lock and does
     * NOT raise the overlay over the owner's drive — the armed FLAG
     * engages fully at the session's finally.
     */
    fun apply(app: SignalApp, on: Boolean, lockNow: Boolean) {
        if (!AppMode.KID) return
        ctlHandler.post {
            runCatching { applyLocked(app, on, lockNow) }
                .onFailure { Log.e(TAG, "apply($on) failed: ${it.message}") }
        }
    }

    /**
     * The presence-tick slow path — the PhoneMuteController.ensure shape:
     * read the owner's desired state, heal a disagreement, re-assert the
     * local state (an OEM-purged overlay or a dead service heals here),
     * and publish the kid-initiated arm to the device doc when the owner
     * never wrote the field (null) so the Monitor tab shows the truth.
     */
    suspend fun ensure(app: SignalApp, deviceId: String) {
        if (!AppMode.KID) return
        runCatching {
            val desired = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                app.firestoreRepository.readDeviceBlackoutOn(deviceId)
            }
            val local = app.settingsStore.data.first().blackoutArmed
            when {
                // The owner's field moved and the signal was missed: heal
                // to it (a slow-path arm arrives outside any session by
                // construction, so it carries the lock).
                desired != null && desired != local ->
                    apply(app, desired, lockNow = desired)
                // Local truth re-assert (owner-armed, or holder-armed):
                // never lockNow here — a heartbeat landing mid-session
                // must not kill the owner's live drive, and an already
                // armed phone needs no second lock.
                local -> {
                    ctlHandler.post {
                        runCatching { reAssertLocked(app) }
                            .onFailure { Log.w(TAG, "re-assert failed: ${it.message}") }
                    }
                    if (desired == null) publishArmed(app, deviceId, true)
                }
                else -> Unit
            }
        }.onFailure { Log.w(TAG, "ensure deferred (non-fatal): ${it.message}") }
    }

    /**
     * RealtimeService calls this at control-session start (active=true)
     * and in the session's finally (active=false).
     *
     * start: an ARMED overlay is LIFTED so the owner can drive again —
     * the armed FLAG survives (the phone re-arms at session end).
     *
     * end: if the armed flag is set the phone re-arms fully (overlay +
     * lockNow — the display is going dark with the session anyway); else
     * the phone returns to its normal state.
     */
    fun sessionCurtain(app: SignalApp, active: Boolean) {
        if (!AppMode.KID) return
        ctlHandler.post {
            runCatching {
                sessionActive = active
                if (active) {
                    if (mode == Mode.ARMED) {
                        setModeLocked(app, Mode.NONE)
                        Log.i(TAG, "control session start — ARM lifted (flag stays)")
                    }
                } else {
                    val wasArmed = armed.value
                    setModeLocked(
                        app,
                        if (wasArmed) Mode.ARMED else Mode.NONE,
                        lockNow = wasArmed,
                    )
                    Log.i(TAG, "control session end (wasArmed=$wasArmed)")
                }
            }.onFailure { Log.e(TAG, "sessionCurtain($active) failed: ${it.message}") }
        }
    }

    /**
     * ScreenshotService.onMotionEvent → a REAL (non-injected) touch.
     * Arms ONLY while a control session is live (a bare phone in the
     * holder's hands is their phone — the owner never asked to arm
     * every touch). No lockNow here: the display must stay lit so the
     * owner's feed keeps showing the arm (the black overlay is proof);
     * the session's finally does the locking.
     */
    fun onHolderTouch(app: SignalApp) {
        if (!AppMode.KID) return
        if (!sessionActive) return
        if (mode == Mode.ARMED) return
        ctlHandler.post {
            runCatching {
                Log.i(TAG, "holder touch during the drive — ARMING")
                armPersistLocked(app, lockNow = false)
                setModeLocked(app, Mode.ARMED, lockNow = false)
                // Tell the owner live, over the session's data channel
                // (old owners ignore the unknown line — the house rule).
                runCatching {
                    com.signal.receiver.realtime.RealtimeService
                        .notifyControlLine(ARM_LINE)
                }
            }.onFailure { Log.e(TAG, "onHolderTouch arm failed: ${it.message}") }
        }
    }

    /**
     * The correlation filter's timing half: performControlCommand stamps
     * this right before every dispatchGesture; onMotionEvent ignores
     * events inside the window (no public injected-marker exists inside
     * compileSdk 37 — MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT arrives with
     * a later SDK — so timing + the virtual-deviceId check below carry
     * the whole filter).
     */
    fun noteInjectedGesture() {
        lastInjectUptimeMs = SystemClock.uptimeMillis()
    }

    /** True when a MotionEvent looks like one of OUR injected gestures. */
    fun looksInjected(event: MotionEvent): Boolean {
        // Accessibility-injected events ride the VIRTUAL input device —
        // a real panel always reports a non-negative id.
        if (event.deviceId < 0) return true
        val since = event.eventTime - lastInjectUptimeMs
        return since in 0..800
    }

    // ----------------------------------------------------------- private

    /** Must run on [ctlHandler]. Applies + persists one direction. */
    private fun applyLocked(app: SignalApp, on: Boolean, lockNow: Boolean) {
        if (on) {
            // Never yank a live drive: the flag engages at its finally.
            val target = if (sessionActive && mode == Mode.NONE) Mode.NONE else Mode.ARMED
            armPersistLocked(app, lockNow = lockNow && target == Mode.ARMED)
            setModeLocked(app, target, lockNow = lockNow && target == Mode.ARMED)
        } else {
            app.appScope.launch {
                runCatching { app.settingsStore.setBlackoutArmed(false) }
            }
            armed.value = false
            setModeLocked(app, Mode.NONE)
            // The holder's job ended with the arm.
            BlackoutService.stopIt(app.applicationContext)
            Log.i(TAG, "blackout released (sessionActive=$sessionActive)")
        }
    }

    /** Must run on [ctlHandler]. Persist the armed flag + start the holder. */
    private fun armPersistLocked(app: SignalApp, lockNow: Boolean) {
        val appCtx = app.applicationContext
        app.appScope.launch {
            runCatching { app.settingsStore.setBlackoutArmed(true) }
        }
        armed.value = true
        if (lockNow) lockNowBestEffort(appCtx)
        BlackoutService.ensureStarted(appCtx)
    }

    /** Must run on [ctlHandler]. Re-assert without re-locking. */
    private fun reAssertLocked(app: SignalApp) {
        if (!armed.value) return
        if (sessionActive) return // the session owns the treatment
        if (mode != Mode.ARMED) setModeLocked(app, Mode.ARMED, lockNow = false)
        else ensureOverlayLocked(app.applicationContext)
        BlackoutService.ensureStarted(app.applicationContext)
    }

    /** Must run on [ctlHandler]. The single mode transition point. */
    private fun setModeLocked(app: SignalApp, target: Mode, lockNow: Boolean = false) {
        val appCtx = app.applicationContext
        if (target == mode) {
            // Idempotent re-entry still heals a missing window.
            if (target == Mode.ARMED) {
                ensureOverlayLocked(appCtx)
                BlackoutActivity.ensureUp(appCtx)
            }
            return
        }
        mode = target
        modeFlow.value = target
        if (target == Mode.NONE) {
            removeOverlayLocked(appCtx)
            // The activity's modeFlow watch ends any live instance.
        } else {
            ensureOverlayLocked(appCtx)
            BlackoutActivity.ensureUp(appCtx)
            if (lockNow) lockNowBestEffort(appCtx)
        }
    }

    /** Must run on [ctlHandler]. (Re)add the ARMED overlay. */
    private fun ensureOverlayLocked(context: Context) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return
        if (overlayView != null) return
        val size = realScreenSize(context)
        val params = WindowManager.LayoutParams(
            size.x,
            size.y,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val v = View(context).apply {
            setBackgroundColor(Color.BLACK)
            // The eat-all listener: an unconsumed touchable window still
            // blocks windows below it, but making it explicit guarantees
            // the behavior on every ROM.
            setOnTouchListener { _, _ -> true }
        }
        runCatching { wm.addView(v, params) }.onFailure {
            Log.e(TAG, "overlay add failed (overlay permission?): ${it.message}")
            return
        }
        overlayView = v
    }

    /** Must run on [ctlHandler]. */
    private fun removeOverlayLocked(context: Context) {
        val v = overlayView ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(v) }
        overlayView = null
    }

    /** The real panel size incl. system bars (the inject coordinate space). */
    @Suppress("DEPRECATION") // defaultDisplay: the pre-34 Service-safe API
    private fun realScreenSize(context: Context): Point {
        val fallback = runCatching {
            val dm = context.resources.displayMetrics
            Point(dm.widthPixels, dm.heightPixels)
        }.getOrNull() ?: Point(1080, 2400)
        return runCatching {
            val wm = context.getSystemService(WindowManager::class.java) ?: return fallback
            val display = wm.defaultDisplay ?: return fallback
            val p = Point()
            display.getRealSize(p)
            if (p.x > 0 && p.y > 0) p else fallback
        }.getOrNull() ?: fallback
    }

    /** Best-effort force-lock through the active admin (the lock_now path). */
    private fun lockNowBestEffort(context: Context) {
        runCatching {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as? DevicePolicyManager ?: return
            dpm.lockNow()
        }.onFailure { Log.w(TAG, "lockNow skipped: ${it.message}") }
    }

    /** Publish the kid-initiated arm to the device doc (own-doc merge —
     *  allowed; the identity freeze list does not include blackoutOn). */
    private suspend fun publishArmed(app: SignalApp, deviceId: String, on: Boolean) {
        runCatching {
            app.firestoreRepository.setDeviceBlackoutOn(deviceId, on)
        }.onFailure { Log.w(TAG, "publishArmed deferred: ${it.message}") }
    }

    /** Overlay grant check the signal handler + setup screens use. */
    fun hasOverlayGrant(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    /** Test hook: reset every bit of state (JVM tests never touch windows). */
    @SuppressLint("VisibleForTests")
    fun resetForTest() {
        ctlHandler.post {
            mode = Mode.NONE
            modeFlow.value = Mode.NONE
            sessionActive = false
            lastInjectUptimeMs = 0L
        }
        armed.value = false
    }
}
