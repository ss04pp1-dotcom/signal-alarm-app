package com.signal.receiver.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.storage.AppSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class SettingsUiState(
    val deviceId: String = "",
    val deviceName: String = "",
    val fcmRegistered: Boolean = false,
    val fcmError: String = "",
    val ownerUid: String? = null,
    val alarmSoundUri: String = "",
    // Round 2 fix (senderui#6): the alarmVolume field is GONE — its slider
    // was the v1.23.46 (audit F-05) placebo removal, and this dead copy kept
    // suggesting a live setting existed. (AppSettings in storage/ still
    // carries the stored key for upgrade compatibility — that stays.)
    val vibrationEnabled: Boolean = true,
    val permNotifications: Boolean = false,
    val permFullScreen: Boolean = false,
    val permDnd: Boolean = false,
    val permBattery: Boolean = false,
    val permExactAlarms: Boolean = false,
    val permDataSaver: Boolean = false,
    val message: String? = null,
)

class SettingsViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    private val _refreshTrigger = MutableStateFlow(0)

    // v1.23.33 (audit L-47): the ~6 permissionManager BINDER calls run
    // only when the refresh TRIGGER moves (or on the first emission) —
    // every settings write used to re-query all the system services for
    // nothing.
    private var permSnapshot: SettingsUiState? = null
    private var permSnapshotTrig: Int? = null

    val ui: StateFlow<SettingsUiState> =
        combine(app.settingsStore.data, _message, _refreshTrigger) { s: AppSettings, msg: String?, trig: Int ->
            if (permSnapshot == null || permSnapshotTrig != trig) {
                permSnapshot = SettingsUiState(
                    permNotifications = app.permissionManager.hasNotificationPermission(),
                    permFullScreen = app.permissionManager.canUseFullScreenIntent(),
                    permDnd = app.permissionManager.hasDndAccess(),
                    permBattery = app.permissionManager.isBatteryOptimizationExempt(),
                    // v1.23.20 POWER & KEEP-ALIVE: the two grants that keep the
                    // phone reachable in the background — the exact-alarm
                    // special access (heartbeat) and Data Saver exemption
                    // (Firestore listener + uploads).
                    permExactAlarms = app.permissionManager.canScheduleExactAlarms(),
                    permDataSaver = app.permissionManager.isDataSaverExempt(),
                )
                permSnapshotTrig = trig
            }
            val p = permSnapshot!!
            SettingsUiState(
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                fcmRegistered = s.fcmRegistered,
                fcmError = s.fcmError,
                ownerUid = s.ownerUid,
                alarmSoundUri = s.alarmSoundUri,
                vibrationEnabled = s.vibrationEnabled,
                permNotifications = p.permNotifications,
                permFullScreen = p.permFullScreen,
                permDnd = p.permDnd,
                permBattery = p.permBattery,
                permExactAlarms = p.permExactAlarms,
                permDataSaver = p.permDataSaver,
                message = msg,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsUiState())

    
    // v1.23.12 (audit 9): single-flight + 15 s ceiling. HomeViewModel.refresh()
    // has had both since v1.23.3 (its own comment documents WHY: the Firestore
    // write does not fail fast while offline, and runCatching cannot rescue a
    // suspension that never resumes). This screen's refresh() had NEITHER and
    // fires on every ON_RESUME of Settings — an offline owner visiting
    // Settings repeatedly stacked suspended coroutines for the VM's lifetime
    // with no visible error.
    private var refreshInFlight = false

    fun refresh() {
        // Round 2 fix (senderui#7): bump the refresh TRIGGER immediately, not
        // after the 15 s FCM ensureRegistered. The permission StatusRows used
        // to stay stale when the owner returned from a system Settings page
        // while an earlier refresh was still in flight (single-flight returned
        // early, the trigger never moved) — a just-granted battery exemption
        // kept reading "Missing". The combine re-queries the binder flags the
        // moment the trigger moves; the network half keeps its single-flight.
        _refreshTrigger.value += 1
        if (refreshInFlight) return
        viewModelScope.launch {
            refreshInFlight = true
            try {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    runCatching { app.fcmRegistrar.ensureRegistered() }
                }
                _refreshTrigger.value += 1
            } finally {
                refreshInFlight = false
            }
        }
    }
    fun setVibration(v: Boolean) = viewModelScope.launch { app.settingsStore.setVibrationEnabled(v) }
    // v1.23.46 (audit F-05): setFullscreen / setVolume / setDefaultBehavior
    // removed with their placebo UI — nothing ever consumed the values.
    fun setAlarmSound(uri: String) = viewModelScope.launch { app.settingsStore.setAlarmSoundUri(uri) }

    fun testNotification() { app.notificationHelper.postTestNotification() }
    fun testAlarm() { app.alarmEngine.startForTest() }

    fun clearHistory() = viewModelScope.launch {
        app.historyStore.clear()
        _message.value = "History cleared."
    }

    fun clearMessage() { _message.value = null }

    val permissionManager: PermissionManager get() = app.permissionManager
}
