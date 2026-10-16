package com.signal.receiver.ui.sender

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.storage.OwnerMediaStore
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import com.signal.receiver.util.PayloadCrypto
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

/** State of a LIVE broadcast session (near-live audio or video feed). */
data class LiveStreamUiState(
    val active: Boolean = false,
    val kind: String = "audio",          // LiveStreamService.KIND_AUDIO / KIND_VIDEO
    val signalId: String = "",
    val audioChunksPlayed: Int = 0,
    val videoFrames: Int = 0,
    val latestFrameBase64: String? = null,
    val lastAudioBase64: String? = null,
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
    /** Owner-chosen ambient-audio duration (s) — 5..300, default 10. */
    val audioDurationSec: Int = Constants.AUDIO_DURATION_DEFAULT_SEC,
    val live: LiveStreamUiState = LiveStreamUiState(),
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

        // OWNER MEDIA VAULT: hydrate the locally saved LATEST audio / photos /
        // screenshot into the UI so they survive app restarts. The cloud copy
        // of every payload is wiped right after it is received, so this
        // phone's files are the ONLY copy that exists.
        viewModelScope.launch(Dispatchers.IO) {
            val audio = OwnerMediaStore.readAudioBase64(app)
            val front = OwnerMediaStore.readFrontBase64(app)
            val back = OwnerMediaStore.readBackBase64(app)
            val shot = OwnerMediaStore.readScreenshotBase64(app)
            if (audio != null || front != null || back != null || shot != null) {
                _ui.value = _ui.value.copy(
                    audioBase64 = audio ?: _ui.value.audioBase64,
                    frontImageBase64 = front ?: _ui.value.frontImageBase64,
                    backImageBase64 = back ?: _ui.value.backImageBase64,
                    screenshotBase64 = shot ?: _ui.value.screenshotBase64,
                )
            }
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
    fun setAudioDurationSec(v: Int) {
        _ui.value = _ui.value.copy(
            audioDurationSec = v.coerceIn(Constants.AUDIO_DURATION_MIN_SEC, Constants.AUDIO_DURATION_MAX_SEC)
        )
    }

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
        val duration = _ui.value.audioDurationSec

        viewModelScope.launch {
            _ui.value = _ui.value.copy(sending = true, isError = false, resultText = "", isRecordingAudio = true, audioBase64 = null)

            // PRIVACY FLOW (owner's request): a new recording must be the ONLY
            // audio that exists anywhere. Delete every previous audio doc in
            // Firestore, the local playback temp file AND the previously saved
            // local copy BEFORE sending — only the latest recording is ever
            // kept, and only on this phone.
            runCatching { java.io.File(app.cacheDir, "temp_playback.3gp").delete() }
            runCatching { OwnerMediaStore.clearAudio(app) }
            runCatching { app.firestoreRepository.clearPreviousAudio(_ui.value.targetDeviceId) }

            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Record Audio",
                    // The duration is parsed by the receiver (SignalHandler).
                    message = "Recording ${duration}s of ambient audio",
                    type = SignalType.record_audio,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(sending = false, resultText = "Signal sent. Waiting ${duration}s for audio to be recorded...")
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
            // PRIVACY: only the LATEST photos may exist — drop the previously
            // saved local copies AND any old cloud photo payloads before
            // requesting a new snapshot.
            runCatching { OwnerMediaStore.clearPhotos(app) }
            runCatching { app.firestoreRepository.clearPreviousImages(_ui.value.targetDeviceId) }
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
        // GATE FIX: the two collectors die TOGETHER — previously the survivor
        // of a failed attempt kept its Firestore listener open until the
        // ViewModel died (one dangling listener per attempt).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalImages(signalId).collect { images ->
                val front = images["front"]
                val back = images["back"]
                // OWNER PRIVACY: decode (encrypted or legacy-plain), keep ONE
                // local copy on THIS phone, then wipe the cloud copy.
                var frontBytes: ByteArray? = null
                var backBytes: ByteArray? = null
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    frontBytes = PayloadCrypto.decodePayload(front)
                        ?.also { OwnerMediaStore.saveFront(app, it) }
                    backBytes = PayloadCrypto.decodePayload(back)
                        ?.also { OwnerMediaStore.saveBack(app, it) }
                }
                if (frontBytes != null || backBytes != null) {
                    _ui.value = _ui.value.copy(
                        frontImageBase64 = frontBytes?.let { toPlainBase64(it) },
                        backImageBase64 = backBytes?.let { toPlainBase64(it) },
                        isTakingSnapshot = false,
                        resultText = "Photos received — saved on this phone (cloud copy deleted)."
                    )
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalImageFields(signalId)
                    }
                } else if (front != null || back != null) {
                    // A payload arrived but could not be decoded at all —
                    // still stop waiting, but tell the owner honestly.
                    _ui.value = _ui.value.copy(
                        isTakingSnapshot = false,
                        isError = true,
                        resultText = "Photos received but could not be decoded."
                    )
                }
                if (front != null || back != null) gate.cancel()
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed || status == SignalStatus.expired) {
                    if (_ui.value.isTakingSnapshot) {
                        _ui.value = _ui.value.copy(
                            isTakingSnapshot = false,
                            isError = true,
                            resultText = "Snapshot failed on the receiver — check its camera permission / Display over other apps.",
                        )
                    }
                    gate.cancel()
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
            // PRIVACY: only the LATEST screenshot may exist — drop the
            // previously saved local copy AND any old cloud photo payloads
            // before requesting a new one.
            runCatching { OwnerMediaStore.clearScreenshot(app) }
            runCatching { app.firestoreRepository.clearPreviousImages(_ui.value.targetDeviceId) }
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
        // GATE FIX: both collectors die together (see observeSnapshotResult).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalScreenshot(signalId).collect { base64 ->
                if (base64 != null) {
                    // Decode (encrypted or legacy-plain), keep ONE local copy
                    // on THIS phone, then wipe the cloud copy.
                    val bytes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        PayloadCrypto.decodePayload(base64)
                            ?.also { OwnerMediaStore.saveScreenshot(app, it) }
                    }
                    if (bytes != null) {
                        _ui.value = _ui.value.copy(
                            screenshotBase64 = toPlainBase64(bytes),
                            isTakingScreenshot = false,
                            resultText = "Screenshot received — saved on this phone (cloud copy deleted)."
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalScreenshotField(signalId)
                        }
                    } else {
                        _ui.value = _ui.value.copy(
                            isTakingScreenshot = false,
                            isError = true,
                            resultText = "Screenshot received but could not be decoded."
                        )
                    }
                    gate.cancel()
                }
            }
        }
        // Watch the signal status so a failure on the receiver (e.g. the
        // accessibility service is turned off there) resets the waiting state
        // and tells the user exactly what went wrong.
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed) {
                    _ui.value = _ui.value.copy(
                        isTakingScreenshot = false,
                        isError = true,
                        resultText = "Screenshot failed — on the receiver phone enable " +
                            "'Signal Screenshot' in Accessibility settings (one-time setup), " +
                            "or the device is below Android 11.",
                    )
                    gate.cancel()
                }
            }
        }
    }

    private fun observeAudioResult(signalId: String) {
        // GATE FIX: both collectors die together (see observeSnapshotResult).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalAudio(signalId).collect { base64 ->
                if (base64 != null) {
                    // OWNER PRIVACY: decode (encrypted or legacy-plain), keep
                    // ONE local copy on THIS phone, then wipe the cloud copy.
                    val bytes = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        PayloadCrypto.decodePayload(base64)
                            ?.also { OwnerMediaStore.saveAudio(app, it) }
                    }
                    if (bytes != null) {
                        _ui.value = _ui.value.copy(
                            audioBase64 = toPlainBase64(bytes),
                            isRecordingAudio = false,
                            resultText = "Audio received — saved on this phone (cloud copy deleted)."
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalAudioField(signalId)
                        }
                    } else {
                        _ui.value = _ui.value.copy(
                            isRecordingAudio = false,
                            isError = true,
                            resultText = "Audio received but could not be decoded."
                        )
                    }
                    gate.cancel()
                }
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                if (status == SignalStatus.failed || status == SignalStatus.expired) {
                    if (_ui.value.isRecordingAudio) {
                        _ui.value = _ui.value.copy(
                            isRecordingAudio = false,
                            isError = true,
                            resultText = "Audio recording failed on the receiver — check its microphone permission.",
                        )
                    }
                    gate.cancel()
                }
            }
        }
    }

    /** Fire-and-forget cloud wipe after a payload was received + saved
     *  locally. Best-effort with a timeout — a failed wipe (e.g. the phone
     *  went offline right then) is retried implicitly: the next capture of
     *  the same kind clears old docs via clearPreviousAudio / fresh doc. */
    private fun wipeCloudPayload(wipe: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8000L) { runCatching { wipe() } }
        }
    }

    private fun toPlainBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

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

    // ------------------------------------------------------------ LIVE broadcast

    private var liveJob: Job? = null
    private val liveSeenSeq = mutableSetOf<Int>()
    private val liveAudioQueue = ArrayDeque<Pair<Int, String>>() // seq → base64 WAV
    private var livePlayer: android.media.MediaPlayer? = null
    private var livePlaying = false

    /** Start a near-LIVE audio broadcast from the target phone. */
    fun startLiveAudio() {
        startLiveStream(SignalType.live_audio, "Live audio broadcast", com.signal.receiver.live.LiveStreamService.KIND_AUDIO)
    }

    /** Start a near-LIVE front-camera video feed from the target phone. */
    fun startLiveVideo() {
        startLiveStream(SignalType.live_video, "Live video broadcast", com.signal.receiver.live.LiveStreamService.KIND_VIDEO)
    }

    private fun startLiveStream(type: SignalType, title: String, kind: String) {
        if (ui.value.targetDeviceId.isBlank()) return
        if (_ui.value.live.active) return
        setType(type)

        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "",
                live = LiveStreamUiState(active = true, kind = kind),
            )
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = title,
                    message = title,
                    type = type,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "LIVE $kind started — streaming...",
                    live = _ui.value.live.copy(signalId = signalId),
                )
                collectLiveChunks(signalId, kind)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false, isError = true,
                    resultText = "Failed to start live stream: ${t.message}",
                    live = LiveStreamUiState(),
                )
            }
        }
    }

    /** Owner-tapped STOP LIVE: tell the receiver to stop, drop our listener. */
    fun stopLiveStream(keepResultText: Boolean = true) {
        if (!_ui.value.live.active) return
        viewModelScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8000L) {
                app.firestoreRepository.sendSignal(
                    title = "Stop live",
                    message = "Stopping live broadcast",
                    type = SignalType.stop,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            }
        }
        endLiveStreamLocally(keepResultText)
    }

    private fun endLiveStreamLocally(keepResultText: Boolean) {
        // Sweep any leftover chunk docs of THIS stream (the receiver may
        // still write a few for a moment after STOP — those get swept by the
        // next stream's docs; chunks are encrypted, so leftovers are inert).
        val sid = _ui.value.live.signalId
        if (sid.isNotBlank()) {
            viewModelScope.launch {
                kotlinx.coroutines.withTimeoutOrNull(8000L) {
                    app.firestoreRepository.deleteAllLiveChunks(sid)
                }
            }
        }
        liveJob?.cancel()
        liveJob = null
        liveSeenSeq.clear()
        liveAudioQueue.clear()
        livePlaying = false
        runCatching { livePlayer?.release() }
        livePlayer = null
        _ui.value = _ui.value.copy(
            live = LiveStreamUiState(),
            resultText = if (keepResultText) "Live broadcast ended." else _ui.value.resultText,
        )
    }

    private fun collectLiveChunks(signalId: String, kind: String) {
        liveJob?.cancel()
        liveSeenSeq.clear()
        liveJob = viewModelScope.launch {
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    if (!liveSeenSeq.add(seq)) return@observeLiveChunks  // dedupe
                    // Chunks are encrypted in the cloud (owner-only privacy)
                    // — decode here, then hand PLAIN base64 to the existing
                    // playback / frame-render paths.
                    val plainBytes = PayloadCrypto.decodePayload(data)
                        ?: return@observeLiveChunks
                    val plainB64 = toPlainBase64(plainBytes)
                    if (chunkKind == "video") {
                        _ui.value = _ui.value.copy(
                            live = _ui.value.live.copy(
                                videoFrames = _ui.value.live.videoFrames + 1,
                                latestFrameBase64 = plainB64,
                            )
                        )
                    } else {
                        liveAudioQueue.addLast(seq to plainB64)
                        maybePlayNextLiveChunk(signalId)
                    }
                    // Consume server-side too (keeps Firestore storage clean).
                    app.firestoreRepository.deleteLiveChunk(signalId, seq)
                },
                onError = { },
            ).collect { /* events arrive via onChunk */ }
        }
    }

    /** Sequential playback of the live audio chunks (near-live listening). */
    private fun maybePlayNextLiveChunk(signalId: String) {
        if (livePlaying) return
        val next = liveAudioQueue.removeFirstOrNull() ?: return
        livePlaying = true
        viewModelScope.launch {
            val file = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    java.io.File(app.cacheDir, "live_${signalId}_${next.first}.wav").apply {
                        writeBytes(android.util.Base64.decode(next.second, android.util.Base64.DEFAULT))
                    }
                }.getOrNull()
            }
            if (file == null) {
                livePlaying = false
                _ui.value = _ui.value.copy(
                    live = _ui.value.live.copy(audioChunksPlayed = _ui.value.live.audioChunksPlayed + 1)
                )
                maybePlayNextLiveChunk(signalId)
                return@launch
            }
            try {
                val mp = android.media.MediaPlayer()
                livePlayer = mp
                mp.setDataSource(file.absolutePath)
                mp.prepare()
                mp.setOnCompletionListener {
                    runCatching { it.release() }
                    if (livePlayer === mp) livePlayer = null
                    livePlaying = false
                    file.delete()
                    _ui.value = _ui.value.copy(
                        live = _ui.value.live.copy(audioChunksPlayed = _ui.value.live.audioChunksPlayed + 1)
                    )
                    maybePlayNextLiveChunk(signalId)
                }
                mp.start()
            } catch (e: Exception) {
                runCatching { livePlayer?.release() }
                livePlayer = null
                livePlaying = false
                file.delete()
                _ui.value = _ui.value.copy(
                    live = _ui.value.live.copy(audioChunksPlayed = _ui.value.live.audioChunksPlayed + 1)
                )
                maybePlayNextLiveChunk(signalId)
            }
        }
    }

    override fun onCleared() {
        // Release the live player; the receiver's stream self-caps safely.
        runCatching { livePlayer?.release() }
        livePlayer = null
        super.onCleared()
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
                            com.signal.receiver.model.SignalType.live_audio -> "LIVE audio starting on the target phone..."
                            com.signal.receiver.model.SignalType.live_video -> "LIVE video starting on the target phone..."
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

