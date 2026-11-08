package com.signal.receiver.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.storage.AppSettings
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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

    /** v1.23.33 (audit M-34): the permission snapshot the combine block
     *  falls back to; refreshPermissions keeps it fresh. */
    @Volatile private var permSnapshot: HomeUiState? = null

    private val _ui = MutableStateFlow(HomeUiState())
    val ui: StateFlow<HomeUiState> = _ui

    init {
        viewModelScope.launch {
            // v1.23.12 (audit 10): the permission flags are read ONCE, on the
            // FIRST emission — the old combine re-ran all ~15 synchronous
            // binder calls (checkSelfPermission / Settings managers / AppOps)
            // on EVERY emission of either source: every received signal (each
            // history append), every settings write (including the
            // fcmRegistered flip this VM's own refresh() causes) re-swept
            // them on Main. [refreshPermissions] (v1.23.10) owns the flags
            // from here on — the Setup screen's live poll, every ON_RESUME
            // path (Onboarding / KidStatus / HomeScreen) and the Grant-button
            // callbacks all re-read them on demand.
            // v1.23.33 (audit M-34): promoted to a field so
            // refreshPermissions can refresh it too — the first emission's
            // snapshot used to be cached FOREVER, and every later
            // settings/history emission re-asserted the STALE flags over a
            // fresh refresh (OK rows flipping back to Pending).
            app.settingsStore.data.combine(app.historyStore.history) { settings, history ->
                val p = permSnapshot ?: HomeUiState(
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
                ).also { permSnapshot = it }
                val lastSignal = history.firstOrNull()
                val lastAlarm = history.firstOrNull { it.type.name != "message" }
                HomeUiState(
                    fcmRegistered = settings.fcmRegistered,
                    fcmError = settings.fcmError,
                    deviceId = settings.deviceId,
                    ownerUid = settings.ownerUid,
                    online = true, // refreshed by refresh()
                    permNotifications = p.permNotifications,
                    permLocation = p.permLocation,
                    permMicrophone = p.permMicrophone,
                    permCamera = p.permCamera,
                    permOverlay = p.permOverlay,
                    permFullScreen = p.permFullScreen,
                    permDnd = p.permDnd,
                    permBattery = p.permBattery,
                    permScreenshot = p.permScreenshot,
                    permUsage = p.permUsage,
                    permDeviceAdmin = p.permDeviceAdmin,
                    permNotifListener = p.permNotifListener,
                    permCallsSms = p.permCallsSms,
                    permFiles = p.permFiles,
                    permLocalNetwork = p.permLocalNetwork,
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

    /**
     * v1.23.10 (field report 2026-11-05: "setup theke permission deuyar
     * poro kid app er setup screen e OK ashe na — kono Grant e abar chaple
     * tokhon OK hoy"): LOCAL-ONLY permission re-read. Every flag below is a
     * synchronous system call (checkSelfPermission / Settings.Secure /
     * system managers — milliseconds, zero network), so the Setup screen
     * can re-run this on every ON_RESUME and on a 1 s poll while it is
     * composed, keeping the OK/Pending rows LIVE without ever stacking the
     * 15 s-bounded FCM/Firestore housekeeping that [refresh] also performs.
     * Touches nothing else: FCM/history/online-flag semantics unchanged.
     */
    fun refreshPermissions() {
        _ui.update { it.copy(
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
        ) }
        // v1.23.33 (audit M-34): the refreshed flags become the snapshot —
        // the next settings/history emission builds on them instead of
        // clobbering them with the process-start values.
        permSnapshot = _ui.value
    }

    fun refresh() {
        viewModelScope.launch {
            // v1.23.3 (field report 2026-11-01: "permission dile shathey
            // shathey ok hoy na — pending thake, pore grant chap dile ok
            // hoy"): the permission rows are the REASON this function
            // exists, so they must update the instant a grant lands. The
            // old order ran the network housekeeping FIRST —
            // ensureRegistered() can sit on a 10 s FCM token fetch and
            // pingDevice() is a Firestore write (seconds online, an
            // UNBOUNDED hang offline; runCatching catches throws, not
            // suspends) — so a just-granted permission kept showing
            // "Pending" until some LATER refresh finally raced past the
            // network, which looked exactly like "you must press Grant
            // again for it to register".
            //
            // Now: the UI state goes FIRST (v1.23.10: via the shared
            // local-only [refreshPermissions], so the Setup screen's live
            // poll and this full refresh can never drift apart), and the
            // network calls follow, bounded, so a flaky network can never
            // stack up hung refresh coroutines either.
            refreshPermissions()
            // Network housekeeping AFTER the UI is already current —
            // re-register the FCM token if needed and refresh presence.
            // Bounded: the Firestore write does not fail fast on its own
            // while offline, and runCatching cannot rescue a suspension
            // that never resumes.
            withTimeoutOrNull(15_000L) {
                runCatching { app.fcmRegistrar.ensureRegistered() }
                runCatching {
                    app.firestoreRepository.pingDevice(
                        app.settingsStore.data.first().deviceId
                    )
                }
            }
        }
    }

    fun triggerTestAlarm() {
        app.alarmEngine.startForTest()
    }
}
