package com.signal.receiver.blackout

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * v1.23.63 BLACKOUT — the keyguard cover.
 *
 * App overlays sit BELOW SystemUI, so an armed phone's keyguard (clock +
 * PIN pad) would otherwise stay visible on a power press — the holder
 * could watch themselves type a PIN into blackness. This activity is
 * the second layer of the ARMED state: showWhenLocked + pure black, it
 * renders ABOVE the keyguard and eats its touches, so the armed phone
 * shows NOTHING on a power press and the PIN pad cannot be used blind
 * or otherwise.
 *
 * The DimWakeActivity discipline: excluded from recents, never focusable
 * (no keyboard input steal), finishes itself the moment the controller's
 * mode leaves ARMED (the flow watch — no service round-trip). A control
 * session lifting an armed phone drops this cover for the drive; the
 * session's finally brings it back with the re-arm.
 *
 * HOME / recents gestures still leave this activity (Android owns those)
 * — which lands the holder on the launcher, under the ARMED overlay:
 * still black, still unusable. The escape remains owner-only (blackout
 * OFF), power-menu reboot excepted (BootReceiver re-arms).
 *
 * v1.23.63 research note: there is NO public capture-exclusion API (see
 * BlackoutController) — the owner's captures see this cover as the black
 * it is. That is the ARM's proof, not a leak: nothing behind a blackout
 * is meant to be captured.
 */
class BlackoutActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isUp = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            // NOT setTurnScreenOn: an armed phone must not light its panel
            // on its own — the holder pressed power, the display follows
            // the power press, we just make sure what lights up is black.
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        )
        window.setBackgroundDrawableResource(android.R.color.black)

        val content = View(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(content)

        // Finish the moment the mode leaves ARMED — a control session can
        // lift a touch-armed screen for the drive while the armed FLAG
        // stays true (the phone re-arms at session end), so the activity
        // follows the MODE, not the flag (DimWake's watch pattern; no
        // service round-trip, no leak).
        lifecycleScope.launch {
            BlackoutController.modeFlow.first { it != BlackoutController.Mode.ARMED }
            finish()
        }
    }

    override fun onDestroy() {
        isUp = false
        super.onDestroy()
    }

    companion object {
        /** True while an instance is actually on screen (stacking guard). */
        @Volatile var isUp = false
            private set

        /** Launch (once) — the controller's ARMED transition. Live
         *  instances end themselves through the modeFlow watch the moment
         *  the controller leaves ARMED. */
        fun ensureUp(context: Context) {
            if (isUp) return
            runCatching {
                context.startActivity(
                    Intent(context, BlackoutActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                )
            }
        }
    }
}
