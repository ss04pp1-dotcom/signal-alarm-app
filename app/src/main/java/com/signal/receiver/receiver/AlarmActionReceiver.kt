package com.signal.receiver.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.signal.receiver.alarm.AlarmService
import com.signal.receiver.util.Constants

/**
 * Receives STOP / SNOOZE actions from notification buttons (and from the
 * full-screen AlarmActivity). Forwards them to AlarmService.
 *
 * For SNOOZE, we use a PendingIntent of TYPE_ALARM via AlarmManager.setExactAndAllowWhileIdle
 * in AlarmService (this receiver is only the trigger for the immediate action).
 */
class AlarmActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        when (action) {
            Constants.ACTION_STOP_ALARM,
            Constants.ACTION_SNOOZE_ALARM -> forwardToService(context, action)
            Constants.ACTION_TEST_ALARM -> startTest(context)
        }
    }

    private fun forwardToService(context: Context, action: String) {
        val svc = Intent(context, AlarmService::class.java).apply { this.action = action }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, svc)
        } else {
            context.startService(svc)
        }
    }

    private fun startTest(context: Context) {
        // Local test alarm — used by widget-like quick-triggers. The Home screen
        // uses AlarmEngine.startForTest() directly instead of this; this is
        // exposed for completeness.
        val svc = Intent(context, AlarmService::class.java).apply {
            action = Constants.ACTION_START_ALARM
            putExtra(Constants.EXTRA_TEST, true)
            putExtra(Constants.EXTRA_SIGNAL_ID, "test_${System.currentTimeMillis()}")
            putExtra(Constants.EXTRA_TITLE, "TEST ALARM")
            putExtra(Constants.EXTRA_MESSAGE, "Local test from receiver.")
            putExtra(Constants.EXTRA_TIMESTAMP, System.currentTimeMillis())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, svc)
        } else {
            context.startService(svc)
        }
    }

    companion object {
        /** Build a PendingIntent that, when triggered, fires this receiver with the given action. */
        fun pendingIntent(
            context: Context,
            action: String,
            signalId: String = "",
        ): PendingIntent {
            val intent = Intent(context, AlarmActionReceiver::class.java).apply {
                this.action = action
                putExtra(Constants.EXTRA_SIGNAL_ID, signalId)
            }
            return PendingIntent.getBroadcast(
                context,
                action.hashCode() and 0xFFFF,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
    }
}
