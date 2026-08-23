package com.signal.receiver.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalType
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
    val alarmVolume: Int = 70,
    val vibrationEnabled: Boolean = true,
    val fullscreenMessageEnabled: Boolean = true,
    val defaultBehavior: SignalType = SignalType.both,
    val backendUrl: String = "",
    val permNotifications: Boolean = false,
    val permFullScreen: Boolean = false,
    val permDnd: Boolean = false,
    val permBattery: Boolean = false,
    val message: String? = null,
)

class SettingsViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    private val _refreshTrigger = MutableStateFlow(0)

    val ui: StateFlow<SettingsUiState> =
        combine(app.settingsStore.data, _message, _refreshTrigger) { s: AppSettings, msg: String?, _ ->
            SettingsUiState(
                deviceId = s.deviceId,
                deviceName = s.deviceName,
                fcmRegistered = s.fcmRegistered,
                fcmError = s.fcmError,
                ownerUid = s.ownerUid,
                alarmSoundUri = s.alarmSoundUri,
                alarmVolume = s.alarmVolume,
                vibrationEnabled = s.vibrationEnabled,
                fullscreenMessageEnabled = s.fullscreenMessageEnabled,
                defaultBehavior = s.defaultBehavior,
            backendUrl = s.backendUrl,
                permNotifications = app.permissionManager.hasNotificationPermission(),
                permFullScreen = app.permissionManager.canUseFullScreenIntent(),
                permDnd = app.permissionManager.hasDndAccess(),
                permBattery = app.permissionManager.isBatteryOptimizationExempt(),
                message = msg,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, SettingsUiState())

    
    fun refresh() {
        viewModelScope.launch {
            runCatching { app.fcmRegistrar.ensureRegistered() }
            _refreshTrigger.value += 1
        }
    }
    fun setVibration(v: Boolean) = viewModelScope.launch { app.settingsStore.setVibrationEnabled(v) }
    fun setFullscreen(v: Boolean) = viewModelScope.launch { app.settingsStore.setFullscreenMessageEnabled(v) }
    fun setVolume(v: Int) = viewModelScope.launch { app.settingsStore.setAlarmVolume(v) }
    fun setBackendUrl(url: String) = viewModelScope.launch { app.settingsStore.setBackendUrl(url) }
    fun setDefaultBehavior(t: SignalType) = viewModelScope.launch { app.settingsStore.setDefaultBehavior(t) }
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
