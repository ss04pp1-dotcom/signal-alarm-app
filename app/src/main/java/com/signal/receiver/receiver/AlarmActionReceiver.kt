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
 * Payload keys forwarded verbatim to [AlarmService] when a scheduled alarm
 * (the SNOOZE re-fire) comes back through this receiver — without them the
 * snoozed alarm rang with the generic "ALARM" title and an empty message
 * instead of the original signal text.
 */
private val PAYLOAD_EXTRAS = listOf(
    // v1.22.25 (audit 1.5): EXTRA_SIGNAL_ID was missing — the snooze re-fire
    // carried title/message/type through this list but LOST the original
    // signalId, so the re-rung alarm fell back to "local_<ts>" and a
    // subsequent remote STOP / status write targeted a ghost id.
    Constants.EXTRA_SIGNAL_ID,
    Constants.EXTRA_TITLE,
    Constants.EXTRA_MESSAGE,
    Constants.EXTRA_SIGNAL_TYPE,
    Constants.EXTRA_SENDER,
    Constants.EXTRA_TIMESTAMP,
)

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
            // v1.17.1 SNOOZE FIX: ACTION_START_ALARM is the SNOOZE re-fire
            // (scheduled by AlarmService.snoozeAlarm via AlarmManager). It was
            // missing from this when() — the scheduled broadcast arrived, fell
            // through every branch, and was silently dropped, so a snoozed
            // alarm NEVER rang again. Forward it (with its full payload) to
            // the service exactly like the STOP/SNOOZE button presses.
            Constants.ACTION_START_ALARM,
            Constants.ACTION_STOP_ALARM,
            Constants.ACTION_SNOOZE_ALARM -> forwardToService(context, action, intent)
            Constants.ACTION_TEST_ALARM -> startTest(context)
        }
    }

    private fun forwardToService(context: Context, action: String, source: Intent) {
        val svc = Intent(context, AlarmService::class.java).apply {
            this.action = action
            // Carry the full alarm payload through (snooze re-fire keeps its
            // original title / message / type instead of ringing generic).
            PAYLOAD_EXTRAS.forEach { key ->
                source.getStringExtra(key)?.let { putExtra(key, it) }
            }
            val ts = source.getLongExtra(Constants.EXTRA_TIMESTAMP, -1L)
            if (ts > 0) putExtra(Constants.EXTRA_TIMESTAMP, ts)
            // v1.23.44 (trio audit AL-3): the TEST marker died at THIS hop —
            // PAYLOAD_EXTRAS copies only STRINGS, so a snoozed TEST alarm
            // re-fired from here as a REAL one (the exact M-48 bug the
            // PendingIntent half of this path fixed in v1.23.33, defeated
            // one hop later by this receiver).
            if (source.getBooleanExtra(Constants.EXTRA_TEST, false)) {
                putExtra(Constants.EXTRA_TEST, true)
            }
        }
        // v1.23.44 (trio audit AL-1): a forwarded START (the snooze re-fire)
        // is a dispatch like the engine's — stamp it so a stop landing in
        // the dispatch gap stays a covered startup race.
        if (action == Constants.ACTION_START_ALARM) AlarmService.noteStartDispatch()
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
        // v1.23.44 (AL-1): same dispatch stamp as the engine funnels.
        AlarmService.noteStartDispatch()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, svc)
        } else {
            context.startService(svc)
        }
    }

    companion object {
        /**
         * Build a PendingIntent that, when triggered, fires this receiver with
         * the given action. The optional [title] / [message] / [signalType] /
         * [timestamp] payload is carried along so a SNOOZE re-fire reproduces
         * the original alarm, not a generic one.
         */
        fun pendingIntent(
            context: Context,
            action: String,
            signalId: String = "",
            title: String? = null,
            message: String? = null,
            signalType: String? = null,
            timestamp: Long = -1L,
            isTest: Boolean = false,
        ): PendingIntent {
            val intent = Intent(context, AlarmActionReceiver::class.java).apply {
                this.action = action
                // v1.23.33 (audit M-48): a BLANK signalId rides as null (a
                // cold-start re-fire used to resurrect "" as an id), and
                // the TEST marker is carried so a snoozed test stays a
                // test instead of ringing as a REAL alarm.
                putExtra(Constants.EXTRA_SIGNAL_ID, signalId.takeIf { it.isNotBlank() })
                title?.let { putExtra(Constants.EXTRA_TITLE, it) }
                message?.let { putExtra(Constants.EXTRA_MESSAGE, it) }
                signalType?.let { putExtra(Constants.EXTRA_SIGNAL_TYPE, it) }
                if (timestamp > 0) putExtra(Constants.EXTRA_TIMESTAMP, timestamp)
                if (isTest) putExtra(Constants.EXTRA_TEST, true)
            }
            // v1.23.33 (audit M-48): the requestCode derives from the ACTION
            // **AND the signalId**. The old action-only code shared ONE slot
            // across every snooze: the second snooze's FLAG_UPDATE_CURRENT
            // rewrote the FIRST's payload while it was still armed, so the
            // first alarm re-fired with the second's title/message/id.
            return PendingIntent.getBroadcast(
                context,
                piRequestCode(action, signalId),
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }

        /** v1.23.33 (audit M-48): the per-alarm PI slot key.
         *  Round 2 fix (alarm#low5): the old `action.hashCode() xor
         *  signalId.hashCode()` key degenerates to a bare String.hashCode
         *  collision test between two ids (the shared action term cancels),
         *  and String.hashCode pairs collide on trivially structured strings —
         *  two colliding snoozes then shared ONE PendingIntent slot and the
         *  second FLAG_UPDATE_CURRENT rewrote the first armed re-fire's
         *  payload. The id is now hashed with FNV-1a over its UTF-16 units
         *  first: still a STABLE per-signal key (every cancel path rebuilds
         *  the identical code from the same id), but the structured-collision
         *  class is gone. (A snooze armed by a pre-Round-2 build can no
         *  longer be named for cancel after an upgrade — accepted: it fires
         *  at most once, 5 min later.) */
        fun piRequestCode(action: String, signalId: String): Int {
            var idHash = 0x811c9dc5.toInt() // FNV-1a 32-bit offset basis
            for (c in signalId) {
                idHash = (idHash xor c.code) * 0x01000193 // FNV-1a prime
            }
            return (action.hashCode() xor idHash) and 0x7FFFFFFF
        }
    }
}
