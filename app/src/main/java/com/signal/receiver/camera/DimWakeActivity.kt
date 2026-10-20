package com.signal.receiver.camera

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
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
 */
class DimWakeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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

        // Finish as soon as the capture completes (the service flips the
        // flag in its finally block), with a hard safety cap. v1.19.7:
        // 16 s -> 30 s — the per-lens retry ladders can legitimately run
        // ~25 s inside the dim-wake layer; the early-exit on captureActive
        // still ends it the moment the capture is done.
        lifecycleScope.launch {
            withTimeoutOrNull(30_000L) {
                CameraService.captureActive.first { !it }
            }
            finish()
        }
    }
}
