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
 *   (once the holder touches the driven phone, the black curtain ARMS:
 *    the phone stays unusable until the OWNER removes it).
 *
 * THREE states, one full-screen true-black overlay window
 * (TYPE_APPLICATION_OVERLAY — the app's first real overlay window; the
 * "Display over other apps" grant every install already demands):
 *
 *   NONE     no overlay.
 *   STEALTH  overlay up, FLAG_NOT_TOUCHABLE + capture-EXCLUDED. The control
 *            session's default look: the holder sees pure black (no more
 *            near-zero-brightness glow the v1.21.8 ROM table admitted to),
 *            while the owner's takeScreenshot frames see THROUGH it —
 *            View.setExcludeFromScreenCapture(true) (API 34+) skips the
 *            layer in every capture (NOT FLAG_SECURE's black-out: the
 *            content behind is what the capture shows). The owner's
 *            injected gestures pass through FLAG_NOT_TOUCHABLE untouched.
 *   ARMED    overlay up, TOUCHABLE (it eats every touch below its layer —
 *            the phone is unusable), capture-excluded (the owner's
 *            one-shot screenshots still see through), plus the
 *            showWhenLocked BlackoutActivity so even the keyguard's
 *            clock/PIN pad is covered, plus (outside a live session)
 *            dpm.lockNow(). Persists in the local store and re-arms on
 *            boot + every presence tick until the owner's blackout OFF.
 *
 * HOW ARM HAPPENS:
 *  - Owner-initiated: the blackout_toggle FCM signal ("on"/"off", the
 *    callrec_toggle wire shape). The owner arms (bedtime: phone black +
 *    locked) or releases from the Monitor tab or the control screen.
 *  - Holder-initiated: ScreenshotService.onMotionEvent (kid a11y config
 *    carries flagRequestMotionEvents, API 34+) sees a REAL touch while a
 *    control session's curtain is up → ARM (no lockNow there: the display
 *    must stay lit so the owner's live feed keeps seeing through; the
 *    session's finally re-arms with the lock).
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
 *  - The capture-exclusion contract is enforced per-layer by the same
 *    SurfaceFlinger capture path takeScreenshot uses (AOSP 14+); if a
 *    rogue ROM still shows the layer in captures, the owner's "Curtain"
 *    control key turns the overlay off for that session — an honest
 *    per-session escape, never a silent dead feed.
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

    /** The three visual states (see the class doc). */
    enum class Mode { NONE, STEALTH, ARMED }

    @Volatile var mode: Mode = Mode.NONE
        private set

    /** Mirrors [mode] for the activity's finish watch (the armed FLAG can
     *  stay true while a control session lifts the screen to STEALTH —
     *  the activity must follow the MODE, not the flag). */
    val modeFlow = MutableStateFlow(Mode.NONE)

    /** Mirrors the persisted armed flag; the service + slow path watch it. */
    val armed = MutableStateFlow(false)

    /** The kid-side ARM line the owner's control screen surfaces live. */
    const val ARM_LINE = "ctlarm"

    /**
     * All window operations are confined to this dedicated thread (the
     * callers arrive from FCM dispatch, presence ticks, the realtime
     * session coroutines and the accessibility main looper — one FIFO
     * looper keeps add/remove/update race-free, the patternThread lesson).
     */
    private val ctlThread = HandlerThread("blackout-ctl").apply { start() }
    private val ctlHandler = Handler(ctlThread.looper)

    /** The one overlay view (re-added per mode change; the exclusion flag
     *  set at creation survives re-adds — it is View state). */
    @Volatile private var overlayView: View? = null
    @Volatile private var overlayTouchable = false

    /** Wall-clock (uptime) of the last injected gesture — the onMotionEvent
     *  correlation filter's belt-and-braces half. */
    @Volatile private var lastInjectUptimeMs = 0L

    /** The session's visual curtain preference ("bright"/"curtain" keys). */
    @Volatile private var curtainOn = false

    /** True while a control session holds the curtain (RealtimeService). */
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
     * NOT yank the owner's drive — the armed FLAG engages fully at the
     * session's finally.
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
     * start: the curtain goes up as STEALTH (the v1.23.63 control look:
     * true black instead of brightness-dim); a touch-ARMED overlay is
     * LIFTED to STEALTH so the owner can drive again — the armed FLAG
     * survives (the phone re-arms at session end).
     *
     * end: if the armed flag is set the phone re-arms fully (touchable +
     * lockNow — the display is going dark with the session anyway); else
     * the overlay comes down and the phone returns to its normal state.
     */
    fun sessionCurtain(app: SignalApp, active: Boolean) {
        if (!AppMode.KID) return
        ctlHandler.post {
            runCatching {
                sessionActive = active
                if (active) {
                    curtainOn = true
                    setModeLocked(app, Mode.STEALTH)
                    Log.i(TAG, "control curtain UP (stealth; armedFlag stays)")
                } else {
                    val wasArmed = armed.value
                    curtainOn = false
                    setModeLocked(
                        app,
                        if (wasArmed) Mode.ARMED else Mode.NONE,
                        lockNow = wasArmed,
                    )
                    Log.i(TAG, "control curtain DOWN (wasArmed=$wasArmed)")
                }
            }.onFailure { Log.e(TAG, "sessionCurtain($active) failed: ${it.message}") }
        }
    }

    /**
     * The "curtain" control key: toggle the session's visual overlay
     * without touching the armed flag. Returns the new visual state
     * ("on"/"off"), or null when refused — no live session, or a
     * touch-ARM owns the screen (the owner must release the blackout
     * first; that is the honest refusal the ack carries).
     */
    fun curtainKey(app: SignalApp): String? {
        if (!AppMode.KID) return null
        if (!sessionActive) return null
        if (mode == Mode.ARMED) return null
        curtainOn = !curtainOn
        val now = if (curtainOn) "on" else "off"
        ctlHandler.post {
            runCatching { setModeLocked(app, if (curtainOn) Mode.STEALTH else Mode.NONE) }
                .onFailure { Log.e(TAG, "curtainKey failed: ${it.message}") }
        }
        return now
    }

    /**
     * v1.23.31 "bright" (AUTO-UNLOCK's un-dim) companion: drop the visual
     * curtain with the brightness — but an ARMED screen stays armed (the
     * owner releases it; brightening never lifts a holder-armed blackout).
     */
    fun curtainVisualOff(app: SignalApp) {
        if (!AppMode.KID) return
        if (mode == Mode.ARMED) return
        curtainOn = false
        ctlHandler.post {
            runCatching { setModeLocked(app, Mode.NONE) }
                .onFailure { Log.e(TAG, "curtainVisualOff failed: ${it.message}") }
        }
    }

    /**
     * ScreenshotService.onMotionEvent → a REAL (non-injected) touch.
     * Arms ONLY when a control session's curtain is up (a bare phone in
     * the holder's hands is their phone — the owner never asked to arm
     * every touch). No lockNow here: the display must stay lit for the
     * owner's live feed; the session's finally does the locking.
     */
    fun onHolderTouch(app: SignalApp) {
        if (!AppMode.KID) return
        if (!sessionActive || !curtainOn) return
        if (mode != Mode.STEALTH && mode != Mode.ARMED) return
        ctlHandler.post {
            runCatching {
                if (mode == Mode.ARMED) return@post // already armed — no-op
                Log.i(TAG, "holder touch under the curtain — ARMING")
                armPersistLocked(app, lockNow = false)
                setModeLocked(app, Mode.ARMED, lockNow = false)
                // Tell the owner live, over the session's data channel
                // (old owners ignore the unknown line — the house rule).
                runCatching {
                    com.signal.receiver.realtime.RealtimeService.instance
                        ?.notifyCurtainArmed()
                }
            }.onFailure { Log.e(TAG, "onHolderTouch arm failed: ${it.message}") }
        }
    }

    /**
     * The correlation filter's timing half: performControlCommand stamps
     * this right before every dispatchGesture; onMotionEvent ignores
     * events inside the window (the flag half — FLAG_IS_ACCESSIBILITY_EVENT
     * — is primary; this catches ROMs that forget to flag injections).
     */
    fun noteInjectedGesture() {
        lastInjectUptimeMs = SystemClock.uptimeMillis()
    }

    /** True when a MotionEvent looks like one of OUR injected gestures. */
    fun looksInjected(event: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT >= 34 &&
            (event.flags and MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT) != 0
        ) return true
        val since = event.eventTime - lastInjectUptimeMs
        return since in 0..800
    }

    // ----------------------------------------------------------- private

    /** Must run on [ctlHandler]. Applies + persists one direction. */
    private fun applyLocked(app: SignalApp, on: Boolean, lockNow: Boolean) {
        if (on) {
            val target = when {
                // Never yank a live drive: the session keeps STEALTH and
                // the armed flag engages at its finally.
                sessionActive && mode == Mode.STEALTH -> Mode.STEALTH
                else -> Mode.ARMED
            }
            armPersistLocked(app, lockNow = lockNow && target == Mode.ARMED)
            setModeLocked(app, target, lockNow = lockNow && target == Mode.ARMED)
        } else {
            app.appScope.launch {
                runCatching { app.settingsStore.setBlackoutArmed(false) }
            }
            armed.value = false
            // A release during a live session returns to the session's
            // curtain if it is still on (the owner regains driving with
            // the holder still seeing black), else the phone is freed.
            setModeLocked(app, if (sessionActive && curtainOn) Mode.STEALTH else Mode.NONE)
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
        else ensureOverlayLocked(app.applicationContext, touchable = true)
        BlackoutService.ensureStarted(app.applicationContext)
    }

    /** Must run on [ctlHandler]. The single mode transition point. */
    private fun setModeLocked(app: SignalApp, target: Mode, lockNow: Boolean = false) {
        val appCtx = app.applicationContext
        if (target == mode) {
            // Idempotent re-entry still heals a missing window.
            if (target != Mode.NONE) ensureOverlayLocked(appCtx, target == Mode.ARMED)
            if (target == Mode.ARMED) BlackoutActivity.ensureUp(appCtx)
            return
        }
        mode = target
        modeFlow.value = target
        if (target == Mode.NONE) {
            removeOverlayLocked(appCtx)
            // The activity's modeFlow watch ends any live instance.
        } else {
            ensureOverlayLocked(appCtx, target == Mode.ARMED)
            if (target == Mode.ARMED) {
                BlackoutActivity.ensureUp(appCtx)
                if (lockNow) lockNowBestEffort(appCtx)
            }
            // STEALTH: the activity's modeFlow watch ends live instances.
        }
    }

    /** Must run on [ctlHandler]. (Re)add the overlay with the right flags. */
    private fun ensureOverlayLocked(context: Context, touchable: Boolean) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return
        if (overlayView != null && overlayTouchable == touchable) return
        if (overlayView != null) removeOverlayLocked(context)
        val size = realScreenSize(context)
        val params = WindowManager.LayoutParams(
            size.x,
            size.y,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                (if (touchable) 0
                 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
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
            // v1.23.63: the capture contract — the owner's screenshots and
            // the control feed see THROUGH this layer (API 34+; older
            // devices keep the v1.22 dim-wake treatment + armed black).
            if (Build.VERSION.SDK_INT >= 34) {
                runCatching { setExcludeFromScreenCapture(true) }
            }
            if (touchable) {
                setOnTouchListener { _, _ -> true } // eat everything below
            }
        }
        runCatching { wm.addView(v, params) }.onFailure {
            Log.e(TAG, "overlay add failed (overlay permission?): ${it.message}")
            return
        }
        overlayView = v
        overlayTouchable = touchable
    }

    /** Must run on [ctlHandler]. */
    private fun removeOverlayLocked(context: Context) {
        val v = overlayView ?: return
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        runCatching { wm?.removeView(v) }
        overlayView = null
        overlayTouchable = false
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
            curtainOn = false
            sessionActive = false
            lastInjectUptimeMs = 0L
        }
        armed.value = false
    }
}
