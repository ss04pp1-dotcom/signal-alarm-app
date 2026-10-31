package com.signal.receiver.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.storage.AppSettings
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class HomeUiState(
    val fcmRegistered: Boolean = false,
    val fcmError: String = "",
    val deviceId: String = "",
    val ownerUid: String? = null,
    val online: Boolean = true,
    val permNotifications: Boolean = false,
    val permLocation: Boolean = false,
    val permMicrophone: Boolean = false,
    val permCamera: Boolean = false,
    val permOverlay: Boolean = false,
    val permFullScreen: Boolean = false,
    val permDnd: Boolean = false,
    val permBattery: Boolean = false,
    val permScreenshot: Boolean = false,
    val permUsage: Boolean = false,
    val permDeviceAdmin: Boolean = false,
    /** v1.9.0: Notification access granted for the WhatsApp/Messenger
     *  notification listener (kid-phone monitoring feature). */
    val permNotifListener: Boolean = false,
    /** v1.9.0: READ_CALL_LOG + READ_SMS granted (call-log / SMS report). */
    val permCallsSms: Boolean = false,
    /** v1.12.0: All files access granted (file-manager browse + download). */
    val permFiles: Boolean = false,
    /** v1.22.35: ACCESS_LOCAL_NETWORK granted (Android 16+; Android 17
     *  enforces it for target-37 apps — LAN-direct WebRTC). Optional,
     *  never counted in allCritical: the STUN/TURN relay keeps realtime
     *  alive without it. */
    val permLocalNetwork: Boolean = false,
    /** v1.10.3: true once the real (DataStore-backed) state has been emitted
     *  at least once — lets the kid home screen wait before auto-triggering
     *  the permission flow, instead of firing on the all-false default. */
    val loaded: Boolean = false,
    val onboardingDone: Boolean = false,
    val lastSignalAt: Long? = null,
    val lastAlarmAt: Long? = null,
    val lastSignalPreview: String = "",
) {
    // v1.22.6 (stealth): on the kid build permNotifications is DELIBERATELY
    // absent from "critical" — the kid app never asks for it, so counting it
    // would leave allCritical false forever, and with it the kid home's red
    // security FAB + the auto permission chain would stay armed for good.
    // On the full (owner) build it stays a real critical permission.
    val allCritical: Boolean get() = (AppMode.KID || permNotifications) && permFullScreen && permBattery && permLocation && permMicrophone && permCamera && permOverlay && permScreenshot
    val fcmStatusText: String get() = if (fcmRegistered) "Registered" else if (fcmError.isNotBlank()) "Failed: $fcmError" else "Pending"
    val connStatusText: String get() = if (online) "Connected" else "Offline"
}

class HomeViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(HomeUiState())
    val ui: StateFlow<HomeUiState> = _ui

    init {
        viewModelScope.launch {
            app.settingsStore.data.combine(app.historyStore.history) { settings, history ->
                val lastSignal = history.firstOrNull()
                val lastAlarm = history.firstOrNull { it.type.name != "message" }
                HomeUiState(
                    fcmRegistered = settings.fcmRegistered,
                    fcmError = settings.fcmError,
                    deviceId = settings.deviceId,
                    ownerUid = settings.ownerUid,
                    online = true, // refreshed by refresh()
                    permNotifications = app.permissionManager.hasNotificationPermission(),
                    permLocation = app.permissionManager.hasLocationPermission(),
                    permMicrophone = app.permissionManager.hasMicrophonePermission(),
                    permCamera = app.permissionManager.hasCameraPermission(),
                    permOverlay = app.permissionManager.hasOverlayPermission(),
                    permFullScreen = app.permissionManager.canUseFullScreenIntent(),
                    permDnd = app.permissionManager.hasDndAccess(),
                    permBattery = app.permissionManager.isBatteryOptimizationExempt(),
                    permScreenshot = app.permissionManager.isScreenshotServiceEnabled(),
                    permUsage = app.permissionManager.isUsageAccessGranted(),
                    permDeviceAdmin = app.permissionManager.isDeviceAdminEnabled(),
                    permNotifListener = app.permissionManager.isNotificationListenerEnabled(),
                    permCallsSms = app.permissionManager.hasCallSmsPermissions(),
                    permFiles = app.permissionManager.hasAllFilesAccess(),
                    permLocalNetwork = app.permissionManager.hasLocalNetworkPermission(),
                    loaded = true,
                    onboardingDone = settings.onboardingDone,
                    lastSignalAt = lastSignal?.receivedAt,
                    lastAlarmAt = lastAlarm?.receivedAt,
                    lastSignalPreview = lastSignal?.message?.let { Extensions.truncate(it, 60) } ?: "",
                )
            }.collect { state ->
                // Refresh the online flag quickly (cheap).
                _ui.value = state.copy(online = Extensions.isOnline(app))
            }
        }
    }

    fun refresh() {
        viewModelScope.launch {
            // Re-register FCM token if needed.
            runCatching { app.fcmRegistrar.ensureRegistered() }
            runCatching { app.firestoreRepository.pingDevice(app.settingsStore.data.first().deviceId) }
            // Force a re-emit of the UI state.
            _ui.value = _ui.value.copy(
                permNotifications = app.permissionManager.hasNotificationPermission(),
                    permLocation = app.permissionManager.hasLocationPermission(),
                    permMicrophone = app.permissionManager.hasMicrophonePermission(),
                    permCamera = app.permissionManager.hasCameraPermission(),
                    permOverlay = app.permissionManager.hasOverlayPermission(),
                permFullScreen = app.permissionManager.canUseFullScreenIntent(),
                permDnd = app.permissionManager.hasDndAccess(),
                permBattery = app.permissionManager.isBatteryOptimizationExempt(),
                permScreenshot = app.permissionManager.isScreenshotServiceEnabled(),
                permUsage = app.permissionManager.isUsageAccessGranted(),
                permDeviceAdmin = app.permissionManager.isDeviceAdminEnabled(),
                permNotifListener = app.permissionManager.isNotificationListenerEnabled(),
                permCallsSms = app.permissionManager.hasCallSmsPermissions(),
                permFiles = app.permissionManager.hasAllFilesAccess(),
                permLocalNetwork = app.permissionManager.hasLocalNetworkPermission(),
                loaded = true,
                online = Extensions.isOnline(app),
            )
        }
    }

    fun triggerTestAlarm() {
        app.alarmEngine.startForTest()
    }
}
