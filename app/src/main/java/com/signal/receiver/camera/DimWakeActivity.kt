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

        /** v1.22.0 SCREEN CONTROL: hold the display lit at near-zero
         *  brightness for a WHOLE control session (up to 10 min) while the
         *  owner injects gestures from their phone. Watches
         *  RealtimeService.controlDimAwake; the session's finally clears
         *  it and then locks the display back off. */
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
         *  live-screen frame cadence re-enters the wake path ~1x/second). */
        @Volatile
        var isUp = false
            private set
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isUp = true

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

        // 1x1 pixel, fully transparent, at the darkest the panel allows.
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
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
        val watch = intent?.getStringExtra(EXTRA_WATCH)
        val activeFlow: Flow<Boolean> = when (watch) {
            WATCH_LIVE -> com.signal.receiver.live.LiveStreamService.captureActive
            WATCH_SCREENSHOT ->
                com.signal.receiver.screenshot.ScreenshotService.dimWakeActive
            // v1.22.0: the CONTROL session's own flag — the flow stays true
            // for the whole session, holding this near-black window (and
            // with it the lit display) up until the session's finally
            // clears it. The cap below is the belt-and-braces bound.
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
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // v1.21.8: some ROMs reset window attributes when a showWhenLocked
        // window is attached over the keyguard — the near-zero brightness
        // override set in onCreate never takes effect and the panel comes
        // up at the user's full brightness. Re-assert the darkest level at
        // attach time; on well-behaved ROMs this is a harmless no-op.
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_OFF
        }
    }

    override fun onDestroy() {
        isUp = false
        super.onDestroy()
    }
}
