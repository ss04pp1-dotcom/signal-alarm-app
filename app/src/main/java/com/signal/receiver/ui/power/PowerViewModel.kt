package com.signal.receiver.ui.power

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.admin.AdminPowers
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v1.23.21 POWER CONSOLE — the ViewModel behind the owner's new POWER tab.
 *
 * Deliberately small: it keeps its OWN device list + selection (the same
 * 60 s quiet refresh as the Sender), reads the selected phone's live
 * powerCfg from the device doc, and offers exactly three command shapes:
 *
 *  - [sendPower]  — one AdminPowers key (the TOGGLE / PICKER screens)
 *  - [lockNow] / [setPin] / [wipeNow] — the three v1.23.19 action powers
 *    re-homed on their own screens (same signal types, same wire)
 *  - [toggleCameraBlock] — the camera block, the fourth v1.23.19 power
 *
 * The toggle discipline is the proven camBlockedOn shape: write the FULL
 * powerCfg device-doc field FIRST (source of truth, survives an offline
 * kid), then fire the one-key admin_power signal (instant effect when the
 * phone is reachable), then refresh the doc so the screens re-read live
 * state. The kid's presence tick re-asserts everything (~15 min worst
 * case), so nothing depends on the signal alone.
 */
class PowerViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(PowerUiState())
    val ui: StateFlow<PowerUiState> = _ui

    private var userPickedTarget = false

    init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.value = _ui.value.copy(
                targetDeviceId = s.deviceId,
                ownDeviceId = s.deviceId,
                loadingDevices = true,
            )
            loadDevices()
        }
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(60_000L)
                loadDevices(quiet = true)
            }
        }
    }

    /** ON_RESUME of the Power screens — re-reads grants + device docs. */
    fun refresh() {
        refreshLocalGrants()
        loadDevices(quiet = true)
    }

    /** The keep-alive grants of THIS phone (the local Power group). */
    private fun refreshLocalGrants() {
        val pm = app.permissionManager
        _ui.value = _ui.value.copy(
            permBattery = pm.isBatteryOptimizationExempt(),
            permExactAlarms = pm.canScheduleExactAlarms(),
            permDataSaver = pm.isDataSaverExempt(),
        )
    }

    private fun loadDevices(quiet: Boolean = false) {
        if (!quiet) _ui.value = _ui.value.copy(loadingDevices = true)
        viewModelScope.launch {
            refreshLocalGrants()
            val devsResult = withTimeoutOrNull(10_000L) { app.firestoreRepository.getDevices() }
            when {
                devsResult == null -> if (!quiet) _ui.value = _ui.value.copy(loadingDevices = false)
                devsResult.isSuccess -> applyDevices(devsResult.getOrDefault(emptyList()))
                else -> if (!quiet) _ui.value = _ui.value.copy(loadingDevices = false)
            }
        }
    }

    private fun applyDevices(devs: List<DeviceInfo>) {
        val now = System.currentTimeMillis()
        val sorted = devs.sortedByDescending { it.lastSeen }
        val next = _ui.value.copy(
            devices = sorted,
            activeDevices = sorted.filter { now - it.lastSeen < Constants.DEVICE_STALE_MS },
            loadingDevices = false,
        )
        // The Sender's auto-select rule: while the target is still the
        // untouched default (this own phone), exactly ONE other phone is
        // obviously the intended target.
        val own = next.ownDeviceId
        if (!userPickedTarget && own.isNotBlank() && next.targetDeviceId == own) {
            val others = sorted.filter { it.deviceId != own }
            if (others.size == 1) {
                _ui.value = next.copy(targetDeviceId = others.first().deviceId)
                return
            }
        }
        _ui.value = next
    }

    fun select(deviceId: String) {
        userPickedTarget = true
        _ui.value = _ui.value.copy(targetDeviceId = deviceId, isError = false, resultText = "")
    }

    /** The currently selected OTHER phone (null = own phone / none). */
    fun selectedDevice(): DeviceInfo? = _ui.value.devices
        .find { it.deviceId == _ui.value.targetDeviceId }

    fun selectedCfg(): Map<String, Long> =
        AdminPowers.parse(selectedDevice()?.powerCfg)

    /** The Power screens' LOCAL group needs the grant checkers + openers. */
    val permissionManager: com.signal.receiver.permission.PermissionManager
        get() = app.permissionManager

    // ------------------------------------------------------ power toggles

    /**
     * One AdminPowers key, TOGGLE or PICKER — full cfg doc write + one-key
     * signal + doc refresh (the camBlockedOn discipline, see class doc).
     */
    fun sendPower(key: String, value: Long, successText: String) {
        val dev = selectedDevice() ?: run {
            _ui.value = _ui.value.copy(
                isError = true,
                resultText = "Pick the other phone first (top of this screen).",
            )
            return
        }
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, isError = false, resultText = "")
            val newCfg = AdminPowers.merge(dev.powerCfg, key, value)
            val fieldOk = runCatching {
                withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDevicePowerCfg(dev.deviceId, newCfg)
                }
            }.getOrNull()?.isSuccess == true
            val signalOk = runCatching {
                withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Power setting",
                        message = "$key=$value",
                        type = SignalType.admin_power,
                        targetDeviceId = dev.deviceId,
                    )
                }
            }.getOrNull()?.isSuccess == true
            _ui.value = _ui.value.copy(
                busy = false,
                resultText = when {
                    fieldOk || signalOk -> successText
                    else -> "Could not send — check your connection and try again."
                },
                isError = !(fieldOk || signalOk),
            )
            loadDevices(quiet = true)
        }
    }

    // ------------------------------------------------------ action powers

    /** LOCK SCREEN NOW (the v1.23.19 power, its own screen). */
    fun lockNow() {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, isError = false, resultText = "")
            val result = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote lock",
                    message = "Lock now",
                    type = SignalType.lock_now,
                    targetDeviceId = dev.deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.value = _ui.value.copy(
                    busy = false,
                    resultText = "Lock command sent — the screen goes dark the moment it arrives.",
                )
                observeSignal(id, "Locked.", "Lock failed: ", "Lock command expired (phone unreachable).")
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                )
            }
        }
    }

    /** SET NEW UNLOCK PIN (the v1.23.19 power, its own screen). */
    fun setPin(pin: String) {
        if (!com.signal.receiver.admin.SecurityAdmin.isValidUnlockPin(pin)) {
            _ui.value = _ui.value.copy(
                isError = true,
                resultText = "PIN must be 4-16 letters/digits, no spaces.",
            )
            return
        }
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, isError = false, resultText = "")
            val result = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote password change",
                    message = pin,
                    type = SignalType.set_password,
                    targetDeviceId = dev.deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.value = _ui.value.copy(
                    busy = false,
                    resultText = "PIN command sent — waiting for the other phone…",
                )
                observeSignal(
                    id,
                    "New PIN applied on that phone. The old PIN/pattern no longer works.",
                    "The phone refused the PIN: ",
                    "PIN command expired (phone unreachable).",
                )
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                )
            }
        }
    }

    /** FACTORY RESET (the v1.23.19 power, its own screen). [external] adds
     *  the SD-card / shared-storage erase (v1.23.21). */
    fun wipeNow(external: Boolean) {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, isError = false, resultText = "")
            val result = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote wipe",
                    message = if (external) "Factory reset now (ext)" else "Factory reset now",
                    type = SignalType.wipe_now,
                    targetDeviceId = dev.deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.value = _ui.value.copy(
                    busy = false,
                    resultText = "Wipe command sent — waiting for the other phone…",
                )
                observeSignal(
                    id,
                    "💥 Factory reset STARTED on that phone — it reboots empty within a few minutes. " +
                        "This app is erased with everything else; no further reports will arrive.",
                    "The phone refused the wipe: ",
                    "Wipe command expired (phone unreachable).",
                )
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                )
            }
        }
    }

    /** CAMERA BLOCK (the v1.23.19 power, its own screen) — the exact
     *  Sender's toggleCameraBlock shape (doc field + signal). */
    fun toggleCameraBlock(on: Boolean) {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(busy = true, isError = false, resultText = "")
            val fieldOk = runCatching {
                withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDeviceCamBlockedOn(dev.deviceId, on)
                }
            }.getOrNull()?.isSuccess == true
            val signalOk = runCatching {
                withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Camera block",
                        message = if (on) "on" else "off",
                        type = SignalType.camera_block,
                        targetDeviceId = dev.deviceId,
                    )
                }
            }.getOrNull()?.isSuccess == true
            _ui.value = _ui.value.copy(
                busy = false,
                resultText = when {
                    fieldOk || signalOk ->
                        if (on) "Camera BLOCKED on that phone — every camera app there now shows " +
                            "black. Your OWN camera commands still work (they lift the block " +
                            "for the capture and restore it right after)."
                        else "Camera UNBLOCKED on that phone."
                    else -> "Could not toggle the camera block — check your connection and try again."
                },
                isError = !(fieldOk || signalOk),
            )
            loadDevices(quiet = true)
        }
    }

    // ------------------------------------------------------ helpers

    private fun tellPickTarget() {
        _ui.value = _ui.value.copy(
            isError = true,
            resultText = "Pick the other phone first (top of this screen).",
        )
    }

    /** Light ack-follow for the three action powers (delivered / failed /
     *  expired with reason) — the Sender's observe*Result shape, compact. */
    private fun observeSignal(
        signalId: String,
        deliveredText: String,
        failedPrefix: String,
        expiredText: String,
    ) {
        viewModelScope.launch {
            withTimeoutOrNull(120_000L) {
                app.firestoreRepository.observeSignalStatusWithReason(signalId)
                    .collect { (status, reason) ->
                        when (status) {
                            SignalStatus.delivered -> {
                                _ui.value = _ui.value.copy(
                                    resultText = deliveredText, isError = false,
                                )
                                this@withTimeoutOrNull.cancel()
                            }
                            SignalStatus.failed -> {
                                _ui.value = _ui.value.copy(
                                    resultText = failedPrefix +
                                        (reason?.take(120) ?: "refused"),
                                    isError = true,
                                )
                                this@withTimeoutOrNull.cancel()
                            }
                            SignalStatus.expired -> {
                                _ui.value = _ui.value.copy(
                                    resultText = expiredText, isError = true,
                                )
                                this@withTimeoutOrNull.cancel()
                            }
                            else -> Unit
                        }
                    }
            }
        }
    }
}

/** v1.23.21 POWER CONSOLE UI state. */
data class PowerUiState(
    val devices: List<DeviceInfo> = emptyList(),
    val activeDevices: List<DeviceInfo> = emptyList(),
    val targetDeviceId: String = "",
    val ownDeviceId: String = "",
    val loadingDevices: Boolean = true,
    /** Any power command is in flight (toggles pickers actions). */
    val busy: Boolean = false,
    val resultText: String = "",
    val isError: Boolean = false,
    // --- this phone's keep-alive grants (the local Power group) ---
    val permBattery: Boolean = true,
    val permExactAlarms: Boolean = true,
    val permDataSaver: Boolean = true,
)
