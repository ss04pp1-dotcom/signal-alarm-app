package com.signal.receiver.handler

import android.content.Context
import android.util.Log
import com.signal.receiver.SignalApp
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.storage.ProcessedSignalsStore
import com.signal.receiver.storage.SignalHistoryStore
import kotlinx.coroutines.flow.first

/**
 * Central dispatcher for incoming signals. All paths converge here:
 *  - FCM (FcmService.onMessageReceived)
 *  - Local TEST button (skipped — uses AlarmEngine directly)
 *  - (Future) Firestore listener when in foreground
 *
 * Responsibilities:
 *  1. De-duplicate by signalId (within 5 min window).
 *  2. Persist the signal to local history.
 *  3. Route to NotificationHelper / AlarmEngine according to type.
 *  4. Mark the signal as "delivered" in Firestore (best-effort).
 *
 * Why a static `handle` instead of an injected object: the FcmService is
 * instantiated by the system, and the AlarmEngine/Stores are owned by the
 * Application singleton. Using a static helper avoids passing the Application
 * context everywhere while still routing through the same singletons.
 */
object SignalHandler {
    private const val TAG = "SignalHandler"

    suspend fun handle(context: Context, signal: Signal) {
        val app = SignalApp.get(context)
        val settings = app.settingsStore.data.first()
        val processed: ProcessedSignalsStore = app.processedStore
        val history: SignalHistoryStore = app.historyStore
        val notification: NotificationHelper = app.notificationHelper
        val engine = app.alarmEngine

        // 1. De-duplicate.
        val isNew = processed.markProcessed(signal.signalId)
        if (!isNew) {
            Log.i(TAG, "Duplicate signal ${signal.signalId} — ignoring.")
            return
        }

        // 2. Persist locally.
        history.append(signal.copy(status = SignalStatus.received))

        // 3. Route.
        when (signal.type) {
            SignalType.message -> {
                if (settings.fullscreenMessageEnabled) {
                    // Open the full-screen alarm activity in "message" mode.
                    val intent = android.content.Intent(context, com.signal.receiver.ui.alarm.AlarmActivity::class.java).apply {
                        flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK
                        putExtra(com.signal.receiver.util.Constants.EXTRA_SIGNAL_ID, signal.signalId)
                        putExtra(com.signal.receiver.util.Constants.EXTRA_SIGNAL_TYPE, signal.type.name)
                        putExtra(com.signal.receiver.util.Constants.EXTRA_TITLE, signal.title)
                        putExtra(com.signal.receiver.util.Constants.EXTRA_MESSAGE, signal.message)
                        putExtra(com.signal.receiver.util.Constants.EXTRA_SENDER, signal.sender)
                        putExtra(com.signal.receiver.util.Constants.EXTRA_TIMESTAMP, signal.createdAt)
                    }
                    context.startActivity(intent)
                } else {
                    notification.showMessageNotification(signal)
                }
            }
            SignalType.alarm, SignalType.both -> {
                engine.startForSignal(signal)
                // The AlarmService builds the foreground notification with the
                // full-screen intent — no need to post a separate one.
            }
        }

        // 4. Mark delivered (best-effort; if Firestore is offline, skip).
        runCatching { app.firestoreRepository.markSignalDelivered(signal.signalId) }
            .onFailure { Log.w(TAG, "Could not mark delivered: ${it.message}") }
    }
}
