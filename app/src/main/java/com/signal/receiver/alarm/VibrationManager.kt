package com.signal.receiver.alarm

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.getSystemService

/**
 * Drives device vibration for the alarm. Uses the system Vibrator service
 * and a waveform pattern that loops.
 *
 * On API 26+ the deprecated Vibrator.vibrate(long[]) is replaced by
 * VibrationEffect.createWaveform(...). We start a waveform that loops using
 * the "repeat" parameter (-1 means no repeat; an index into the pattern means
 * repeat-from-here, which gives us an infinite loop until stop()).
 *
 * If the device has no vibrator (e.g. a tablet), this class is a no-op.
 *
 * If the user has disabled vibration in Settings, this class is also a no-op.
 */
class VibrationManager(
    private val context: Context,
) {

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService<VibratorManager>()?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService<Vibrator>()
        }
    }

    fun start(enabled: Boolean = true) {
        if (!enabled) return
        val v = vibrator ?: return
        if (!v.hasVibrator()) return

        // pattern: 0ms off, 800ms on, 400ms off, then repeat from index 0
        val pattern = longArrayOf(0, 800, 400)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Round 2 fix (alarm#low9): VibrationAttributes with USAGE_ALARM
            // (Vibrator.vibrate(effect, attrs) exists from API 30) — without
            // them the system's per-usage intensity scaling can weaken the
            // alarm waveform on devices that distinguish alarm strength.
            val effect = VibrationEffect.createWaveform(pattern, 0)
            v.vibrate(
                effect,
                VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build(),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val effect = VibrationEffect.createWaveform(pattern, 0)
            v.vibrate(effect)
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(longArrayOf(0, 800, 400), 0)
        }
    }

    fun stop() {
        val v = vibrator ?: return
        v.cancel()
    }
}
