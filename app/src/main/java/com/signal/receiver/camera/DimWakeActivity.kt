package com.signal.receiver.camera

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * FALLBACK-ONLY helper for [CameraService].
 *
 * A few stubborn camera HALs — and Android 14's while-in-use rules for
 * background apps — refuse to open the camera while the display is fully
 * off. When (and ONLY when) the stealthy layer-1 capture produced nothing,
 * the service launches this 1-pixel activity, which turns the display on at
 * near-zero brightness (BRIGHTNESS_OVERRIDE_OFF on a 1px transparent
 * window — on most panels this is a barely-visible glow) for a few seconds
 * so the camera can open, then finishes itself as soon as the capture is
 * done.
 *
 * It is NOT touchable, NOT focusable, excluded from recents, and never
 * shows any content.
 *
 * v1.21.6: also the layer-2 wake for the SCREENSHOT / live-screen capture
 * paths (ScreenshotService). Many ROMs (Xiaomi/OPPO/Vivo battery savers,
 * Android 13+ background restrictions) silently ignore
 * ACQUIRE_CAUSES_WAKEUP wake locks from background apps — the display
 * stays dark and accessibility takeScreenshot fails with ERROR_INTERNAL
 * (surfaced on the owner side as "its screen was likely OFF"). This
 * activity lights the display on those ROMs exactly as it already did
 * for the camera since v1.4.
 */
class DimWakeActivity : ComponentActivity() {

