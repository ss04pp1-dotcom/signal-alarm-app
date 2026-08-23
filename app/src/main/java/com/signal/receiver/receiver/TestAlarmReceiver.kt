package com.signal.receiver.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.signal.receiver.SignalApp
import com.signal.receiver.alarm.AlarmEngine
import com.signal.receiver.util.Constants

/**
 * Triggered by the Home screen "TEST ALARM" button via a PendingIntent.
 * Calls [AlarmEngine.startForTest] which starts the AlarmService with the
 * test payload. No Firebase traffic occurs.
 */
class TestAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Constants.ACTION_TEST_ALARM) return
        val app = SignalApp.get(context)
        app.alarmEngine.startForTest()
    }
}
