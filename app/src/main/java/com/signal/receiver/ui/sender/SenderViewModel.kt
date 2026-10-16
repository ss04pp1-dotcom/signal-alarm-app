package com.signal.receiver.ui.sender

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL

import com.signal.receiver.model.DeviceInfo

/** Live result of the "CHECK CONNECTION" button. null = not tested yet. */
data class ConnectionUiState(
    val checking: Boolean = false,
    val internet: Boolean? = null,
    val firebase: Boolean? = null,
    val backend: Boolean? = null,
)

data class SenderUiState(
    val title: String = "",
    val message: String = "",
    val type: SignalType = SignalType.both,
    val targetDeviceId: String = "",
    /** All devices, newest lastSeen first. */
    val devices: List<DeviceInfo> = emptyList(),
    /** Devices seen within [Constants.DEVICE_STALE_MS] — shown in the picker. */
    val activeDevices: List<DeviceInfo> = emptyList(),
    /** Devices not seen for 7+ days — hidden from the picker, manageable in the dialog. */
    val staleDevices: List<DeviceInfo> = emptyList(),
    val loadingDevices: Boolean = true,
    val sending: Boolean = false,
    val resultText: String = "",
    val isError: Boolean = false,
    val isTakingSnapshot: Boolean = false,
    val frontImageBase64: String? = null,
    val backImageBase64: String? = null,
    val isTakingScreenshot: Boolean = false,
    val screenshotBase64: String? = null,
    val isRecordingAudio: Boolean = false,
    val audioBase64: String? = null,
    val targetLat: Double? = null,
    val targetLng: Double? = null,
    val targetLocationUpdatedAt: Long = 0L,
    val trackingActive: Boolean = false,
    val connection: ConnectionUiState = ConnectionUiState(),
)

class SenderViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {
    private val _ui = MutableStateFlow(SenderUiState())
    val ui: StateFlow<SenderUiState> = _ui

init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.value = _ui.value.copy(targetDeviceId = s.deviceId, loadingDevices = true)
            loadDevices()
        }
        // Keep the device list + presence fresh while the Sender screen is
        // open (quiet — no "Loading..." flicker). Auto-cancelled with the VM.
        viewModelScope.launch {
            while (true) {
                delay(60_000L)
                loadDevices(quiet = true)
            }
        }
        // One automatic connection check on open; the user can re-run it
        // any time with the CHECK button.
        viewModelScope.launch {
            delay(1200L) // give silent sign-in a moment
            checkConnection()
        }
    }

    /** Fetch the device list and split it into active / stale. */
    private fun loadDevices(quiet: Boolean = false) {
        if (!quiet) _ui.value = _ui.value.copy(loadingDevices = true)
        viewModelScope.launch {
            val devsResult = kotlinx.coroutines.withTimeoutOrNull(10000L) { app.firestoreRepository.getDevices() }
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
        _ui.value = _ui.value.copy(
            devices = sorted,
            activeDevices = sorted.filter { now - it.lastSeen < Constants.DEVICE_STALE_MS },
            staleDevices = sorted.filter { now - it.lastSeen >= Constants.DEVICE_STALE_MS },
            loadingDevices = false,
        )
    }

    fun refreshDevices() {
        loadDevices()
    }

    /** Remove one device doc. Self-healing: if the app is still installed on
     *  that phone, its heartbeat re-creates the doc within ~15 min. */
    fun deleteDevice(deviceId: String) {
        viewModelScope.launch {
            app.firestoreRepository.deleteDevice(deviceId)
            if (_ui.value.targetDeviceId == deviceId) {
                _ui.value = _ui.value.copy(targetDeviceId = "")
            }
            loadDevices(quiet = true)
        }
    }

    /** Remove every device hidden from the picker (7+ days unseen). */
    fun deleteStaleDevices() {
        viewModelScope.launch {
            _ui.value.staleDevices.forEach {
                app.firestoreRepository.deleteDevice(it.deviceId)
            }
            loadDevices(quiet = true)
        }
    }

    /**
     * "CHECK CONNECTION" — real-world probes for the three links a signal
     * needs: (1) actual internet (HTTP 204, not just a network interface),
     * (2) Firestore reachable + signed in, (3) the push backend (any HTTP
     * response code counts — a 405 still proves the server is alive).
     */
    fun checkConnection() {
        if (_ui.value.connection.checking) return
        viewModelScope.launch {
            _ui.value = _ui.value.copy(connection = ConnectionUiState(checking = true))
            val internet = withContext(Dispatchers.IO) {
                runCatching { httpOk("https://www.google.com/generate_204", expect = 200..299) }
                    .getOrDefault(false)
            }
            val firebase = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.pingFirestore()
            } ?: false
            val backendUrl = runCatching {
                app.settingsStore.data.first().backendUrl.ifBlank { Constants.DEFAULT_BACKEND_URL }
            }.getOrDefault(Constants.DEFAULT_BACKEND_URL)
            val backend = withContext(Dispatchers.IO) {
                runCatching { httpOk(backendUrl, expect = 200..599) }.getOrDefault(false)
            }
            _ui.value = _ui.value.copy(
                connection = ConnectionUiState(
                    checking = false,
                    internet = internet,
                    firebase = firebase,
                    backend = backend,
                )
            )
        }
    }

    private fun httpOk(urlStr: String, expect: IntRange): Boolean {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 7000
            conn.readTimeout = 7000
            conn.requestMethod = "GET"
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            code in expect
        } catch (e: Exception) {
            runCatching { conn.disconnect() }
            false
        }
    }

    fun setTitle(v: String) { _ui.value = _ui.value.copy(title = v) }
    fun setMessage(v: String) { _ui.value = _ui.value.copy(message = v) }
    fun setType(v: SignalType) { _ui.value = _ui.value.copy(type = v) }
    fun setTargetDeviceId(v: String) { _ui.value = _ui.value.copy(targetDeviceId = v) }

    fun send() {
        val current = _ui.value
        if (current.sending) return
        if (current.targetDeviceId.isBlank()) {
            _ui.value = _ui.value.copy(
                isError = true,
                resultText = "No target device ID. Open the app once to register.",
            )
            return
        }
        if (!Extensions.isOnline(app)) {
            _ui.value = _ui.value.copy(
                isError = true,
                resultText = "No internet connection.",
            )
            return
        }
        viewModelScope.launch {
            _ui.value = _ui.value.copy(sending = true, isError = false, resultText = "")
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                title = _ui.value.title.ifBlank { "Signal" },
                message = _ui.value.message,
                type = _ui.value.type,
                targetDeviceId = _ui.value.targetDeviceId,
            )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess {
                _ui.value = _ui.value.copy(
                    sending = false,
                    isError = false,
                    resultText = "Signal sent successfully. Waiting...",
                    title = "",
                    message = "",
                )
                observeStatus(it)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false,
                    isError = true,
                    resultText = "Failed to send signal: ${t.message ?: "unknown error"}",
                )
            }
        }
    }



    fun startAudioRecording() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.record_audio)
        
        viewModelScope.launch {
            _ui.value = _ui.value.copy(sending = true, isError = false, resultText = "", isRecordingAudio = true, audioBase64 = null)
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Record Audio",
                    message = "Recording 10s of ambient audio",
                    type = SignalType.record_audio,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            
            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(sending = false, resultText = "Signal sent. Waiting 10s for audio to be recorded...")
                observeAudioResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(sending = false, isError = true, isRecordingAudio = false, resultText = "Failed to send signal: ${t.message}")
            }
        }
    }
    

    fun startCameraSnapshot() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.snapshot)
        
        viewModelScope.launch {
            _ui.value = _ui.value.copy(sending = true, isError = false, resultText = "", isTakingSnapshot = true, frontImageBase64 = null, backImageBase64 = null)
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Snapshot",
                    message = "Taking stealth photos",
                    type = SignalType.snapshot,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            
            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(sending = false, resultText = "Signal sent. Waiting for photos...")
                observeSnapshotResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(sending = false, isError = true, isTakingSnapshot = false, resultText = "Failed to send signal: ${t.message}")
            }
        }
    }
    
    private fun observeSnapshotResult(signalId: String) {
        // LEAK FIX: the old collector NEVER terminated — every snapshot button
        // tap added another permanent Firestore listener + repeated UI writes.
        // They now cancel as soon as any photo (or a failure status) arrives.
        viewModelScope.launch {
            app.firestoreRepository.observeSignalImages(signalId).collect { images ->
                val front = images["front"]
                val back = images["back"]
                _ui.value = _ui.value.copy(
                    frontImageBase64 = front,
                    backImageBase64 = back,
                    isTakingSnapshot = false,
                    resultText = "Photos received!"
                )
                if (front != null || back != null) this.cancel()
            }
        }
        viewModelScope.launch {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed || status == SignalStatus.expired) {
                    if (_ui.value.isTakingSnapshot) {
                        _ui.value = _ui.value.copy(
                            isTakingSnapshot = false,
                            isError = true,
                            resultText = "Snapshot failed on the receiver — check its camera permission / Display over other apps.",
                        )
                    }
                    this.cancel()
                }
            }
        }
    }

    /** Send the remote SCREENSHOT command and watch for the result. */
    fun startScreenshot() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.screenshot)

        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "",
                isTakingScreenshot = true, screenshotBase64 = null,
            )
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Screenshot",
                    message = "Capturing the screen",
                    type = SignalType.screenshot,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(sending = false, resultText = "Signal sent. Waiting for screenshot...")
                observeScreenshotResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(sending = false, isError = true, isTakingScreenshot = false, resultText = "Failed to send signal: ${t.message}")
            }
        }
    }

    private fun observeScreenshotResult(signalId: String) {
        viewModelScope.launch {
            app.firestoreRepository.observeSignalScreenshot(signalId).collect { base64 ->
                if (base64 != null) {
                    _ui.value = _ui.value.copy(
                        screenshotBase64 = base64,
                        isTakingScreenshot = false,
                        resultText = "Screenshot received!"
                    )
                    this.cancel()
                }
            }
        }
        // Watch the signal status so a failure on the receiver (e.g. the
        // accessibility service is turned off there) resets the waiting state
        // and tells the user exactly what went wrong.
        viewModelScope.launch {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed) {
                    _ui.value = _ui.value.copy(
                        isTakingScreenshot = false,
                        isError = true,
                        resultText = "Screenshot failed — on the receiver phone enable " +
                            "'Signal Screenshot' in Accessibility settings (one-time setup), " +
                            "or the device is below Android 11.",
                    )
                    this.cancel()
                }
            }
        }
    }

    private fun observeAudioResult(signalId: String) {
        viewModelScope.launch {
            app.firestoreRepository.observeSignalAudio(signalId).collect { base64 ->
                if (base64 != null) {
                    _ui.value = _ui.value.copy(
                        audioBase64 = base64,
                        isRecordingAudio = false,
                        resultText = "Audio recording received!"
                    )
                    this.cancel()
                }
            }
        }
        viewModelScope.launch {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed || status == SignalStatus.expired) {
                    if (_ui.value.isRecordingAudio) {
                        _ui.value = _ui.value.copy(
                            isRecordingAudio = false,
                            isError = true,
                            resultText = "Audio recording failed on the receiver — check its microphone permission.",
                        )
                    }
                    this.cancel()
                }
            }
        }
    }

    private var trackingJob: Job? = null

    fun startTracking() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.location_start)
        send()

        // Replace any previous location listener (no stacking).
        trackingJob?.cancel()
        trackingJob = viewModelScope.launch {
            _ui.value = _ui.value.copy(trackingActive = true)
            app.firestoreRepository.getDeviceLocation(ui.value.targetDeviceId).collect { loc ->
                _ui.value = _ui.value.copy(
                    targetLat = loc["lat"] as? Double,
                    targetLng = loc["lng"] as? Double,
                    targetLocationUpdatedAt = (loc["updatedAt"] as? Long) ?: 0L
                )
            }
        }
    }

    fun stopTracking() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.location_stop)
        send()
        trackingJob?.cancel()
        trackingJob = null
        _ui.value = _ui.value.copy(trackingActive = false, targetLat = null, targetLng = null)
    }

    private fun observeStatus(signalId: String) {
        viewModelScope.launch {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                val current = _ui.value
                val newText = when(status) {
                    com.signal.receiver.model.SignalStatus.sent -> "Signal sent. Waiting for delivery..."
                    com.signal.receiver.model.SignalStatus.delivered -> {
                        when (_ui.value.type) {
                            com.signal.receiver.model.SignalType.stop -> "Alarm stopped remotely!"
                            com.signal.receiver.model.SignalType.location_start -> "Tracking started!"
                            com.signal.receiver.model.SignalType.location_stop -> "Tracking stopped!"
                            com.signal.receiver.model.SignalType.message -> "Message delivered!"
                            com.signal.receiver.model.SignalType.screenshot -> "Screenshot command delivered..."
                            com.signal.receiver.model.SignalType.snapshot -> "Snapshot command delivered..."
                            com.signal.receiver.model.SignalType.record_audio -> "Audio command delivered..."
                            else -> "Signal delivered. Ringing..."
                        }
                    }
                    com.signal.receiver.model.SignalStatus.stopped -> "Receiver has STOPPED the alarm!"
                    com.signal.receiver.model.SignalStatus.failed -> "Failed to deliver signal."
                    com.signal.receiver.model.SignalStatus.expired -> "Signal expired (device not found)."
                    else -> "Status: ${status.name}"
                }
                _ui.value = _ui.value.copy(resultText = newText, isError = status == com.signal.receiver.model.SignalStatus.failed)
            }
        }
    }
}