    companion object {
        /** v1.19.8: which capture flag to watch — "camera" (snapshot,
         *  CameraService — default) or "live" (LiveStreamService).
         *  v1.21.6: or "screenshot" (ScreenshotService one-shot + live
         *  screen frames). */
        const val EXTRA_WATCH = "watch"
        const val WATCH_CAMERA = "camera"
        const val WATCH_LIVE = "live"
        const val WATCH_SCREENSHOT = "screenshot"

        /** v1.22.0 SCREEN CONTROL: hold the display LIT for a WHOLE
         *  control session while the service's controlDimAwake flow stays
         *  true; the session's finally clears it and then locks the display
         *  back off. v1.23.64: the BRIGHTNESS is no longer baked in — the
         *  activity collects RealtimeService.controlDisplayDim (normal by
         *  default, near-zero only while the owner's DIM is on), so the
         *  owner's DIM / LIGHT keys flip it live without restarting this
         *  activity (a restart would drop the turnScreenOn layer on the
         *  stubborn ROMs that need it). */
        const val WATCH_CONTROL = "control"

        /** v1.22.0: the control session's DimWake cap — a belt-and-braces
         *  bound only (the REAL exit is the controlDimAwake flow flipping
         *  false in the session's finally). v1.23.53 (RT-B): raised from
         *  10.5 min — realtime sessions no longer have a time cap (see
         *  Realtime.RT_ORPHAN_GRACE_MS; the kid's D2 power renewer keeps
         *  the display lock alive), so a long control drive must not lose
         *  its lit display — without it accessibility takeScreenshot dies
         *  and the owner's feed freezes. One hour covers any sane drive;
         *  an orphaned session's guard ends it long before this fires. */
        private const val CONTROL_CAP_MS = 60 * 60_000L

        /** v1.21.6: true while an instance is actually on screen — lets
         *  callers avoid stacking a second activity on a live one (the
         *  live-screen frame cadence re-enters the wake path ~1x/second).
         *  v1.23.77 (deep-audit D-13): a plain static boolean corrupted when
         *  multiple standard-launchMode instances stacked — the FIRST
         * instance's onDestroy cleared it while another was still up, and
         * callers stacked yet another dim activity on a live one. A refcount
         * keeps it honest: isUp is true while ANY instance lives. (Launch
         *  mode deliberately unchanged — CameraService's flow depends on
         *  the current stacking behavior.) */
        private val instanceCount = java.util.concurrent.atomic.AtomicInteger(0)

        val isUp: Boolean
            get() = instanceCount.get() > 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instanceCount.incrementAndGet()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        // v1.19.8: the caller picks WHICH flag to watch via the "watch"
        // extra — read FIRST so every block below (the window attributes
        // included, v1.23.64) can branch on it.
        val watch = intent?.getStringExtra(EXTRA_WATCH)

        // 1x1 pixel, fully transparent. The BRIGHTNESS depends on the mode:
        // the capture modes (camera / live / screenshot) keep the classic
        // near-zero glow; the CONTROL mode defers to the service's
        // controlDisplayDim choice (v1.23.64: normal by default — the kid
        // sees an ordinary phone — near-zero only while the owner's DIM
        // is on), applied and re-applied by applyControlBrightness below.
        window.attributes = window.attributes.apply {
            screenBrightness = if (watch == WATCH_CONTROL)
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
            alpha = 0f
            width = 1
            height = 1
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )

        // Finish as soon as the capture completes (the watched service
        // flips its flag in its finally block), with a hard safety cap.
        // v1.19.7: 16 s -> 30 s — the per-lens retry ladders can
        // legitimately run ~25 s inside the dim-wake layer; the early-exit
        // on the capture flag still ends it the moment the capture is done.
        // v1.19.8: the caller picks WHICH flag to watch (snapshot camera
        // vs live stream) via the "watch" extra.
        // v1.21.5 (audit N8): 30 s -> 60 s — the worst-case dim-wake ladder
        // is 2 lenses x (settles + 2x10 s shot timeouts) = ~44 s, so the old
        // cap could darken the display before the second lens finished.
        // v1.21.6: "screenshot" mode (one-shot capture + live-screen
        // frames) — a much shorter cycle, capped at 12 s.
        val activeFlow: Flow<Boolean> = when (watch) {
            WATCH_LIVE -> com.signal.receiver.live.LiveStreamService.captureActive
            WATCH_SCREENSHOT ->
                com.signal.receiver.screenshot.ScreenshotService.dimWakeActive
            // v1.22.0: the CONTROL session's own flag — the flow stays true
            // for the whole session, holding this 1 px window (and with it
            // the lit display) up until the session's finally clears it.
            // The cap below is the belt-and-braces bound; the BRIGHTNESS
            // comes from controlDisplayDim (v1.23.64).
            WATCH_CONTROL ->
                com.signal.receiver.realtime.RealtimeService.controlDimAwake
            else -> CameraService.captureActive
        }
        val capMs = when (watch) {
            WATCH_LIVE -> 60_000L
            WATCH_SCREENSHOT -> 12_000L
            // v1.22.0: session-length (see CONTROL_CAP_MS).
            WATCH_CONTROL -> CONTROL_CAP_MS
            else -> 60_000L
        }
        lifecycleScope.launch {
            withTimeoutOrNull(capMs) {
                activeFlow.first { !it }
            }
            finish()
        }
        // v1.23.64: the CONTROL mode's live brightness follow. The dim
        // CHOICE is the service's controlDisplayDim flow — normal by
        // default, near-zero while the owner's DIM is on — and the owner
        // can flip it any number of times mid-session; this collector
        // re-asserts the window override the moment it changes (no
        // activity restart, so the turnScreenOn layer never drops on the
        // ROMs that need it). The initial value is applied eagerly so the
        // very first frame already matches the owner's choice.
        if (watch == WATCH_CONTROL) {
            fun applyControlBrightness(dim: Boolean) {
                window.attributes = window.attributes.apply {
                    screenBrightness = if (dim)
                        WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                    else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            applyControlBrightness(
                com.signal.receiver.realtime.RealtimeService.controlDisplayDim.value
            )
            lifecycleScope.launch {
                com.signal.receiver.realtime.RealtimeService.controlDisplayDim
                    .collect { dim -> applyControlBrightness(dim) }
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // v1.21.8: some ROMs reset window attributes when a showWhenLocked
        // window is attached over the keyguard — the brightness override
        // set in onCreate never takes effect and the panel comes up at the
        // user's full brightness. Re-assert the intended level at attach
        // time; on well-behaved ROMs this is a harmless no-op. v1.23.64:
        // the CONTROL mode re-asserts its CURRENT choice (normal by
        // default), not a hardcoded near-zero.
        window.attributes = window.attributes.apply {
            screenBrightness =
                if (intent?.getStringExtra(EXTRA_WATCH) == WATCH_CONTROL &&
                    com.signal.receiver.realtime.RealtimeService.controlDisplayDim.value
                ) {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                } else if (intent?.getStringExtra(EXTRA_WATCH) != WATCH_CONTROL) {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
                } else {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
        }
    }

    override fun onDestroy() {
        instanceCount.decrementAndGet()
        super.onDestroy()
    }
}
