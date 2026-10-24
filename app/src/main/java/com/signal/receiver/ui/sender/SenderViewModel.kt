package com.signal.receiver.ui.sender

import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.files.FileBrowser
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.storage.OwnerMediaStore
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import com.signal.receiver.util.PayloadCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.realtime.RealtimeClient
import com.signal.receiver.realtime.RtAudioRoute
import com.signal.receiver.realtime.RealtimeService
import com.signal.receiver.realtime.RealtimeSignaling
import org.webrtc.VideoTrack

/** v1.6.1: overall wait limit for a screenshot reply from the receiver
 *  (covers wake + up to 3 capture attempts + 2 upload attempts). */
private const val SCREENSHOT_WAIT_TIMEOUT_MS = 45_000L

/**
 * v1.19.3: hard ceiling for the photo wait (screenshots got one in v1.6.1,
 * photos never did — a kid that died mid-capture left this screen counting
 * seconds forever). 90 s covers the kid's worst capture chain (~72 s incl.
 * the dim-wake retry layer) plus the per-photo upload window.
 */
private const val PHOTO_WAIT_TIMEOUT_MS = 90_000L

/**
 * v1.19.4: how long the LINK ACCOUNT card follows the sent signal's fate
 * (kid polls within ~45-55 s when its app is alive; the foreground-guarded
 * apply of v1.19.4 can legitimately take a couple of minutes on a slow
 * link). Poll cadence for the watcher itself.
 */
private const val LINK_WATCH_MS = 4 * 60_000L
private const val LINK_POLL_MS = 6_000L

/** Live result of the "CHECK CONNECTION" button. null = not tested yet. */
data class ConnectionUiState(
    val checking: Boolean = false,
    val internet: Boolean? = null,
    val firebase: Boolean? = null,
    val backend: Boolean? = null,
    /** v1.13.0: minutes since the RECEIVER phone's last heartbeat
     *  (null = unknown). The old check proved the OWNER's links were fine
     *  while the target phone lay dead in Doze — the exact reason “check
     *  says all OK” but live stayed stuck on “connecting”. */
    val receiverLastSeenMin: Long? = null,
)

/** State of a LIVE broadcast session (near-live audio, video or screen feed). */
data class LiveStreamUiState(
    val active: Boolean = false,
    val kind: String = "audio",          // LiveStreamService.KIND_AUDIO / KIND_VIDEO / KIND_SCREEN
    val signalId: String = "",
    val audioChunksPlayed: Int = 0,
    // v1.22.3 (audit H10): videoFrames + latestFrameBase64 MOVED OUT (they
    // changed on EVERY frame) — frames now ride [SenderViewModel.liveFrame];
    // the "Frames received" readout reads that flow's seq.
    val lastAudioBase64: String? = null,
    // v1.10.8: live delivery feedback so the owner SEES what is happening
    // instead of staring at "Waiting for the first frame…" forever:
    //   sent     — command written, phone has not picked it up yet
    //   stalled  — 20 s without the phone picking it up (frozen process —
    //               measured in the wild: restart commands took ~2 MINUTES
    //               to reach a frozen kid phone, 2 s while warm)
    //   delivered— phone picked the command up, stream is starting
    //   live     — first chunk arrived, frames/sound are flowing
    //   failed   — the phone reported why it cannot stream (e.g. camera
    //               permission missing) — see [statusText]
    val phase: String = "",
    val statusText: String = "",
)

/** State of a REALTIME (direct P2P) session — v1.7.0. */
data class RtUiState(
    /** Connectivity CHECK result (null = never run / re-running). */
    val checking: Boolean = false,
    val checkOk: Boolean? = null,
    val checkText: String = "",
    /** Live stream state. */
    val active: Boolean = false,
    val kind: String = "",             // audio | camera | screen
    val phase: String = "",            // connecting | live | stopped | failed
    val statusText: String = "",
    // v1.22.3 (audit H10): frameBase64 / frameBytes / framesReceived MOVED
    // OUT of this state — every incoming frame used to copy the whole
    // ~50-field SenderUiState and re-emit it, recomposing the ENTIRE
    // 2930-line SenderScreen at the frame cadence just to paint one image.
    // Frames now ride [SenderViewModel.rtFrame]; this state keeps only the
    // low-frequency session facts.
    /** Camera video track (rendered through SurfaceViewRenderer). */
    val videoTrack: VideoTrack? = null,
    /** v1.20.0: which lens the kid streams ("front"/"back"; "" = not a
     *  camera session). Drives the renderer mirror + the FLIP label. */
    val cameraSide: String = "",
    /** v1.20.0: a camswap request is in flight (FLIP button disabled). */
    val flipPending: Boolean = false,
    /** v1.20.1: the kid acked the flip (v1.20.1+ kid) — it IS switching,
    *  just slowly re-opening the camera; the owner then waits for the
    *  final camswapped:/camswap_failed: instead of timing out at 6 s. */
    val flipAck: Boolean = false,
    /** v1.22.2: the ACTUAL incoming video resolution + fps ("Live video:
     *  2048 × 1536 @ 14 fps") — from the owner's own getStats once the
     *  first frame decodes. The field-proof that the full-sensor 4:3 view
     *  is really flowing (a cropped sub-mode would show a small size). */
    val videoInfo: String = "",
)

/** One row of the remote APP USAGE report (label, minutes, last used). */
data class UsageAppEntry(
    val app: String,
    val pkg: String,
    val minutes: Long,
    val lastUsedMs: Long,
)

/** One row of the v1.9.0 CALLS report (last calls of the other phone). */
data class CallEntry(
    val number: String,
    val name: String,
    val ts: Long,
    val durSec: Long,
    val type: String,        // in | out | missed | rejected | blocked
)

/** One row of the v1.9.0 SMS report. */
data class SmsEntry(
    val address: String,
    val body: String,
    val ts: Long,
    val box: String,         // in (received) | out (sent)
)

/** One row of the v1.9.0 NOTIFICATIONS report. */
data class NotifEntry(
    val app: String,
    val pkg: String,
    val title: String,
    val text: String,
    val ts: Long,
)

/** v1.12.0 FILE MANAGER — one row of a remote directory listing. */
data class FileEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val lastModified: Long,
)

/** v1.12.0 FILE MANAGER — browse state (real-time listings, no database). */
data class FileBrowserUiState(
    /** True once the first listing arrived — the UI swaps from intro card
     *  to the folder view. */
    val active: Boolean = false,
    /** Directory currently displayed (kid-side canonical path). */
    val path: String = "",
    /** Kid's storage root (parents of this = "up" stops at here). */
    val root: String = "",
    val entries: List<FileEntry> = emptyList(),
    /** Real entry count (may exceed [entries] when truncated at 500). */
    val total: Int = 0,
    val truncated: Boolean = false,
    /** A browse signal is in flight / awaiting the listing. */
    val requesting: Boolean = false,
    val statusText: String = "",
    val isError: Boolean = false,
)

/** v1.12.0 FILE MANAGER — one file download in progress / finished. */
data class FileDownloadUiState(
    val active: Boolean = false,
    val name: String = "",
    val path: String = "",
    val bytesReceived: Long = 0,
    val totalBytes: Long = 0,
    val statusText: String = "",
    val isError: Boolean = false,
    /** Set when the file is saved on THIS phone ("Downloads/<name>"). */
    val savedTo: String = "",
)

/** v1.16.0 PHOTO PEEK — an in-app photo preview requested from the file
 *  browser. The kid compresses the image on ITS phone; the preview lands
 *  here as base64 and is decoded in the Screen (same pattern as the camera
 *  snapshots) — no download, no gallery hop.
 *
 *  v1.17.0: extended to VIDEO + AUDIO — [kind] says which; a video carries
 *  a frame thumbnail + [durationMs]/[width]/[height] and remembers [posMs]
 *  (what the shown frame was seeked to, -1 = opening thumb); an audio file
 *  carries duration + album art (photoBase64 then holds the art image).
 *  [fullSizeBytes] is the ORIGINAL file size — the whole point of a peek
 *  is seeing what a 200 MB video is without moving 200 MB. */
data class FilePeekUiState(
    val active: Boolean = false,
    val name: String = "",
    val statusText: String = "",
    val isError: Boolean = false,
    /** JPEG bytes of the arrived preview, base64 — null until it lands. */
    val photoBase64: String? = null,
    /** Byte size of the preview the kid compressed (shown under the photo). */
    val previewBytes: Long = 0,
    /** v1.17.0: "image" | "video" | "audio". */
    val kind: String = "image",
    /** v1.17.0: media duration in ms (0 when the kid could not read it). */
    val durationMs: Long = 0,
    /** v1.17.0: video resolution (0x0 for photos/audio). */
    val width: Int = 0,
    val height: Int = 0,
    /** v1.17.0: what the shown frame was seeked to; -1 = opening thumbnail. */
    val posMs: Long = -1,
    /** v1.17.0: the ORIGINAL file's size on the other phone. */
    val fullSizeBytes: Long = 0,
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
    /** v1.19.0 ACCOUNT LINK: state of the Manage-devices LINK ACCOUNT flow. */
    val linkBusy: Boolean = false,
    val linkMessage: String? = null,
    val linkError: Boolean = false,
    val isTakingSnapshot: Boolean = false,
    val frontImageBase64: String? = null,
    val backImageBase64: String? = null,
    val isTakingScreenshot: Boolean = false,
    val screenshotBase64: String? = null,
    val isRecordingAudio: Boolean = false,
    val audioBase64: String? = null,
    /** v1.7.4 APP USAGE report request state. */
    val isRequestingUsage: Boolean = false,
    val usageApps: List<UsageAppEntry> = emptyList(),
    /** v1.9.0 CALLS + SMS report state. */
    val isRequestingCalls: Boolean = false,
    val callEntries: List<CallEntry> = emptyList(),
    val smsEntries: List<SmsEntry> = emptyList(),
    /** v1.9.0 NOTIFICATIONS report state. */
    val isRequestingNotif: Boolean = false,
    val notifEntries: List<NotifEntry> = emptyList(),
    /** v1.9.0 remote LOCK feedback ("locking…" while the command travels). */
    val isSendingLock: Boolean = false,
    val targetLat: Double? = null,
    val targetLng: Double? = null,
    /** v1.19.11: owner-chosen display names (deviceId -> label), local-only. */
    val deviceLabels: Map<String, String> = emptyMap(),
    /** v1.19.11: deviceId -> epoch-ms of the acknowledged rebind warning. */
    val rebindAcks: Map<String, Long> = emptyMap(),
    /** v1.19.12: THIS phone's own device id — the entry carrying it gets a
     *  "📱 this phone" badge everywhere, so the OTHER entries are instantly
     *  recognizable as "other phones" without ever showing a raw id. */
    val ownDeviceId: String = "",
    /** v1.19.12: deviceId of a pending IDENTIFY ring (null = idle). Disables
     *  the Ring button while one identification is already running. */
    val identifyBusyFor: String? = null,
    val targetLocationUpdatedAt: Long = 0L,
    val trackingActive: Boolean = false,
    val connection: ConnectionUiState = ConnectionUiState(),
    /** Owner-chosen ambient-audio duration (s) — 5..300, default 10. */
    val audioDurationSec: Int = Constants.AUDIO_DURATION_DEFAULT_SEC,
    val live: LiveStreamUiState = LiveStreamUiState(),
    /** v1.7.0 REALTIME (direct P2P) state. */
    val rt: RtUiState = RtUiState(),
    /** v1.12.0 FILE MANAGER — remote browse + download state. */
    val files: FileBrowserUiState = FileBrowserUiState(),
    val fileDownload: FileDownloadUiState = FileDownloadUiState(),
    /** v1.16.0 PHOTO PEEK — inline photo preview state. */
    val filePeek: FilePeekUiState = FilePeekUiState(),
    /** v1.14.0: audio output preference for LIVE + REALTIME sound sessions.
     *  true = loud main speaker (default — the user's request), false =
     *  earpiece. Toggleable live from both session cards. */
    val speakerOn: Boolean = true,
)

/**
 * v1.22.3 (audit H10): one live VIDEO/SCREEN frame payload — lives OUTSIDE
 * [SenderUiState] on purpose. Frames arrive at the stream cadence (up to a
 * few per second on control/screen sessions); routing them through the
 * ~50-field main state copied + re-emitted the WHOLE state per frame and
 * recomposed the entire 2930-line SenderScreen just to paint one image.
 * Only the tiny preview composables collect these flows now.
 */
data class RtFramePayload(
    /** Raw JPEG bytes of the latest frame (null = none yet). */
    val bytes: ByteArray? = null,
    /** Monotonic frame counter (the produceState decode key + the
     * "Frames received" readout). */
    val seq: Int = 0,
)

class SenderViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {
    private val _ui = MutableStateFlow(SenderUiState())
    val ui: StateFlow<SenderUiState> = _ui

    /** v1.22.3 (audit H10): REALTIME screen/control frames — see
     *  [RtFramePayload]. Collected only by the realtime preview. */
    private val _rtFrame = MutableStateFlow(RtFramePayload())
    val rtFrame: StateFlow<RtFramePayload> = _rtFrame

    /** v1.22.3 (audit H10): LIVE (chunked) video/screen frames — the same
     *  storm fix, for the v1.6.0-style live broadcasts. */
    private val _liveFrame = MutableStateFlow(RtFramePayload())
    val liveFrame: StateFlow<RtFramePayload> = _liveFrame

    /** v1.22.3 (audit H10): drop the current realtime frame (session
     *  end/reset — the preview must not keep painting a dead session). */
    private fun clearRtFrame() {
        _rtFrame.value = RtFramePayload()
    }

    /** v1.19.14 (audit M2): true once the owner picks a target in the
     *  picker — after that the one-time auto-select in [applyDevices]
     *  must never touch the choice again. */
    private var userPickedTarget = false

init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.value = _ui.value.copy(
                targetDeviceId = s.deviceId,
                // v1.19.12: remembered so every device row can badge the
                // owner's OWN entry ("📱 this phone") — the anchor that makes
                // every OTHER entry identifiable at a glance.
                ownDeviceId = s.deviceId,
                loadingDevices = true,
            )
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

        // v1.19.11 DEVICE LABELS + REBIND ACKS: local, live-updated. Labels
        // replace the raw deviceId in the picker; acks remember which rebind
        // warnings the owner already dismissed with "It was me".
        viewModelScope.launch {
            app.settingsStore.deviceLabels.collect { labels ->
                _ui.value = _ui.value.copy(deviceLabels = labels)
            }
        }
        viewModelScope.launch {
            app.settingsStore.rebindAcks.collect { acks ->
                _ui.value = _ui.value.copy(rebindAcks = acks)
            }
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
        val next = _ui.value.copy(
            devices = sorted,
            activeDevices = sorted.filter { now - it.lastSeen < Constants.DEVICE_STALE_MS },
            staleDevices = sorted.filter { now - it.lastSeen >= Constants.DEVICE_STALE_MS },
            loadingDevices = false,
        )
        // v1.19.14 (audit M2): fresh installs defaulted the picker to the
        // owner's OWN phone (the historic self-test default), so an owner
        // who tapped ALARM without noticing rang their own phone instead
        // of the kid's. When exactly ONE other device exists, that is
        // obviously the intended target — select it automatically. Fires
        // only while the target is still the untouched default (never
        // after any manual pick), and with two or more other devices the
        // choice is ambiguous, so the default stays and the v1.19.12
        // "This phone" badge keeps it visible.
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
     * v1.19.11: owner-chosen display name, saved locally (this phone's
     * picker). v1.19.13: ALSO pushed to the device's CLOUD doc so the
     * name appears on that phone's own app (kid status screen shows
     * "Name: ..."). LOCAL always wins on THIS phone's screen — a tampered
     * cloud field can never change what the owner sees. The cloud push is
     * best-effort with an honest message: if it fails (offline / rules),
     * the local name still works and the owner is told to retry.
     */
    fun setDeviceLabel(deviceId: String, name: String) {
        viewModelScope.launch {
            // 1. Local first — instant, and it outranks the cloud copy on
            //    this phone forever.
            app.settingsStore.setDeviceLabel(deviceId, name)
            // 2. Cloud push — so the name shows on THAT phone's app too.
            val push = app.firestoreRepository.setDeviceOwnerLabel(deviceId, name)
            val trimmed = name.trim()
            _ui.value = _ui.value.copy(
                isError = push.isFailure,
                resultText = when {
                    push.isSuccess && trimmed.isEmpty() ->
                        "Name removed — it disappears from your picker and that phone's app."
                    push.isSuccess ->
                        "Name saved. \"$trimmed\" now shows in your picker and on that phone's app."
                    else ->
                        "Saved on this phone, but the name could not be sent to that phone " +
                            "(${push.exceptionOrNull()?.message ?: "network error"}). " +
                            "Rename it again when this phone is online."
                },
            )
        }
    }

    /**
     * v1.19.12 IDENTIFY RING — the definitive answer to "which entry is
     * which phone?". Sends a plain ALARM to the given device, lets it ring
     * for [Constants.IDENTIFY_RING_MS], then auto-sends STOP. Deliberately
     * uses only `alarm` + `stop` — the two OLDEST signal types — so the
     * phone rings correctly even if it still runs a pre-identify app build
     * (both flavors: kid rings with its STOP notification, full rings with
     * the alarm screen; the auto-stop ends either one).
     *
     * The ring is owner-initiated and loud on purpose: the phone that just
     * made noise IS the entry you tapped — no id, battery-watching or guess-
     * work needed. Works on the owner's OWN entry too (this phone rings).
     */
    fun identifyDevice(deviceId: String) {
        if (deviceId.isBlank() || _ui.value.identifyBusyFor != null) return
        if (!Extensions.isOnline(app)) {
            _ui.value = _ui.value.copy(
                isError = true,
                resultText = "No internet connection — the identify ring cannot be sent.",
            )
            return
        }
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                identifyBusyFor = deviceId,
                isError = false,
                resultText = "Identify ring sent — that phone will ring loudly for " +
                    "${Constants.IDENTIFY_RING_MS / 1000} seconds, then stop by itself. " +
                    "Whichever phone just rang is THIS entry.",
            )
            val ring = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Identify",
                    message = "Identification ring from the owner's phone (auto-stops)",
                    type = SignalType.alarm,
                    targetDeviceId = deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            if (ring.isFailure) {
                _ui.value = _ui.value.copy(
                    identifyBusyFor = null,
                    isError = true,
                    resultText = "Identify ring could not be sent: ${ring.exceptionOrNull()?.message ?: "unknown error"}",
                )
                return@launch
            }
            // Let it ring…
            kotlinx.coroutines.delay(Constants.IDENTIFY_RING_MS)
            // …then stop it. Two attempts (network blips are the only failure
            // mode here); a failed stop is honestly reported — the target
            // phone's own STOP action (kid notification / alarm screen) still
            // works as the manual fallback.
            var stopped = false
            for (attempt in 0..1) {
                if (stopped) break
                stopped = runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Stop",
                            message = "Identification ring finished",
                            type = SignalType.stop,
                            targetDeviceId = deviceId,
                        )
                    }?.isSuccess
                }.getOrNull() == true
                if (!stopped && attempt == 0) kotlinx.coroutines.delay(3_000L)
            }
            _ui.value = _ui.value.copy(
                identifyBusyFor = null,
                isError = !stopped,
                resultText = if (stopped)
                    "Identify ring finished (auto-stopped after ${Constants.IDENTIFY_RING_MS / 1000} s). " +
                        "The phone that just rang is the entry you selected."
                else
                    "The ring was sent, but the auto-stop may have failed — if that phone " +
                        "is still ringing, stop it from its own screen (STOP button).",
            )
        }
    }

    /** v1.19.11: the owner said "It was me" on a rebind warning — remember
     *  that exact rebindAt as acknowledged so the card does not return
     *  (a NEW, later rebind still warns again). */
    fun ackRebind(deviceId: String, rebindAtMs: Long) {
        viewModelScope.launch {
            app.settingsStore.ackRebind(deviceId, rebindAtMs)
        }
    }

    /**
     * v1.19.0 ACCOUNT LINK — owner side. Deliver the shared account to a
     * kid/protected phone invisibly: verify the re-typed password locally
     * FIRST (reauthenticate — nothing leaves this phone when it is wrong),
     * then write an `account_link` signal doc with the credentials
     * RSA-encrypted to that device's published public key. The target signs
     * itself in within seconds (or on its next wake) and deletes the doc.
     */
    fun linkAccount(device: DeviceInfo, password: String) {
        if (_ui.value.linkBusy) return
        val publicKey = device.linkPublicKey
        if (publicKey.isNullOrBlank()) {
            _ui.value = _ui.value.copy(
                linkMessage = "That phone is not linkable yet — update its app " +
                    "to v1.19.0+ and wait for its next heartbeat (~15 min).",
                linkError = true,
            )
            return
        }
        viewModelScope.launch {
            _ui.value = _ui.value.copy(linkBusy = true, linkMessage = null, linkError = false)
            // 1. Local password verification — NEVER send a wrong password.
            val verified = app.authGate.verifyPassword(password)
            if (verified.isFailure) {
                _ui.value = _ui.value.copy(
                    linkBusy = false,
                    linkMessage = "Wrong password — nothing was sent. (" +
                        (verified.exceptionOrNull()?.message ?: "check and try again") + ")",
                    linkError = true,
                )
                return@launch
            }
            // 2. Read this phone's account email (the one being delivered).
            //    v1.19.2: fall back to the live Firebase session's email —
            //    a phone whose sign-in was interrupted before the local
            //    identity landed has a working session (verifyPassword just
            //    reauthenticated it via user.email) but a blank DataStore
            //    copy. The session email IS the account email; blocking the
            //    link on the local copy alone served nobody.
            val email = app.settingsStore.data.first().accountEmail
                .ifBlank { app.authGate.accountUser()?.email ?: "" }
            if (email.isBlank()) {
                _ui.value = _ui.value.copy(
                    linkBusy = false,
                    linkMessage = "This phone has no account email on file — " +
                        "sign in again on the Account screen first.",
                    linkError = true,
                )
                return@launch
            }
            // 3. Send the RSA-encrypted credentials to the target device.
            val result = app.firestoreRepository
                .sendAccountLinkSignal(device.deviceId, publicKey, email, password)
            _ui.value = if (result.isSuccess) {
                _ui.value.copy(
                    linkBusy = true, // stays busy until the watcher below resolves
                    linkMessage = "Account sent to '${device.deviceName}'. Waiting for " +
                        "that phone to pick it up…",
                    linkError = false,
                )
            } else {
                _ui.value.copy(
                    linkBusy = false,
                    linkMessage = "Could not send: " +
                        (result.exceptionOrNull()?.message ?: "network error"),
                    linkError = true,
                )
            }
            loadDevices(quiet = true)
            // 4. v1.19.4 — WATCH the link's fate and tell the owner the
            //    truth instead of an eternal optimistic message. A consumed
            //    doc is DELETED by the kid; a serve-limit retirement flips
            //    status to failed; silence means the phone never polled.
            result.getOrNull()?.let { watchLinkOutcome(it, device) }
        }
    }

    /**
     * v1.19.4 — follow one account_link signal for up to 4 minutes and
     * report what actually happened:
     *  • doc gone (deleted by the kid) or devices.accountLinked=true
     *      → SUCCESS ("Linked");
     *  • status=failed (reason link_serve_limit / account_link_failed)
     *      → the phone DID poll but its apply keeps failing — update it to
     *        v1.19.4+ (foreground-guarded apply) and re-send;
     *  • still status=sent at the deadline
     *      → the phone has not polled at all — its app is not running; open
     *        it once on that phone, or wait for its next wake (~15 min).
     */
    private fun watchLinkOutcome(signalId: String, device: DeviceInfo) {
        viewModelScope.launch {
            val deadline = System.currentTimeMillis() + LINK_WATCH_MS
            var outcome: String? = null
            while (outcome == null && System.currentTimeMillis() < deadline) {
                delay(LINK_POLL_MS)
                // Result<Pair(status, reason)?>: Success(null) = doc deleted
                // (consumed by the kid); Failure = transient read error.
                val peek = app.firestoreRepository.peekSignal(signalId)
                if (peek.isFailure) continue // network hiccup — keep waiting
                when (val snap = peek.getOrThrow()) {
                    null -> outcome =
                        if (deviceNowLinked(device)) "linked" else "consumed"
                    else -> when (snap.first) {
                        "failed" -> outcome = "failed:" + (snap.second ?: "unknown")
                        else -> if (deviceNowLinked(device)) outcome = "linked"
                    }
                }
            }
            val oc = outcome
            _ui.value = when (oc) {
                "linked", "consumed" -> _ui.value.copy(
                    linkBusy = false,
                    linkMessage = "Linked — '${device.deviceName}' signed in and is " +
                        "now on the account.",
                    linkError = false,
                )
                null -> _ui.value.copy(
                    linkBusy = false,
                    linkMessage = "No response from '${device.deviceName}' yet — its app " +
                        "has not picked up the link. Open the app once on that phone " +
                        "(keep it open ~1 min) and this message will update, or wait for " +
                        "its next automatic wake (~15 min).",
                    linkError = false,
                )
                else -> {
                    val reason = oc.substringAfter(':')
                    val hint = if (reason == "link_serve_limit")
                        "That phone received the link several times but could not " +
                            "finish applying it — its app is being killed in the " +
                            "background. Update it to v1.19.4+ and send again."
                    else
                        "That phone tried to apply the link but failed ($reason). " +
                            "Update it to v1.19.4+ and send again."
                    _ui.value.copy(
                        linkBusy = false,
                        linkMessage = hint,
                        linkError = true,
                    )
                }
            }
            loadDevices(quiet = true)
        }
    }

    /**
     * v1.19.6: honest heads-up when the TARGET phone is not on the account
     * yet. Under the locked rules an unlinked phone still RECEIVES the
     * command (FCM needs no auth) and may even run its camera — but every
     * result write (photos / audio / live chunks / even the failure report)
     * is DENIED, so the owner would wait the full 90 s timeout for media
     * that can never arrive. This note states the real cause up front
     * instead of letting the command die silently.
     */
    private fun unlinkedTargetNote(): String {
        val target = _ui.value.targetDeviceId
        if (target.isBlank()) return ""
        val known = _ui.value.devices.firstOrNull { it.deviceId == target }
        return if (known?.accountLinked == true) "" else
            " NOTE: '${known?.deviceName ?: target}' is not linked yet — it cannot return " +
                "photos, audio or streams until you send it the account " +
                "(Manage devices → LINK ACCOUNT)."
    }

    /** True when the device doc currently says accountLinked=true. */
    private suspend fun deviceNowLinked(device: DeviceInfo): Boolean = runCatching {
        app.firestoreRepository.getDevices()
            .getOrDefault(emptyList())
            .firstOrNull { it.deviceId == device.deviceId }?.accountLinked == true
    }.getOrDefault(false)

    /** Clear the LINK ACCOUNT result card (also frees the button). */
    fun dismissLinkMessage() {
        _ui.value = _ui.value.copy(linkMessage = null, linkBusy = false)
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
            // v1.10.5: backends are FIXED (Cloudflare primary + Vercel
            // backup, both fired per signal) — probe BOTH in parallel; the
            // push shortcut is "reachable" when EITHER answers. E.g.
            // Cloudflare up + Vercel ISP-blocked still means instant push.
            val backend = withContext(Dispatchers.IO) {
                coroutineScope {
                    val primary = async {
                        runCatching { httpOk(Constants.PUSH_PRIMARY_URL, expect = 200..599) }.getOrDefault(false)
                    }
                    val backup = async {
                        runCatching { httpOk(Constants.DEFAULT_BACKEND_URL, expect = 200..599) }
                            .getOrDefault(false)
                    }
                    primary.await() || backup.await()
                }
            }
            // v1.13.0: the RECEIVER's own freshness (heartbeat every ~15 min)
            // — the one link this check could never see before. A stale
            // receiver explains “everything OK but live won't connect”:
            // the phone is deeply asleep and needs the cold-wake retries.
            // v1.21.5 (audit N3): bounded like every other leg — the raw
            // getDevices() call had NO timeout, so a half-dead network could
            // pin the card on "CHECKING…" with the button disabled.
            val receiverMin = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.getDevices().getOrNull()
                        ?.firstOrNull { it.deviceId == _ui.value.targetDeviceId }
                        ?.let { (System.currentTimeMillis() - it.lastSeen) / 60_000L }
                }
            }.getOrNull()
            _ui.value = _ui.value.copy(
                connection = ConnectionUiState(
                    checking = false,
                    internet = internet,
                    firebase = firebase,
                    backend = backend,
                    receiverLastSeenMin = receiverMin,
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
    fun setTargetDeviceId(v: String) {
        // v1.19.14 (audit M2): any manual pick locks the target — the
        // one-time auto-select in applyDevices() only ever replaces the
        // untouched own-phone default, never the owner's explicit choice.
        userPickedTarget = true
        _ui.value = _ui.value.copy(targetDeviceId = v)
    }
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
                    // v1.10.0: plainer language — the owner should never have
                    // to guess what "sent" means. The pinned status bar at the
                    // bottom of the screen shows this text with a live timer.
                    resultText = "Signal sent — waiting for the other phone to pick it up…",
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
                _ui.value = _ui.value.copy(sending = false, resultText = "Signal sent. Waiting ${duration}s for audio to be recorded..." + unlinkedTargetNote())
                observeAudioResult(signalId, duration)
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
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for photos..." + unlinkedTargetNote(),
                )
                observeSnapshotResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(sending = false, isError = true, isTakingSnapshot = false, resultText = "Failed to send signal: ${t.message}")
            }
        }
    }
    
    private fun observeSnapshotResult(signalId: String) {
        // v1.19.7 REWRITE — the old observer killed itself (AND wiped the
        // cloud copy) the moment the FIRST photo arrived. Since v1.19.3
        // the kid uploads front and back as TWO SEPARATE writes (back
        // first, front seconds later), so the front photo landed after
        // the owner had already stopped listening — captured fine,
        // uploaded fine, and silently thrown away. THIS observer:
        //   - shows each photo PROGRESSIVELY as it lands,
        //   - keeps listening until the kid's photoSetComplete marker
        //     (new kids), or BOTH photos are seen, or a one-shot grace
        //     timer expires ~30 s after the first photo (old kids never
        //     write the marker), or the 90 s ceiling / a failure status
        //     ends the wait,
        //   - only THEN wipes the cloud copy, and
        //   - says plainly when the front (or back) photo never came,
        //     with the kid's own diagnostic reason when it has one.
        val gate = Job()
        snapshotGate?.cancel() // a re-tap instantly retires the old attempt
        snapshotGate = gate
        activeSnapshotSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val graceStarted = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeSnapshotSignalId != signalId

        fun finish(text: String?, error: Boolean, wipe: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            _ui.value = _ui.value.copy(isTakingSnapshot = false, isError = error)
            if (text != null) _ui.value = _ui.value.copy(resultText = text)
            if (wipe) wipeCloudPayload {
                app.firestoreRepository.clearSignalImageFields(signalId)
            }
            gate.cancel()
        }

        /** Honest summary incl. the kid's per-lens diagnostic (v1.19.7). */
        fun missingPhotoNote(frontError: String?, backError: String?): String {
            val haveFront = _ui.value.frontImageBase64 != null
            val haveBack = _ui.value.backImageBase64 != null
            val sb = StringBuilder()
            if (haveFront || haveBack) {
                sb.append("Photos received — saved on this phone (cloud copy deleted).")
            }
            if (!haveFront) {
                sb.append("\n⚠ Front camera photo did not arrive")
                frontError?.let { sb.append(" (").append(it).append(")") }
                sb.append(" — the receiver phone's front camera failed, is blocked by its ROM, or it has none.")
            }
            if (!haveBack) {
                sb.append("\n⚠ Back camera photo did not arrive")
                backError?.let { sb.append(" (").append(it).append(")") }
                sb.append(".")
            }
            return sb.toString()
        }

        // Photos — progressive display; the listener stays alive for the
        // second photo instead of dying on the first.
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalImages(signalId).collect { images ->
                if (stale()) return@collect
                val front = images["front"]
                val back = images["back"]
                // OWNER PRIVACY: decode (encrypted or legacy-plain), keep ONE
                // local copy on THIS phone, then wipe the cloud copy at the
                // end of the set (see finish()).
                // v1.21.5 (audit N4/N5): the SAVE result is now checked — a
                // disk-full moment previously still wiped the cloud copy of
                // the only remaining version (shown once from memory, then
                // permanently lost).
                var frontBytes: ByteArray? = null
                var backBytes: ByteArray? = null
                var saveFailed = false
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    front?.let { raw ->
                        decodePayloadWithKeyRetry(raw)?.let { f ->
                            if (OwnerMediaStore.saveFront(app, f)) frontBytes = f
                            else saveFailed = true
                        }
                    }
                    back?.let { raw ->
                        decodePayloadWithKeyRetry(raw)?.let { b ->
                            if (OwnerMediaStore.saveBack(app, b)) backBytes = b
                            else saveFailed = true
                        }
                    }
                }
                if (saveFailed) {
                    finish(
                        "Photos received, but could NOT be saved on this phone " +
                            "(storage full?) — the cloud copy was KEPT. Free up " +
                            "space and try again.",
                        error = true, wipe = false,
                    )
                    return@collect
                }
                if (frontBytes != null || backBytes != null) {
                    _ui.value = _ui.value.copy(
                        frontImageBase64 = (frontBytes?.let { toPlainBase64(it) })
                            ?: _ui.value.frontImageBase64,
                        backImageBase64 = (backBytes?.let { toPlainBase64(it) })
                            ?: _ui.value.backImageBase64,
                        isTakingSnapshot = false,
                    )
                    val haveFront = _ui.value.frontImageBase64 != null
                    val haveBack = _ui.value.backImageBase64 != null
                    if (haveFront && haveBack) {
                        finish(
                            "Both photos received — saved on this phone (cloud copy deleted).",
                            error = false, wipe = true,
                        )
                    } else {
                        _ui.value = _ui.value.copy(
                            resultText = "Photo received — waiting for the other camera..."
                        )
                        // OLD kid apps (≤ v1.19.6) never write the completion
                        // marker: start a one-shot grace timer on the first
                        // photo and finalize with whatever arrived.
                        if (graceStarted.compareAndSet(false, true)) {
                            viewModelScope.launch(gate) {
                                kotlinx.coroutines.delay(30_000L)
                                finish(missingPhotoNote(null, null), error = false, wipe = true)
                            }
                        }
                    }
                } else if (front != null || back != null) {
                    // A payload arrived but could not be decoded at all —
                    // v1.21.5 (audit N4): do NOT wipe. The cloud copy is
                    // the ONLY version; the usual cause is a transient key
                    // gap (already retried inside decodePayloadWithKeyRetry)
                    // and the next capture's clearPrevious* sweep cleans the
                    // field anyway once this owner is done with it.
                    finish(
                        "Photos received but could not be decoded — the cloud " +
                            "copy was KEPT; try again in a moment.",
                        error = true, wipe = false,
                    )
                }
            }
        }
        // v1.19.7: the kid's photoSetComplete marker — the set is final.
        viewModelScope.launch(gate) {
            app.firestoreRepository.observePhotoCompletion(signalId).collect { c ->
                if (c?.complete == true) {
                    // Let the images listener drain its final photo
                    // snapshot first (the kid writes this marker AFTER both
                    // photo writes; listener delivery order is not
                    // guaranteed).
                    kotlinx.coroutines.delay(2_500L)
                    finish(missingPhotoNote(c.frontError, c.backError), error = false, wipe = true)
                }
            }
        }
        viewModelScope.launch(gate) {
            // v1.17.4: read the doc's failReason too (v1.6.1 did this for
            // screenshots/audio but photos kept one generic guess) — the kid
            // has written precise reasons for a while (camera_busy,
            // camera_permission_missing, camera_capture_failed ...).
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        finish(photoFailureText(reason), error = true, wipe = false)
                    }
                }
        }
        // v1.19.3: hard ceiling — if the receiver never answers at all
        // (phone dead / app killed / completely offline / silent upload
        // death), stop waiting with a clear message instead of an endless
        // "TAKING PHOTOS..." timer. Mirrors the screenshot ceiling.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(PHOTO_WAIT_TIMEOUT_MS)
            finish(
                "No photos arrived — the receiver phone may be offline, its " +
                    "camera failed, or the upload timed out. Try again.",
                error = true, wipe = false,
            )
        }
    }

    /** v1.17.4: reason-mapped photo failure text — the photo path was the
     *  last capture feature still showing one generic guess ("check its
     *  camera permission / Display over other apps") for EVERY failure,
     *  including "camera busy" which the kid has reported precisely since
     *  v1.3.x. Mirrors screenshotFailureText()/audioFailureText(). */
    private fun photoFailureText(reason: String?): String = when (reason) {
        "camera_permission_missing" ->
            "Photos failed — the receiver phone's camera permission is turned off."
        "camera_busy" ->
            "Photos failed — another app was using the receiver phone's camera " +
                "at that moment (video call / camera app). Try again."
        "camera_replaced_by_newer_command" ->
            // v1.21.5: a newer camera command (live view / realtime call)
            // replaced this snapshot mid-capture on the receiver.
            "Photos cancelled — a newer camera command replaced this snapshot " +
                "on the receiver phone (photos that had already arrived are kept)."
        "camera_capture_failed" ->
            "Photos failed — the camera did not deliver a frame on the receiver " +
                "phone. Try again."
        "photo_upload_failed" ->
            "Photos were taken on the receiver phone but could not be uploaded — " +
                "its internet connection was too slow or dropped. Try again."
        "camera_service_start_failed" ->
            "Photos failed — the receiver phone could not start its camera " +
                "service. Try again."
        "overlay_permission_missing" ->
            "Photos failed — enable 'Display over other apps' for the app on the " +
                "receiver phone."
        else ->
            "Snapshot failed on the receiver — check its camera permission / Display over other apps."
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
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for screenshot..." + unlinkedTargetNote(),
                )
                observeScreenshotResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(sending = false, isError = true, isTakingScreenshot = false, resultText = "Failed to send signal: ${t.message}")
            }
        }
    }

    private fun observeScreenshotResult(signalId: String) {
        // v1.21.4 (audit M9): gate-per-attempt — the snapshot pattern. The
        // old version's 45 s ceiling checked the SHARED isTakingScreenshot
        // flag, so a re-tap while a capture was pending let the OLD timer
        // clobber the NEW attempt with "No screenshot arrived" and (when
        // the flag was false) exit WITHOUT cancelling its gate — the old
        // doc listeners stayed attached until the ViewModel died.
        val gate = Job()
        screenshotGate?.cancel() // a re-tap instantly retires the old attempt
        screenshotGate = gate
        activeScreenshotSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeScreenshotSignalId != signalId

        fun finish(text: String?, error: Boolean, wipe: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            _ui.value = _ui.value.copy(isTakingScreenshot = false, isError = error)
            if (text != null) _ui.value = _ui.value.copy(resultText = text)
            if (wipe) wipeCloudPayload {
                app.firestoreRepository.clearSignalScreenshotField(signalId)
            }
            gate.cancel()
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalScreenshot(signalId).collect { base64 ->
                if (stale()) return@collect
                if (base64 != null) {
                    // Decode (encrypted or legacy-plain), keep ONE local copy
                    // on THIS phone, then wipe the cloud copy.
                    // v1.21.5 (audit N4/N5): the save result is CHECKED and a
                    // decode failure no longer wipes — the cloud copy is the
                    // only version, and the usual decode failure is a
                    // transient key gap (retried in decodePayloadWithKeyRetry).
                    var decoded: ByteArray? = null
                    var saveFailed = false
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decoded = decodePayloadWithKeyRetry(base64)
                        if (decoded != null &&
                            !OwnerMediaStore.saveScreenshot(app, decoded!!)
                        ) saveFailed = true
                    }
                    val bytes = decoded
                    if (bytes != null) {
                        _ui.value = _ui.value.copy(
                            screenshotBase64 = toPlainBase64(bytes),
                        )
                        if (saveFailed) {
                            finish(
                                "Screenshot received, but could NOT be saved on " +
                                    "this phone (storage full?) — the cloud copy was " +
                                    "KEPT. Free up space and try again.",
                                error = true, wipe = false,
                            )
                        } else {
                            finish(
                                "Screenshot received — saved on this phone (cloud copy deleted).",
                                error = false, wipe = true,
                            )
                        }
                    } else {
                        finish(
                            "Screenshot received but could not be decoded — the " +
                                "cloud copy was KEPT; try again in a moment.",
                            error = true, wipe = false,
                        )
                    }
                }
            }
        }
        // Watch the signal status so a failure on the receiver (e.g. the
        // accessibility service is turned off there) resets the waiting state
        // and tells the user exactly what went wrong. v1.6.1: the doc's
        // failReason is read too, so the message shows the REAL cause.
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (stale()) return@collect
                    if (status == SignalStatus.failed) {
                        finish(screenshotFailureText(reason), error = true, wipe = false)
                    }
                }
        }
        // v1.6.1: hard ceiling — if the receiver never answers at all (phone
        // dead / app killed / completely offline), stop waiting with a clear
        // message instead of an endless "Waiting for screenshot..." spinner.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(SCREENSHOT_WAIT_TIMEOUT_MS)
            finish(
                "No screenshot arrived — the receiver phone may be " +
                    "offline or its app was closed. Try again.",
                error = true, wipe = false,
            )
        }
    }

    /** v1.6.1: human-readable text for each machine-readable reason the
     *  receiver can write for a failed screenshot — this replaces the old
     *  single "enable Accessibility" message that showed for EVERY failure. */
    private fun screenshotFailureText(reason: String?): String = when (reason) {
        "screenshot_service_disabled" ->
            "Screenshot failed — on the receiver phone enable the app's accessibility " +
                "service in Settings → Accessibility ('Signal Screenshot' on the owner " +
                "build, 'Device Guard Service' on the kid build). One-time setup."
        "screenshot_requires_android_11" ->
            "Screenshot failed — the receiver phone is below Android 11 and " +
                "cannot capture its screen."
        "screenshot_failed_code_1", "screenshot_launch_failed",
        "screenshot_decode_failed", "screenshot_compress_failed" ->
            "Screen capture failed on the receiver (its screen was likely OFF or " +
                "mid-transition). This version auto-wakes and retries the screen — " +
                "please try again. If it keeps failing, update that phone to " +
                "v1.21.6+ (stronger screen wake)."
        "screenshot_failed_code_3" ->
            "The receiver is capturing too fast (Android rate limit). " +
                "Wait a few seconds and try again."
        "screenshot_upload_timeout" ->
            "The receiver captured the frame but could not upload it — check the " +
                "receiver phone's internet connection."
        else ->
            "Screenshot failed on the receiver phone. If it keeps failing, check " +
                "that 'Signal Screenshot' stays enabled in its Accessibility settings."
    }

    /** v1.6.1: same reason-mapping for failed audio recordings. */
    private fun audioFailureText(reason: String?): String = when (reason) {
        "microphone_permission_missing" ->
            "Audio failed — the receiver phone's microphone permission is turned off."
        "microphone_blocked_background" ->
            "Audio failed — Android blocked the microphone while the receiver " +
                "phone was in the background. Try again."
        "overlay_permission_missing" ->
            "Audio failed — enable 'Display over other apps' for the app on the " +
                "receiver phone."
        "audio_busy" ->
            // v1.21.4 (audit M5): the kid now reports this honestly instead
            // of silently ignoring the second command.
            "Audio failed — another recording was still running on the receiver " +
                "phone. Wait a moment and try again."
        "audio_service_killed" ->
            // v1.21.4 (audit B9): the kid's service was killed mid-recording.
            "The receiver's recording was cut short — its phone killed the " +
                "recording service. Try again."
        "audio_replaced_by_newer_command" ->
            // v1.21.5: a newer mic command (live audio / realtime call) took
            // over the receiver's microphone mid-recording; the partial
            // upload, if any, was kept.
            "Recording replaced — a newer microphone command took over the " +
                "receiver phone mid-recording; any partial audio was kept."
        "audio_launch_failed", "audio_service_start_failed", "audio_recording_failed" ->
            "Audio failed to record on the receiver phone. Try again."
        else ->
            "Audio recording failed on the receiver — check its microphone permission."
    }

    private fun observeAudioResult(signalId: String, durationSec: Int) {
        // v1.21.4 (audit M7+M9): gate-per-attempt + a HARD CEILING scaled to
        // the requested duration. Audio was the LAST capture observer with
        // no ceiling at all: a kid phone that never answered (offline /
        // force-closed) left the owner on "RECORDING…" forever — nothing in
        // the pipeline ever writes a terminal status for the never-picked-up
        // case. Ceiling = duration + 60 s upload margin.
        val gate = Job()
        audioGate?.cancel() // a re-tap instantly retires the old attempt
        audioGate = gate
        activeAudioSignalId = signalId
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun stale() = activeAudioSignalId != signalId

        fun finish(text: String?, error: Boolean) {
            if (finished.getAndSet(true)) return
            if (stale()) {
                gate.cancel() // a newer attempt owns the UI now
                return
            }
            _ui.value = _ui.value.copy(isRecordingAudio = false, isError = error)
            if (text != null) _ui.value = _ui.value.copy(resultText = text)
            gate.cancel()
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalAudio(signalId).collect { base64 ->
                if (stale()) return@collect
                if (base64 != null) {
                    // OWNER PRIVACY: decode (encrypted or legacy-plain), keep
                    // ONE local copy on THIS phone, then wipe the cloud copy.
                    // v1.21.5 (audit N5): the save result is CHECKED before
                    // the wipe — disk-full no longer destroys the only copy.
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodePayloadWithKeyRetry(base64)
                    }
                    if (decoded == null) {
                        finish(
                            "Audio received but could not be decoded — the cloud " +
                                "copy was KEPT; try again in a moment.",
                            error = true,
                        )
                        return@collect
                    }
                    val saved = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        OwnerMediaStore.saveAudio(app, decoded)
                    }
                    _ui.value = _ui.value.copy(
                        audioBase64 = toPlainBase64(decoded),
                    )
                    if (saved) {
                        finish(
                            "Audio received — saved on this phone (cloud copy deleted).",
                            error = false,
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalAudioField(signalId)
                        }
                    } else {
                        finish(
                            "Audio received, but could NOT be saved on this phone " +
                                "(storage full?) — the cloud copy was KEPT.",
                            error = true,
                        )
                    }
                }
            }
        }
        viewModelScope.launch(gate) {
            // v1.6.1: reason-aware failure text (mic off / overlay off /
            // blocked in background) instead of one generic message.
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (stale()) return@collect
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        finish(audioFailureText(reason), error = true)
                    }
                }
        }
        // v1.21.4 (audit M7): the hard ceiling.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(durationSec * 1000L + 60_000L)
            finish(
                "No audio arrived — the receiver phone may be offline or its " +
                    "app was closed. Try again.",
                error = true,
            )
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

    /**
     * v1.21.5 (audit N4): decode a media payload, refreshing the enc3 key
     * ring ONCE on failure. The most common TRANSIENT decode failure is an
     * enc3 blob from a device whose key this phone has not fetched yet
     * (fresh pairing / first launch while offline) — a single ensureAllKeys()
     * + retry recovers it instead of failing the whole capture (and, before
     * v1.21.5, wiping the only copy).
     */
    private suspend fun decodePayloadWithKeyRetry(payload: String): ByteArray? {
        PayloadCrypto.decodePayload(payload)?.let { return it }
        runCatching { app.mediaKeyStore.ensureAllKeys() }
        return PayloadCrypto.decodePayload(payload)
    }

    /**
     * v1.19.7: the snapshot attempt that currently owns the UI. Timers and
     * listeners of an older attempt check this before writing state, so a
     * re-tap can never be clobbered by the previous attempt's grace timer
     * or 90 s ceiling firing late.
     */
    private var activeSnapshotSignalId: String? = null

    /** v1.19.7: the gate of the CURRENT snapshot attempt — cancelled the
     *  instant a newer attempt starts (retires all its listeners). */
    private var snapshotGate: Job? = null

    /** v1.21.4 (audit M9): the screenshot attempt that currently owns the
     *  UI + its gate — the same re-tap protection the snapshot path has
     *  had since v1.19.7. The old version shared ONE implicit gate, so a
     *  re-tap let the OLD attempt's 45 s timer clobber the NEW attempt
     *  with a false "No screenshot arrived" and leaked the old listeners. */
    private var activeScreenshotSignalId: String? = null
    private var screenshotGate: Job? = null

    /** v1.21.4 (audit M7+M9): the audio attempt that currently owns the
     *  UI + its gate. Audio was the last capture observer without BOTH
     *  re-tap protection and a hard wait ceiling. */
    private var activeAudioSignalId: String? = null
    private var audioGate: Job? = null

    private fun toPlainBase64(bytes: ByteArray): String =
        android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)

    private var trackingJob: Job? = null

    /** v1.22.3 (audit correctness): the device the ACTIVE tracking session
     *  started on. A target switch mid-tracking used to ORPHAN the old
     *  phone — it kept streaming location (and with the v1.22.3 session cap,
     *  burning GPS for a full hour) while the eventual location_stop went
     *  to the NEW target, which was never streaming. */
    private var trackingDeviceId: String? = null

    fun startTracking() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.3: stop a previous session on ITS device before starting the
        // new one — never orphan a streaming phone.
        val previous = trackingDeviceId
        if (previous != null && previous != ui.value.targetDeviceId && ui.value.trackingActive) {
            viewModelScope.launch {
                runCatching {
                    app.firestoreRepository.sendSignal(
                        title = "Stop location tracking",
                        message = "",
                        type = com.signal.receiver.model.SignalType.location_stop,
                        targetDeviceId = previous,
                    )
                }.onFailure {
                    android.util.Log.w("SenderViewModel", "stop-previous-tracking send failed: ${it.message}")
                }
            }
        }
        setType(SignalType.location_start)
        send()
        trackingDeviceId = ui.value.targetDeviceId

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
        // v1.22.3 (audit correctness): the STOP must reach the device the
        // ACTIVE session runs on — not whatever is selected right now.
        val activeOn = trackingDeviceId
        val current = ui.value.targetDeviceId
        if (activeOn != null && activeOn != current) {
            viewModelScope.launch {
                runCatching {
                    app.firestoreRepository.sendSignal(
                        title = "Stop location tracking",
                        message = "",
                        type = com.signal.receiver.model.SignalType.location_stop,
                        targetDeviceId = activeOn,
                    )
                }
            }
        } else if (current.isNotBlank()) {
            setType(SignalType.location_stop)
            send()
        }
        trackingDeviceId = null
        trackingJob?.cancel()
        trackingJob = null
        _ui.value = _ui.value.copy(trackingActive = false, targetLat = null, targetLng = null)
    }

    // ------------------------------------------------------------ LIVE broadcast

    /** One chunk collector per wake-retry signal — all feed the same UI. */
    private val liveCollectors = mutableListOf<Job>()
    /** One status watcher per wake-retry signal. */
    private val liveWatchers = mutableListOf<Job>()
    /** v1.13.0 COLD-WAKE: the wake loop itself (sends the retry signals). */
    private var liveWakeJob: Job? = null
    /** Every signal id sent for the current live session (for the end-of-
     *  session chunk sweep + cancel-before-pickup on STOP). */
    private val liveWakeIds = mutableListOf<String>()
    /** Signal ids the kid already picked up (delivered) — the others get
     *  status=stopped so their delayed pushes are skipped by the kid. */
    private val livePickedUp = mutableSetOf<String>()
    /** Doc-key dedupe "{sid}:{seq}" — seq numbers restart per retry signal. */
    private val liveSeenDocs = mutableSetOf<String>()
    /** v1.21.5 (audit N3): the live session's reorder buffers, by signal id —
     *  flushed at end-of-stream so a tail behind a lost chunk is neither
     *  lost playback nor a leaked chunk doc. */
    private val liveReorderers = mutableMapOf<String, ChunkReorderer>()

    /**
     * v1.21.4 (audit M8): LIVE chunk reorder buffer, one per active stream.
     * Chunks upload in PARALLEL on the kid side (Semaphore 2-3) and arrive
     * in Firestore snapshot order = doc-id LEXICOGRAPHIC — "{sid}__c10"
     * sorts BEFORE "{sid}__c9" — so from seq 10 onward the raw arrival
     * order swapped 2 s audio segments (garbled playback) and jittered
     * video frames. This buffer emits strictly in seq order; after a 3 s
     * stall with the next seq still missing it SKIPS the hole (one short
     * gap beats every later segment playing out of order forever).
     */
    private class ChunkReorderer(private val stallMs: Long = 3_000L) {
        private val lock = Any()
        private val pending = java.util.TreeMap<Int, Pair<String, String>>()
        private var nextSeq = -1
        private var lastEmitAt = 0L

        fun offer(seq: Int, kind: String, data: String): List<Triple<Int, String, String>> {
            val out = mutableListOf<Triple<Int, String, String>>()
            val now = System.currentTimeMillis()
            synchronized(lock) {
                if (nextSeq < 0) nextSeq = seq // first chunk defines the base
                if (seq >= nextSeq) pending[seq] = kind to data
                drainLocked(now, out)
                if (pending.isNotEmpty() && now - lastEmitAt >= stallMs) {
                    // The next expected seq never landed (lost upload or
                    // Firestore lag) — skip forward to the lowest pending.
                    nextSeq = pending.firstKey()
                    drainLocked(now, out)
                }
            }
            return out
        }

        /** v1.21.5 (audit N3): end-of-stream flush — everything still pending
         *  is emitted IN SEQ ORDER (holes skipped) so a lost chunk near the
         *  end no longer strands the tail in the buffer (never played, never
         *  deleted from Firestore) until the idle watchdog kills the
         *  session. Called by endLiveStreamLocally before the collectors
         *  die. */
        fun flush(): List<Triple<Int, String, String>> {
            val out = mutableListOf<Triple<Int, String, String>>()
            synchronized(lock) {
                while (!pending.isEmpty()) {
                    val e = pending.firstEntry() ?: break
                    out.add(Triple(e.key, e.value.first, e.value.second))
                    pending.remove(e.key)
                }
            }
            return out
        }

        private fun drainLocked(now: Long, out: MutableList<Triple<Int, String, String>>) {
            while (true) {
                val e = pending.firstEntry() ?: break
                if (e.key != nextSeq) break
                out.add(Triple(e.key, e.value.first, e.value.second))
                pending.remove(e.key)
                nextSeq++
                lastEmitAt = now
            }
        }
    }
    /** v1.19.10: idle-finish watchdog — restarted on every chunk doc that
     *  lands; when it fires, data was flowing and has gone silent → the
     *  stream finished (max length) or the phone went offline. */
    private var liveIdleJob: Job? = null

    // v1.12.0 FILE MANAGER — one gate per browse so a new folder tap
    // immediately replaces the previous request's listeners.
    private var filesJob: Job? = null
    // v1.12.0 FILE MANAGER — one gate for the active download (chunk
    // collector + done-marker watcher + failure watcher).
    private var fileDownloadJob: Job? = null

    /** v1.16.0 PHOTO PEEK — the active preview request (if any). */
    private var filePeekJob: Job? = null

    /** The entry the current/last peek was for — "SAVE FULL COPY" uses it
     *  to start a normal download of the ORIGINAL file afterwards. */
    private var lastPeekedEntry: FileEntry? = null

    // --- live audio playback (v1.6.0: gapless AudioTrack) ---
    // v1.5.x created a MediaPlayer per 5 s chunk: every chunk boundary had
    // a prepare() gap (audible silence) and the whole chunk had to arrive
    // first (~8-10 s behind live). Now a single streaming AudioTrack drains
    // a PCM queue — zero gap between chunks, and 2 s chunks from the new
    // receiver land ~3-4 s behind live.
    private val livePcmQueue = ArrayDeque<ByteArray>()
    private val livePcmLock = Any()
    private var liveTrack: android.media.AudioTrack? = null
    private var livePump: Job? = null
    private var liveSampleRate = 8000
    /** v1.14.0: route applied once per LIVE audio session (see pumpLiveAudio). */
    private var liveRouteApplied = false

    /** Start a near-LIVE audio broadcast from the target phone. */
    fun startLiveAudio() {
        startLiveStream(SignalType.live_audio, "Live audio broadcast", com.signal.receiver.live.LiveStreamService.KIND_AUDIO)
    }

    /** Start a near-LIVE front-camera video feed from the target phone. */
    fun startLiveVideo() {
        startLiveStream(SignalType.live_video, "Live video broadcast", com.signal.receiver.live.LiveStreamService.KIND_VIDEO)
    }

    /** Start a near-LIVE SCREEN feed from the target phone (v1.6.0). */
    fun startLiveScreen() {
        startLiveStream(SignalType.live_screen, "Live screen broadcast", com.signal.receiver.live.LiveStreamService.KIND_SCREEN)
    }

    private fun startLiveStream(type: SignalType, title: String, kind: String) {
        if (ui.value.targetDeviceId.isBlank()) return
        if (_ui.value.live.active) return
        setType(type)

        liveWakeJob?.cancel()
        cancelLiveJobs()
        _ui.value = _ui.value.copy(
            sending = true, isError = false, resultText = "",
            live = LiveStreamUiState(active = true, kind = kind),
        )

        // v1.13.0 COLD-WAKE LOOP: on a deeply frozen kid phone the first
        // push can sit in the delivery queue for 2-6 MINUTES. Re-send a
        // fresh signal every 25 s while the phone has not picked ANY of
        // them up — whichever push penetrates wakes the process, and the
        // kid answers (chunks flow from whichever signal it picked up; a
        // later duplicate start replaces the stream and its collector
        // follows seamlessly). This is the user's manual "stop, tap again,
        // it works" workaround — automated.
        liveWakeJob = viewModelScope.launch {
            for (push in 1..Constants.WAKE_RETRY_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = if (push == 1) title else "$title (wake retry)",
                        message = title,
                        type = type,
                        targetDeviceId = _ui.value.targetDeviceId,
                    )
                }
                val sid = result?.getOrNull()
                if (sid == null) {
                    // Own network hiccup — try the next push soon (the loop
                    // budget keeps this from spinning forever).
                    if (push == Constants.WAKE_RETRY_MAX_PUSHES) break
                    kotlinx.coroutines.delay(2_000L)
                    continue
                }
                liveWakeIds.add(sid)
                startLiveCollectorFor(sid, kind)
                startLiveWatcherFor(sid, kind)
                if (_ui.value.live.signalId.isBlank()) {
                    _ui.value = _ui.value.copy(sending = false)
                }
                _ui.value = _ui.value.copy(
                    live = _ui.value.live.copy(
                        signalId = sid,
                        phase = "sent",
                        statusText = if (push == 1)
                            "Command sent — waiting for the phone to pick it up..." + unlinkedTargetNote()
                        else
                            "Still waking the phone — wake push $push/" +
                                "${Constants.WAKE_RETRY_MAX_PUSHES} sent (a deeply " +
                                "sleeping phone can take a couple of minutes)…",
                    ),
                )
                if (push == Constants.WAKE_RETRY_MAX_PUSHES) break
                kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
                // A signal was picked up (delivered/live) or the session
                // ended — no more pushes needed.
                val ph = _ui.value.live.phase
                if (ph != "sent" && ph != "stalled") break
            }
            // v1.19.8: honest give-up. The 7th push got one full extra
            // wake interval to be picked up and the phone still has not
            // answered — say so instead of leaving "wake push 7/7" on the
            // screen forever. The session itself stays alive: if the phone
            // thaws late, its catch-up can still start the stream and the
            // collectors pick it up seamlessly. Also covers the case where
            // EVERY send failed on this phone's own network (phase never
            // left ""/sending never cleared).
            kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
            if (isActive && _ui.value.live.active) {
                val ph = _ui.value.live.phase
                if (ph == "" || ph == "sent" || ph == "stalled") {
                    _ui.value = _ui.value.copy(
                        sending = false,
                        live = _ui.value.live.copy(
                            statusText = "The phone did not pick up any of the " +
                                "${Constants.WAKE_RETRY_MAX_PUSHES} wake commands — it is deeply " +
                                "frozen, offline, or was swiped away. If it wakes up late the " +
                                "stream can still start on its own; otherwise open the app " +
                                "once on that phone, tap STOP LIVE, and try again.",
                        ),
                    )
                }
            }
        }
    }

    /** Owner-tapped STOP LIVE: tell the receiver to stop, drop our listener. */
    fun stopLiveStream(keepResultText: Boolean = true) {
        if (!_ui.value.live.active) return
        viewModelScope.launch {
            // v1.11.0 CANCEL-BEFORE-PICKUP (v1.13.0: now for EVERY wake-retry
            // signal, not just one): when the stream command(s) are still
            // undelivered ("sent"/"stalled" — frozen phone), the kid has not
            // seen them yet. Marking each unpicked signal doc status=stopped
            // NOW means the kid will SKIP it when the delayed push finally
            // lands, instead of starting a stream the owner already gave
            // up on.
            val phase = _ui.value.live.phase
            if (phase == "sent" || phase == "stalled") {
                liveWakeIds.filter { it !in livePickedUp }.forEach { sid ->
                    runCatching { app.firestoreRepository.markSignalStopped(sid) }
                        .onFailure {
                            android.util.Log.w(
                                "SenderViewModel", "cancel-before-pickup write failed: ${it.message}"
                            )
                        }
                }
            }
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
        liveWakeJob?.cancel()
        liveWakeJob = null
        // v1.17.4 (audit): snapshot the wake ids BEFORE cancelLiveJobs() —
        // cancelLiveJobs() clears liveWakeIds, so the old order (cancel
        // first, toList second) always produced an EMPTY list and the
        // owner-side leftover-chunk sweep below was DEAD CODE since it was
        // written. The kid's own +60 s sweep covered the gap, but whenever
        // the kid process died first (or its sweep failed) orphaned chunk
        // docs stayed in Firestore forever.
        val sids = liveWakeIds.toList()
        // v1.21.5 (audit N3): drain every reorder buffer FIRST — chunks that
        // landed behind a lost upload near the end of the stream would
        // otherwise stay stranded in the buffers (never played, never
        // deleted from Firestore). handleLiveChunk plays what it can and
        // deletes each doc server-side.
        synchronized(liveReorderers) {
            for ((sid, ro) in liveReorderers) {
                for ((seq, kind, data) in ro.flush()) {
                    handleLiveChunk(sid, seq, kind, data)
                }
            }
            liveReorderers.clear()
        }
        cancelLiveJobs()
        // Sweep any leftover chunk docs of EVERY wake signal of this session
        // (the receiver may still write a few for a moment after STOP —
        // chunks are encrypted, so leftovers are inert).
        if (sids.isNotEmpty()) {
            viewModelScope.launch {
                sids.forEach { sid ->
                    kotlinx.coroutines.withTimeoutOrNull(8000L) {
                        app.firestoreRepository.deleteAllLiveChunks(sid)
                    }
                }
            }
        }
        stopLiveAudio()
        // v1.19.10: `sending` MUST clear here. startLiveStream only clears
        // it after a SUCCESSFUL send — when every send failed on this
        // phone's own network (or the user STOPs mid-wake) it stayed true
        // forever: the LIVE buttons stayed greyed-out and the bottom status
        // bar kept its "waiting" classification (⏳ + a ticking timer) on
        // "Live broadcast ended." for HOURS (measured: 3164 s in the wild).
        _ui.value = _ui.value.copy(
            sending = false,
            live = LiveStreamUiState(),
            resultText = if (keepResultText) "Live broadcast ended." else _ui.value.resultText,
        )
    }

    /** Cancel every collector/watcher of the current live session. */
    private fun cancelLiveJobs() {
        liveIdleJob?.cancel()
        liveIdleJob = null
        liveCollectors.forEach { it.cancel() }
        liveCollectors.clear()
        liveWatchers.forEach { it.cancel() }
        liveWatchers.clear()
        liveWakeIds.clear()
        livePickedUp.clear()
        liveSeenDocs.clear()
    }

    private fun startLiveCollectorFor(signalId: String, kind: String) {
        liveCollectors += viewModelScope.launch {
            // v1.21.4 (audit M8): per-signal reorder buffer — chunks feed
            // through it so playback/rendering sees strictly seq-ordered
            // data regardless of parallel-upload completion order.
            val reorderer = ChunkReorderer()
            synchronized(liveReorderers) { liveReorderers[signalId] = reorderer }
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    // Dedupe by sid+seq — seq restarts on every retry signal.
                    if (!liveSeenDocs.add("$signalId:$seq")) return@observeLiveChunks
                    for ((oseq, okind, odata) in reorderer.offer(seq, chunkKind, data)) {
                        handleLiveChunk(signalId, oseq, okind, odata)
                    }
                },
                onError = { },
            ).collect { /* events arrive via onChunk */ }
        }
    }

    /**
     * v1.21.4 (audit M8): the per-chunk body, extracted so the reorder
     * buffer can feed it strictly in seq order (the old body ran directly
     * on arrival order — see ChunkReorderer for why that garbled audio).
     */
    private fun handleLiveChunk(signalId: String, seq: Int, chunkKind: String, data: String) {
        // v1.19.10 idle-finish watchdog: every landing chunk
        // pushes it back. Chunk cadence is 1.2-2 s, so 45 s of
        // total silence means the stream hit its max length or
        // the phone went offline — close the session as finished
        // instead of leaving a stale "streaming..." card forever.
        liveIdleJob?.cancel()
        liveIdleJob = viewModelScope.launch {
            delay(Constants.LIVE_IDLE_FINISH_MS)
            val st = _ui.value.live
            if (st.active && st.phase == "live") {
                _ui.value = _ui.value.copy(
                    resultText = "Live broadcast finished — the " +
                        "phone stopped sending (max length reached " +
                        "or it went offline mid-stream).",
                )
                endLiveStreamLocally(false)
            }
        }
        // Chunks are encrypted in the cloud (owner-only privacy)
        // — decode here, then hand PLAIN base64 to the existing
        // playback / frame-render paths.
        val plainBytes = PayloadCrypto.decodePayload(data)
            ?: return
        if (chunkKind == "video" || chunkKind == "screen") {
            // v1.22.3 (audit H10): the frame payload AND its counter ride
            // their OWN StateFlow — the old per-frame SenderUiState copy
            // recomposed the whole screen at the stream cadence. The main
            // state keeps only the once-per-session facts (the copy below
            // is idempotent: after the first frame it produces an EQUAL
            // state and StateFlow suppresses the re-emission).
            _liveFrame.value = RtFramePayload(
                bytes = plainBytes,
                seq = _liveFrame.value.seq + 1,
            )
            _ui.value = _ui.value.copy(
                live = _ui.value.live.copy(
                    phase = "live",
                    statusText = "",
                )
            )
        } else {
            // WAV in, raw PCM out; playback stays gapless even
            // against an older receiver that still sends 5 s chunks.
            // (audioChunksPlayed stays owned by pumpLiveAudio —
            // counted when PLAYED, not when merely received.)
            val pcm = wavToPcm(plainBytes) ?: return
            synchronized(livePcmLock) { livePcmQueue.addLast(pcm) }
            pumpLiveAudio()
            _ui.value = _ui.value.copy(
                live = _ui.value.live.copy(
                    phase = "live",
                    statusText = "",
                )
            )
        }
        // Consume server-side too (keeps Firestore storage clean).
        app.firestoreRepository.deleteLiveChunk(signalId, seq)
    }

    /**
     * v1.10.8 — live delivery feedback for the owner's screen.
     * v1.13.0 — one watcher PER wake-retry signal (all alive at once; the
     * first delivery wins, the others get cancel-marked).
     *
     * WHY: the kid phone's power manager freezes the process ~30 s after
     * the stream ends; the next LIVE command then sits in the delivery
     * queue for up to ~2 MINUTES (measured: 2 s while the process was
     * warm, 120-367 s once frozen). This watcher surfaces the truth from
     * the signal's own status doc: sent → delivered → (chunks) live, plus
     * a 20 s stall warning, and failed with the exact reason.
     */
    private fun startLiveWatcherFor(signalId: String, kind: String) {
        liveWatchers += viewModelScope.launch {
            // 20 s stall warning — the command is written but the phone has
            // not picked it up (frozen process delivers it late, not never).
            val stall = launch {
                delay(20_000L)
                if (_ui.value.live.signalId == signalId && _ui.value.live.phase == "sent") {
                    _ui.value = _ui.value.copy(
                        live = _ui.value.live.copy(
                            phase = "stalled",
                            statusText = "The phone has not picked the command up yet — " +
                                "its power manager may delay delivery by a minute or two. " +
                                "Keep this screen open; this app keeps re-sending the " +
                                "wake-up automatically and the stream will start on its own.",
                        )
                    )
                }
            }
            try {
                app.firestoreRepository.observeSignalStatus(signalId).collect { st ->
                    when (st) {
                        SignalStatus.delivered -> {
                            stall.cancel()
                            livePickedUp.add(signalId)
                            // v1.13.0: this signal was picked up — cancel the
                            // other still-undelivered retries so their delayed
                            // pushes cannot replace the stream that is about
                            // to start.
                            val others = liveWakeIds.filter { it != signalId && it !in livePickedUp }
                            if (others.isNotEmpty()) {
                                viewModelScope.launch {
                                    others.forEach { sid ->
                                        runCatching {
                                            app.firestoreRepository.markSignalStopped(sid)
                                        }
                                    }
                                }
                            }
                            // v1.19.8: FOLLOW THE WINNER. The old code only
                            // updated the phase when this signal was ALSO
                            // the "current" one (live.signalId) — but every
                            // wake push overwrites live.signalId, so when a
                            // phone picked up an EARLIER retry the phase
                            // stayed "sent" (and a later failure of the
                            // winning signal was then IGNORED, hanging the
                            // session). Any picked-up signal now takes over
                            // the UI; terminal events of THAT signal end the
                            // session correctly.
                            // v1.19.10: only ENTER the delivered phase once
                            // (a second retry's delivered must not re-take
                            // the UI nor arm a second watchdog).
                            if (_ui.value.live.phase != "live" &&
                                _ui.value.live.phase != "delivered"
                            ) {
                                _ui.value = _ui.value.copy(
                                    live = _ui.value.live.copy(
                                        signalId = signalId,
                                        phase = "delivered",
                                        statusText = "Phone picked it up — starting the $kind stream...",
                                    )
                                )
                                // v1.19.10 delivered-but-no-data watchdog: the
                                // phone answered, but if no chunk doc lands
                                // within 2 min the stream died right after
                                // pickup (deep freeze, or an OLD kid app
                                // whose chunk writes are all being refused by
                                // the deployed rules — those versions have no
                                // UploadGuard and burn the whole stream into
                                // a void). Close honestly instead of sitting
                                // on "starting the stream..." forever. Child
                                // of this watcher → cancelled with the session.
                                launch {
                                    delay(Constants.LIVE_DELIVERED_NO_DATA_MS)
                                    val st = _ui.value.live
                                    if (st.active && st.phase == "delivered" &&
                                        liveSeenDocs.isEmpty()
                                    ) {
                                        _ui.value = _ui.value.copy(
                                            isError = true,
                                            resultText = "The phone picked the " +
                                                "command up but no stream data arrived " +
                                                "within 2 minutes — the stream died on " +
                                                "that phone (deep freeze or its uploads " +
                                                "were refused). Try again; if it repeats, " +
                                                "update the app on that phone.",
                                        )
                                        endLiveStreamLocally(false)
                                    }
                                }
                            }
                        }
                        SignalStatus.failed, SignalStatus.expired, SignalStatus.stopped -> {
                            // Only the CURRENT signal's terminal state ends
                            // the session — cancelled retry signals (we
                            // marked them stopped ourselves) and superseded
                            // ones must not.
                            if (_ui.value.live.signalId != signalId) return@collect
                            if (st == SignalStatus.stopped && signalId !in livePickedUp) {
                                // Our own cancel-before-pickup marking.
                                return@collect
                            }
                            stall.cancel()
                            val reason = friendlyLiveFailure(
                                runCatching {
                                    app.firestoreRepository.readFailReason(signalId)
                                }.getOrNull() ?: ""
                            )
                            _ui.value = _ui.value.copy(
                                isError = true,
                                resultText = "LIVE $kind failed on the phone: $reason",
                            )
                            endLiveStreamLocally(false)
                            return@collect
                        }
                        else -> { /* sent — covered by the stall watcher */ }
                    }
                }
            } finally {
                stall.cancel()
            }
        }
    }

    /** Human-readable cause for the LIVE card when the phone refuses. */
    private fun friendlyLiveFailure(reason: String): String = when (reason) {
        "camera_permission_missing" ->
            "Camera permission is missing on that phone — open the app there once and grant Camera."
        "microphone_permission_missing" ->
            "Microphone permission is missing on that phone — open the app there once and grant Microphone."
        "overlay_permission_missing" ->
            "Display over other apps is disabled on that phone — enable it in the app there."
        "screenshot_service_disabled" ->
            "The Accessibility service is not enabled on that phone (needed for screen view)."
        "screenshot_requires_android_11" ->
            "That phone is too old for screen capture (needs Android 11)."
        "live_video_camera_init_failed" ->
            "The camera could not start on that phone (in use by another app?)."
        "live_video_capture_failed" ->
            "The camera stopped delivering frames on that phone — in use by another app, or frozen."
        "live_video_upload_failed", "live_audio_upload_failed", "live_screen_upload_failed" ->
            "The stream could not upload its data to the cloud from that phone (no internet / database refused the write). Check that phone's connection and try again."
        "live_audio_init_failed" ->
            "The microphone could not start on that phone."
        "live_audio_mic_failed" ->
            "The microphone produced no audio on that phone (blocked by another app or its battery manager?)."
        "live_audio_stopped_early" ->
            "The microphone stopped mid-stream on that phone."
        "screen_capture_failed" ->
            "Screen capture failed repeatedly on that phone — its Accessibility service may have stopped; re-enable it in the app there."
        "live_service_start_failed", "live_video_launch_failed",
        "live_audio_launch_failed", "live_screen_launch_failed" ->
            "The stream could not be launched on that phone."
        else -> reason.ifBlank { "unknown reason" }
    }

    /**
     * Parse a canonical WAV blob into raw PCM bytes (strips the RIFF
     * header chunks) and remembers its sample rate for the AudioTrack.
     * Returns null for anything that is not a WAV — the chunk is skipped.
     */
    private fun wavToPcm(bytes: ByteArray): ByteArray? {
        if (bytes.size < 44) return null
        fun ascii(off: Int, len: Int) = String(bytes, off, len, Charsets.US_ASCII)
        fun le16(off: Int) = (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8)
        fun le32(off: Int) = (bytes[off].toInt() and 0xff) or
            ((bytes[off + 1].toInt() and 0xff) shl 8) or
            ((bytes[off + 2].toInt() and 0xff) shl 16) or
            ((bytes[off + 3].toInt() and 0xff) shl 24)
        if (ascii(0, 4) != "RIFF" || ascii(8, 4) != "WAVE") return null
        var off = 12
        var fmtOk = false
        while (off + 8 <= bytes.size) {
            val id = ascii(off, 4)
            val len = le32(off + 4)
            // Chunk DATA starts at off+8; fmt layout (16-byte PCM form):
            // audioFormat@+0, channels@+2, sampleRate@+4, bitsPerSample@+14.
            when (id) {
                "fmt " -> if (len >= 16) {
                    val d = off + 8
                    if (le16(d) == 1 && le16(d + 2) == 1 && le16(d + 14) == 16) {
                        le32(d + 4).takeIf { it in 4000..48000 }?.let {
                            liveSampleRate = it
                        }
                        fmtOk = true
                    } else {
                        return null // non-PCM / stereo / non-16-bit — can't play
                    }
                }
                "data" -> {
                    if (!fmtOk) return null
                    val from = off + 8
                    val to = minOf(from + len, bytes.size)
                    return if (to > from) bytes.copyOfRange(from, to) else null
                }
            }
            off += 8 + len + (len and 1) // chunks are word-aligned
        }
        return null
    }

    /** Lazily create the single streaming AudioTrack for this session. */
    private fun createLiveTrack(): android.media.AudioTrack? = runCatching {
        val rate = liveSampleRate
        val minBuf = android.media.AudioTrack.getMinBufferSize(
            rate, android.media.AudioFormat.CHANNEL_OUT_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(android.media.AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf * 4, 8_192)) // low latency, underrun-safe
            .build()
    }.getOrNull()

    /**
     * Drain the PCM queue into the AudioTrack. One pump coroutine per burst:
     * it exits when the queue runs dry and is restarted by the next chunk.
     * Blocking write() gives natural backpressure — audio never skips ahead
     * of what has arrived, and consecutive chunks are gapless.
     */
    private fun pumpLiveAudio() {
        if (livePump?.isActive == true) return
        livePump = viewModelScope.launch(Dispatchers.IO) {
            val track = liveTrack ?: createLiveTrack()?.also { liveTrack = it } ?: return@launch
            // v1.14.0: route the output BEFORE the first byte plays — the
            // WebRTC/LIVE sound was earpiece-only because nothing ever chose
            // a route; now the loud speaker is the default (toggle in the UI).
            if (!liveRouteApplied) {
                liveRouteApplied = true
                RtAudioRoute.apply(app, _ui.value.speakerOn)
            }
            runCatching { track.play() }
            try {
                while (true) {
                    val next = synchronized(livePcmLock) { livePcmQueue.removeFirstOrNull() } ?: break
                    var off = 0
                    while (off < next.size) {
                        // write() blocks when the track buffer is full (natural
                        // backpressure) and can throw once the track is released
                        // by stopLiveAudio() — both are normal, never crash.
                        val written = runCatching {
                            track.write(next, off, next.size - off)
                        }.getOrDefault(-1)
                        if (written <= 0) return@launch
                        off += written
                    }
                    _ui.value = _ui.value.copy(
                        live = _ui.value.live.copy(
                            audioChunksPlayed = _ui.value.live.audioChunksPlayed + 1
                        )
                    )
                }
            } catch (_: Exception) {
                // Track released mid-write (STOP LIVE) — quiet exit.
            }
        }
    }

    /** Stop live-audio playback and release the track (stream end / VM clear). */
    private fun stopLiveAudio() {
        livePump?.cancel()
        livePump = null
        synchronized(livePcmLock) { livePcmQueue.clear() }
        runCatching { liveTrack?.pause() }
        runCatching { liveTrack?.flush() }
        runCatching { liveTrack?.release() }
        liveTrack = null
        // v1.14.0: hand the phone's audio back to normal — unless a REALTIME
        // session still owns the route (its own teardown restores then).
        if (liveRouteApplied) {
            liveRouteApplied = false
            if (rtClient == null) RtAudioRoute.restore(app)
        }
    }

    /**
     * v1.14.0: SPEAKER / EARPIECE toggle for live sound sessions (REALTIME
     * audio/video-call/screen-cast + LIVE audio). Default: loud speaker.
     */
    fun setSpeakerMode(speakerOn: Boolean) {
        _ui.value = _ui.value.copy(speakerOn = speakerOn)
        val client = rtClient
        if (client != null) {
            client.setLoudspeaker(speakerOn)
        } else if (liveTrack != null) {
            RtAudioRoute.apply(app, speakerOn)
        }
    }

    // =====================================================================
    // v1.7.0 REALTIME — direct phone-to-phone (WebRTC) sessions
    // =====================================================================

    private var rtClient: RealtimeClient? = null

    /** GL context shared with the UI's video renderer (null = no session). */
    val rtEglContext: org.webrtc.EglBase.Context?
        get() = rtClient?.eglContext

    /**
     * THE CHECK BUTTON: proves whether a direct (realtime) connection is
     * possible RIGHT NOW, and reports the measured round-trip time.
     * v1.13.0: cold-wake retry — re-pushes the same session up to
     * [Constants.WAKE_RETRY_MAX_PUSHES] times while still waiting, because
     * a deeply frozen kid phone delivers the FIRST push minutes late.
     */
    fun rtCheck() {
        if (_ui.value.targetDeviceId.isBlank()) return
        val cur = _ui.value.rt
        if (cur.checking || cur.active) return
        rtClient?.stop(byOwner = false)
        rtClient = null
        _ui.value = _ui.value.copy(
            rt = cur.copy(
                checking = true, checkOk = null, checkText =
                "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES})…",
            )
        )
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, RealtimeService.KIND_CHECK, SignalType.rt_check)) {
                _ui.value = _ui.value.copy(
                    rt = _ui.value.rt.copy(
                        checking = false, checkOk = false,
                        checkText = "Check failed — network problem. Try again.",
                    )
                )
                return@launch
            }
            // v1.13.0: any phase change beyond "connecting" means the phone
            // answered (negotiating/live/stopped/failed) — stop re-pushing.
            // Atomic: the listener fires on the client's IO threads, the
            // retry loop reads it from the main thread.
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            // v1.15.0: selected-pair report (direct vs TURN relay + its rtt) —
            // threaded into the check result so "why is it a bit slower" is
            // answered in plain sight: a relay detour simply costs some ms.
            val pairInfo = java.util.concurrent.atomic.AtomicReference<String?>(null)
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, RealtimeService.KIND_CHECK,
                wakeTimeoutMs = rtWakeBudgetMs(),
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        if (phase == "failed" || phase == "stopped") {
                            _ui.update { cur ->
                                if (cur.rt.checking && cur.rt.checkOk == null) {
                                    cur.copy(
                                        rt = cur.rt.copy(
                                            checking = false, checkOk = false,
                                            checkText = message.ifBlank { "Realtime is NOT available right now." },
                                        )
                                    )
                                } else cur
                            }
                        }
                    }

                    override fun onFrame(jpeg: ByteArray) { /* not in check mode */ }

                    override fun onVideoTrack(track: VideoTrack) { /* not in check mode */ }

                    override fun onRtt(roundTripMs: Long) {
                        _ui.update { cur ->
                            cur.copy(
                                rt = cur.rt.copy(
                                    checking = false, checkOk = true,
                                    checkText = "Realtime is AVAILABLE — connection speed " +
                                        "$roundTripMs ms. Screen / camera / audio will be " +
                                        "near-instant." +
                                        (pairInfo.get()?.let { "\nPath: $it" } ?: ""),
                                )
                            )
                        }
                    }

                    override fun onPairInfo(info: String) {
                        pairInfo.set(info)
                        _ui.update { cur ->
                            val r = cur.rt
                            if (r.checkOk == true && !r.checking &&
                                !r.checkText.contains("Path:")) {
                                cur.copy(rt = r.copy(checkText = r.checkText + "\nPath: $info"))
                            } else cur
                        }
                    }
                },
            )
            // v1.13.0 COLD-WAKE LOOP: the first push may sit minutes in a
            // frozen phone's delivery queue; each fresh push is another
            // chance to be the one that lands while fresh (< 60 s stale-skip).
            rtWakeRetryLoop(sid, SignalType.rt_check) { phoneAnswered.get() }
        }
    }

    /** Start a realtime (direct P2P) stream: audio | camera | screen. */
    fun rtStart(kind: String) {
        if (_ui.value.targetDeviceId.isBlank()) return
        if (_ui.value.rt.active || _ui.value.rt.checking) return
        val type = when (kind) {
            RealtimeService.KIND_AUDIO -> SignalType.rt_audio
            RealtimeService.KIND_CAMERA -> SignalType.rt_camera
            RealtimeService.KIND_CAM_AUDIO -> SignalType.rt_cam_audio
            RealtimeService.KIND_SCREEN_AUDIO -> SignalType.rt_screen_audio
            RealtimeService.KIND_BACK_CAMERA -> SignalType.rt_back_camera
            else -> SignalType.rt_screen
        }
        val label = when (kind) {
            RealtimeService.KIND_AUDIO -> "audio"
            RealtimeService.KIND_CAMERA -> "camera"
            RealtimeService.KIND_CAM_AUDIO -> "camera + voice"
            RealtimeService.KIND_SCREEN_AUDIO -> "screen + voice"
            RealtimeService.KIND_BACK_CAMERA -> "back camera"
            else -> "screen"
        }
        rtClient?.stop(byOwner = false)
        rtClient = null
        // v1.22.3 (audit H10): a fresh session starts with a clean frame.
        clearRtFrame()
        _ui.value = _ui.value.copy(
            rt = RtUiState(active = true, kind = kind, phase = "connecting",
                cameraSide = when (kind) {
                    RealtimeService.KIND_CAMERA, RealtimeService.KIND_CAM_AUDIO -> "front"
                    RealtimeService.KIND_BACK_CAMERA -> "back"
                    else -> ""
                },
                statusText = "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES}) " +
                    "and connecting directly…")
        )
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, kind, type)) {
                clearRtFrame()
                _ui.value = _ui.value.copy(
                    rt = RtUiState(active = false, checkText = _ui.value.rt.checkText,
                        checkOk = _ui.value.rt.checkOk)
                )
                _ui.value = _ui.value.copy(
                    resultText = "Could not start the realtime $label — network problem. Try again.",
                    isError = true
                )
                return@launch
            }
            // v1.13.0: set the moment the kid's offer arrives ("negotiating")
            // or the session ends — the cold-wake loop stops pushing then.
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            val client = RealtimeClient(app)
            rtClient = client
            client.start(
                sid, kind,
                wakeTimeoutMs = rtWakeBudgetMs(),
                speakerOn = _ui.value.speakerOn,
                listener = object : RealtimeClient.Listener {
                    override fun onPhase(phase: String, message: String) {
                        if (phase != "connecting") phoneAnswered.set(true)
                        _ui.update { cur ->
                            val r = cur.rt
                            if (!r.active) return@update cur
                            when (phase) {
                                "negotiating" -> cur.copy(
                                    rt = r.copy(
                                        phase = "negotiating",
                                        statusText = message.ifBlank {
                                            "The phone is up — setting up the direct link…"
                                        },
                                    )
                                )
                                "live" -> cur.copy(
                                    rt = r.copy(
                                        phase = "live",
                                        statusText = "Direct connection live — this is REALTIME ($label).",
                                    )
                                )
                                "stopped" -> {
                                    clearRtFrame()
                                    cur.copy(
                                        rt = RtUiState(checkOk = r.checkOk, checkText = r.checkText)
                                            .let { it.copy(statusText = "") }
                                    )
                                }
                                "failed" -> {
                                    clearRtFrame()
                                    cur.copy(
                                        rt = RtUiState(
                                            checkOk = r.checkOk, checkText = r.checkText,
                                        ),
                                        resultText = message.ifBlank { "Realtime $label failed." },
                                        isError = true,
                                    )
                                }
                                else -> cur
                            }
                        }
                    }

                override fun onFrame(jpeg: ByteArray) {
                    // v1.22.3 (audit H10): frames ride their OWN StateFlow —
                    // no more per-frame copies of the whole SenderUiState
                    // (the recomposition storm behind a laggy UI while a
                    // realtime session ran). The phase promotion below runs
                    // only ONCE per session (idempotent copy → equal state →
                    // StateFlow suppresses the re-emission).
                    if (!_ui.value.rt.active) return
                    _rtFrame.value = RtFramePayload(
                        bytes = jpeg,
                        seq = _rtFrame.value.seq + 1,
                    )
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active || r.phase == "live") cur
                        else cur.copy(rt = r.copy(phase = "live"))
                    }
                }

                override fun onVideoTrack(track: VideoTrack) {
                    _ui.update { cur ->
                        if (!cur.rt.active) return@update cur
                        cur.copy(rt = cur.rt.copy(videoTrack = track, phase = "live"))
                    }
                }

                override fun onRtt(roundTripMs: Long) { /* stream mode — not used */ }

                override fun onPairInfo(info: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        cur.copy(
                            rt = r.copy(
                                statusText = "Direct connection live — this is REALTIME ($label). Path: $info"
                            )
                        )
                    }
                }

                // v1.22.2: the first decoded frame's real resolution + fps —
                // shown right under the live video so the full-FOV change is
                // verifiable in the field without logcat.
                override fun onVideoFormat(info: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        cur.copy(rt = r.copy(videoInfo = info))
                    }
                }

                // v1.20.0: the kid finished the requested camera swap.
                override fun onCameraSide(side: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@update cur
                        cur.copy(
                            rt = r.copy(
                                cameraSide = side,
                                flipPending = false,
                                flipAck = false,
                                statusText = "Camera switched to the " +
                                    (if (side == "back") "BACK" else "FRONT") + " lens — live. " +
                                    if (side == "back") "Widest full-area view."
                                    else "Face view.",
                            )
                        )
                    }
                }

                // v1.20.1: the kid acked — lens swap in progress on a phone
                // whose camera re-open can legally take several seconds.
                override fun onCameraSideAck() {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@update cur
                        cur.copy(
                            rt = r.copy(
                                flipAck = true,
                                statusText = "Switching the lens — the other phone is re-opening " +
                                    "its camera (this can take a few seconds on some phones)…"
                            )
                        )
                    }
                }

                // v1.20.0: the kid could not swap (honest reason).
                override fun onCameraSideFailed(reason: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active || r.kind != RealtimeService.KIND_CAM_AUDIO) return@update cur
                        cur.copy(
                            rt = r.copy(
                                flipPending = false,
                                flipAck = false,
                                statusText = "Camera switch failed ($reason)."
                            )
                        )
                    }
                }
                },
            )
            // v1.13.0 COLD-WAKE LOOP: keep pushing fresh wake signals for the
            // SAME session until the phone answers — the automated version
            // of the "stop, tap again, now it works" workaround.
            rtWakeRetryLoop(sid, type) { phoneAnswered.get() }
        }
    }

    /**
     * v1.20.0 FLIP CAMERA: ask the kid (over the live data channel) to swap
     * the voice+camera session's lens front<->back. The kid replies
     * camswapped:/camswap_failed:; v1.20.1 adds a two-stage honest timeout:
     * no ACK within 6 s = old kid version / dead control channel; ACK but
     * no final result by 15 s = a slow camera re-open on that phone (some
     * HALs legally take 6 s+ to close one lens and open the other).
     */
    fun rtFlipCamera() {
        val r = _ui.value.rt
        if (!r.active || r.phase != "live" || r.flipPending) return
        if (r.kind != RealtimeService.KIND_CAM_AUDIO) return
        val client = rtClient ?: return
        if (!client.flipCamera()) {
            _ui.value = _ui.value.copy(
                rt = r.copy(
                    statusText = "Camera switch not sent — the live link's control channel is not open."
                )
            )
            return
        }
        _ui.value = _ui.value.copy(
            rt = r.copy(
                flipPending = true,
                flipAck = false,
                statusText = "Asking the other phone to switch camera…"
            )
        )
        viewModelScope.launch {
            // v1.20.1: poll instead of a single fixed sleep — the flip can
            // legally finish at ANY moment via the kid's reply, and the two
            // deadlines (6 s no-ack, 15 s no-result) need different honest
            // messages. On any final result (flipPending=false) we stop.
            var waited = 0L
            while (waited < 15_000L) {
                kotlinx.coroutines.delay(1_000L)
                waited += 1_000L
                val cur = _ui.value.rt
                if (!cur.flipPending) return@launch
                if (waited >= 6_000L && !cur.flipAck) {
                    _ui.value = _ui.value.copy(
                        rt = cur.copy(
                            flipPending = false,
                            statusText = "No answer to the camera-switch request — the other " +
                                "phone may be on an older version (needs v1.20.0+)."
                        )
                    )
                    return@launch
                }
            }
            val cur = _ui.value.rt
            if (cur.flipPending) {
                _ui.value = _ui.value.copy(
                    rt = cur.copy(
                        flipPending = false,
                        statusText = "The camera switch is taking unusually long on the other " +
                            "phone (slow camera re-open). If the view does not change in a " +
                            "moment, tap FLIP again."
                    )
                )
            }
        }
    }

    /**
     * v1.13.0 COLD-WAKE LOOP — shared by rtCheck and rtStart. Re-sends the
     * wake signal for [sessionId] every [Constants.WAKE_RETRY_INTERVAL_MS]
     * until [answered]() turns true or the push budget is spent. Each send
     * is a fresh high-priority FCM push (dual backend): on a frozen kid
     * phone the first push can take 2-6 MINUTES, but any push that
     * penetrates wakes the process — and the next fresh one then lands in
     * ~2 s and starts this session (fresh signals are never stale-skipped;
     * duplicate wakes for a running session are ignored by the kid).
     */
    private suspend fun rtWakeRetryLoop(
        sessionId: String,
        type: SignalType,
        answered: () -> Boolean,
    ) {
        var pushes = 1
        while (pushes < Constants.WAKE_RETRY_MAX_PUSHES) {
            kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
            if (answered()) return
            pushes++
            val sent = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Realtime session (wake retry)",
                    message = sessionId,
                    type = type,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            }
            if (sent?.isSuccess != true) continue
            // Honest progress — the owner sees it is still trying, not stuck.
            val r = _ui.value.rt
            if (r.active || r.checking) {
                _ui.value = _ui.value.copy(
                    rt = if (r.active) r.copy(
                        statusText = "Still waking the other phone — push $pushes/" +
                            "${Constants.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping " +
                            "phone can take a couple of minutes; this keeps trying)…"
                    ) else r.copy(
                        checkText = "Still waking the other phone — push $pushes/" +
                            "${Constants.WAKE_RETRY_MAX_PUSHES} sent…"
                    )
                )
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (Constants.WAKE_RETRY_MAX_PUSHES - 1) * Constants.WAKE_RETRY_INTERVAL_MS +
            Constants.RT_CHECK_TIMEOUT_MS

    // =====================================================================
    // v1.7.4 APP USAGE — remote app-usage report (Usage access on the kid)
    // =====================================================================

    /** Send the usage_report command and watch for the result. */
    fun requestUsageReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.usage_report)
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "",
                isRequestingUsage = true, usageApps = emptyList(),
            )
            // v1.10.7 RECOVERY: a previous request's report may have landed
            // while this screen was closed (kid was offline, push was slow —
            // the payload just sat in Firestore unconsumed). Show + wipe it
            // now instead of sending a duplicate; if one is still pending
            // and fresh, re-attach to it instead of stacking signals.
            val previous = runCatching {
                app.firestoreRepository.findRecentReportSignal(
                    _ui.value.targetDeviceId, SignalType.usage_report, "usageReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeUsageReport(previous.payload)
                    }
                    if (entries != null) {
                        _ui.value = _ui.value.copy(
                            sending = false, isRequestingUsage = false,
                            usageApps = entries,
                            resultText = "Recovered the app-usage report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalUsageField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.value = _ui.value.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    )
                    observeUsageResult(previous.signalId)
                    return@launch
                }
            }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "App Usage",
                    message = "Report the last 24 h of app usage",
                    type = SignalType.usage_report,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the usage report...",
                )
                observeUsageResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false, isError = true, isRequestingUsage = false,
                    resultText = "Failed to send signal: ${t.message}",
                )
            }
        }
    }

    private fun observeUsageResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalUsage(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeUsageReport(payload)
                    }
                    if (entries != null) {
                        _ui.value = _ui.value.copy(
                            isRequestingUsage = false,
                            usageApps = entries,
                            resultText = "Usage report received (cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalUsageField(signalId)
                        }
                    } else {
                        _ui.value = _ui.value.copy(
                            isRequestingUsage = false, isError = true,
                            resultText = "Usage report received but could not be decoded.",
                        )
                    }
                    gate.cancel()
                }
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.isRequestingUsage) {
                            _ui.value = _ui.value.copy(
                                isRequestingUsage = false, isError = true,
                                resultText = usageFailureText(reason),
                            )
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting: hint at 60 s, spinner off at 10 min. The
        // collectors above stay attached — a report that lands late still
        // displays and wipes its cloud copy.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(60_000L)
            if (_ui.value.isRequestingUsage) {
                _ui.value = _ui.value.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                )
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingUsage) {
                _ui.value = _ui.value.copy(
                    sending = false, isRequestingUsage = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                )
            }
        }
    }

    /** v1.10.7: human "when" for a recovered report. */
    private fun formatReportAge(deliveredAtMs: Long, createdAtMs: Long): String {
        val t = if (deliveredAtMs > 0) deliveredAtMs else createdAtMs
        if (t <= 0) return "from a previous request"
        val min = (System.currentTimeMillis() - t) / 60_000L
        return when {
            min < 1 -> "that just landed"
            min < 60 -> "from $min min ago"
            min % 60 == 0L -> "from ${min / 60} h ago"
            else -> "from ${min / 60} h ${min % 60} min ago"
        }
    }

    /** Encrypted payload -> ordered app-usage rows (null = undecodable). */
    private fun decodeUsageReport(payload: String): List<UsageAppEntry>? = runCatching {
        val bytes = PayloadCrypto.decodePayload(payload) ?: return null
        val arr = org.json.JSONArray(String(bytes, Charsets.UTF_8))
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            UsageAppEntry(
                app = o.optString("app"),
                pkg = o.optString("pkg"),
                minutes = o.optLong("min"),
                lastUsedMs = o.optLong("last"),
            )
        }
    }.getOrNull()

    /** Reason-aware failure text for the APP USAGE request. */
    private fun usageFailureText(reason: String?): String = when (reason) {
        "usage_access_missing" ->
            "App usage failed — on the OTHER phone open Settings, search \"Usage " +
                "access\" (Special app access), and allow it for this app. One time only."
        "usage_report_failed" ->
            "The other phone could not read its usage data. Try again."
        else ->
            "App usage request failed on the other phone."
    }

    // =====================================================================
    // v1.9.0 REMOTE SCREEN LOCK — device-admin lockNow() on the kid phone
    // =====================================================================

    /** Lock the other phone's screen RIGHT NOW (needs the device admin that
     *  was activated during that phone's setup). Instant, no trampoline. */
    fun lockNow() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.lock_now)
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "", isSendingLock = true,
            )
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote Lock",
                    message = "Lock the screen now",
                    type = SignalType.lock_now,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(
                    sending = false, isSendingLock = false,
                    resultText = "Lock command sent — waiting for the other phone…",
                )
                observeLockResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false, isSendingLock = false, isError = true,
                    resultText = "Failed to send lock command: ${t.message}",
                )
            }
        }
    }

    /** Dedicated LOCK result watcher — delivered means the screen IS locked
     *  (lockNow() ran), failed carries the machine reason (device admin
     *  missing). Terminal statuses end the listener (v1.7.5 rule). */
    private fun observeLockResult(signalId: String) {
        viewModelScope.launch {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.value = _ui.value.copy(
                                resultText = "🔒 Screen LOCKED on the other phone.",
                                isError = false,
                            )
                            this.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.value = _ui.value.copy(
                                resultText = lockFailureText(reason),
                                isError = true,
                            )
                            this.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.value = _ui.value.copy(
                                resultText = "Lock command expired (phone unreachable).",
                                isError = true,
                            )
                            this.cancel()
                        }
                        else -> Unit
                    }
                }
        }
    }

    /** Reason-aware failure text for the remote LOCK. */
    private fun lockFailureText(reason: String?): String = when (reason) {
        "device_admin_missing" ->
            "Lock failed — on the OTHER phone open this app's Setup screen and " +
                "activate the \"Protection Against Removal\" card (device admin) first."
        "lock_failed" ->
            "The other phone refused the lock command. Try again."
        else ->
            "Lock command failed on the other phone."
    }

    // =====================================================================
    // v1.9.0 CALLS + SMS report (who called / texted the kid phone)
    // =====================================================================

    /** Send the callsms_report command and watch for the result. */
    fun requestCallsSmsReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.callsms_report)
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "",
                isRequestingCalls = true, callEntries = emptyList(), smsEntries = emptyList(),
            )
            // v1.10.7 RECOVERY — same rationale as requestUsageReport.
            val previous = runCatching {
                app.firestoreRepository.findRecentReportSignal(
                    _ui.value.targetDeviceId, SignalType.callsms_report, "callsReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeCallsSmsReport(previous.payload)
                    }
                    if (decoded != null) {
                        _ui.value = _ui.value.copy(
                            sending = false, isRequestingCalls = false,
                            callEntries = decoded.first, smsEntries = decoded.second,
                            resultText = "Recovered the calls + SMS report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalCallsField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.value = _ui.value.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    )
                    observeCallsSmsResult(previous.signalId)
                    return@launch
                }
            }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Calls + SMS",
                    message = "Report the last calls and SMS messages",
                    type = SignalType.callsms_report,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the calls + SMS report...",
                )
                observeCallsSmsResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false, isError = true, isRequestingCalls = false,
                    resultText = "Failed to send signal: ${t.message}",
                )
            }
        }
    }

    private fun observeCallsSmsResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalCalls(signalId).collect { payload ->
                if (payload != null) {
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeCallsSmsReport(payload)
                    }
                    if (decoded != null) {
                        _ui.value = _ui.value.copy(
                            isRequestingCalls = false,
                            callEntries = decoded.first,
                            smsEntries = decoded.second,
                            resultText = "Calls + SMS report received (cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalCallsField(signalId)
                        }
                    } else {
                        _ui.value = _ui.value.copy(
                            isRequestingCalls = false, isError = true,
                            resultText = "Calls + SMS report received but could not be decoded.",
                        )
                    }
                    gate.cancel()
                }
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.isRequestingCalls) {
                            _ui.value = _ui.value.copy(
                                isRequestingCalls = false, isError = true,
                                resultText = callsSmsFailureText(reason),
                            )
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(60_000L)
            if (_ui.value.isRequestingCalls) {
                _ui.value = _ui.value.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                )
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingCalls) {
                _ui.value = _ui.value.copy(
                    sending = false, isRequestingCalls = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                )
            }
        }
    }

    /** Encrypted payload -> (calls, sms) rows (null = undecodable). */
    private fun decodeCallsSmsReport(payload: String): Pair<List<CallEntry>, List<SmsEntry>>? =
        runCatching {
            val bytes = PayloadCrypto.decodePayload(payload) ?: return null
            val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
            val calls = ArrayList<CallEntry>()
            val arr = o.optJSONArray("calls")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    calls.add(
                        CallEntry(
                            number = c.optString("n"),
                            name = c.optString("name"),
                            ts = c.optLong("ts"),
                            durSec = c.optLong("dur"),
                            type = c.optString("type"),
                        )
                    )
                }
            }
            val sms = ArrayList<SmsEntry>()
            val sarr = o.optJSONArray("sms")
            if (sarr != null) {
                for (i in 0 until sarr.length()) {
                    val s = sarr.getJSONObject(i)
                    sms.add(
                        SmsEntry(
                            address = s.optString("a"),
                            body = s.optString("b"),
                            ts = s.optLong("ts"),
                            box = s.optString("box"),
                        )
                    )
                }
            }
            calls to sms
        }.getOrNull()

    /** Reason-aware failure text for the CALLS + SMS request. */
    private fun callsSmsFailureText(reason: String?): String = when (reason) {
        "callsms_permission_missing" ->
            "Calls + SMS failed — on the OTHER phone open this app's Setup screen " +
                "and grant the \"Calls & SMS\" card (Allow both permissions). One time only."
        "callsms_report_failed" ->
            "The other phone could not read its calls/SMS. Try again."
        else ->
            "Calls + SMS request failed on the other phone."
    }

    // =====================================================================
    // v1.9.0 NOTIFICATIONS report (WhatsApp / Messenger / everything)
    // =====================================================================

    /** Send the notif_report command and watch for the result. */
    fun requestNotifReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        setType(SignalType.notif_report)
        viewModelScope.launch {
            _ui.value = _ui.value.copy(
                sending = true, isError = false, resultText = "",
                isRequestingNotif = true, notifEntries = emptyList(),
            )
            // v1.10.7 RECOVERY — same rationale as requestUsageReport.
            val previous = runCatching {
                app.firestoreRepository.findRecentReportSignal(
                    _ui.value.targetDeviceId, SignalType.notif_report, "notifReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeNotifReport(previous.payload)
                    }
                    if (entries != null) {
                        _ui.value = _ui.value.copy(
                            sending = false, isRequestingNotif = false,
                            notifEntries = entries,
                            resultText = "Recovered the notification report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalNotifField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.value = _ui.value.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    )
                    observeNotifResult(previous.signalId)
                    return@launch
                }
            }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Notifications",
                    message = "Report the last 48 h of notifications",
                    type = SignalType.notif_report,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.value = _ui.value.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the notification report...",
                )
                observeNotifResult(signalId)
            }.onFailure { t ->
                _ui.value = _ui.value.copy(
                    sending = false, isError = true, isRequestingNotif = false,
                    resultText = "Failed to send signal: ${t.message}",
                )
            }
        }
    }

    private fun observeNotifResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalNotif(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeNotifReport(payload)
                    }
                    if (entries != null) {
                        _ui.value = _ui.value.copy(
                            isRequestingNotif = false,
                            notifEntries = entries,
                            resultText = "Notification report received (cloud copy deleted).",
                        )
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalNotifField(signalId)
                        }
                    } else {
                        _ui.value = _ui.value.copy(
                            isRequestingNotif = false, isError = true,
                            resultText = "Notification report received but could not be decoded.",
                        )
                    }
                    gate.cancel()
                }
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.isRequestingNotif) {
                            _ui.value = _ui.value.copy(
                                isRequestingNotif = false, isError = true,
                                resultText = notifFailureText(reason),
                            )
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(60_000L)
            if (_ui.value.isRequestingNotif) {
                _ui.value = _ui.value.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                )
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingNotif) {
                _ui.value = _ui.value.copy(
                    sending = false, isRequestingNotif = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                )
            }
        }
    }

    /** Encrypted payload -> notification rows, newest first (null = undecodable). */
    private fun decodeNotifReport(payload: String): List<NotifEntry>? = runCatching {
        val bytes = PayloadCrypto.decodePayload(payload) ?: return null
        val arr = org.json.JSONArray(String(bytes, Charsets.UTF_8))
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            NotifEntry(
                app = o.optString("app"),
                pkg = o.optString("pkg"),
                title = o.optString("title"),
                text = o.optString("text"),
                ts = o.optLong("ts"),
            )
        }
    }.getOrNull()

    /** Reason-aware failure text for the NOTIFICATIONS request. */
    private fun notifFailureText(reason: String?): String = when (reason) {
        "notif_listener_disabled" ->
            "Notification report failed — on the OTHER phone open Settings, search " +
                "\"Notification access\", and allow it for this app. One time only."
        "notif_report_failed" ->
            "The other phone could not read its notification buffer. Try again."
        else ->
            "Notification report request failed on the other phone."
    }

    // =====================================================================
    // v1.12.0 FILE MANAGER — real-time remote browse + chunked download.
    // No database anywhere: every listing is read fresh from the kid
    // phone's storage at request time, arrives encrypted in the signal
    // doc, and its cloud copy is wiped the moment it is displayed.
    // =====================================================================

    /** Open the kid phone's storage root (first screen of the file manager). */
    fun openFileManager() {
        // Privacy sweep: a listing that landed while nobody was watching
        // stays encrypted in its signal doc — wipe that field now (a fresh
        // browse is about to be requested anyway; same self-healing
        // contract as the usage/calls/notif reports).
        viewModelScope.launch {
            runCatching {
                val previous = app.firestoreRepository.findRecentReportSignal(
                    _ui.value.targetDeviceId, SignalType.file_browse, "fileList",
                )
                if (previous?.payload != null) {
                    app.firestoreRepository.clearSignalFileListField(previous.signalId)
                }
            }
        }
        browseFiles(null)
    }

    /** Request a fresh listing of [path] (null / blank = storage root). */
    fun browseFiles(path: String?) {
        if (_ui.value.targetDeviceId.isBlank()) return
        val wirePath = path?.trim()?.takeIf { it.isNotEmpty() } ?: "root"
        // Rapid folder taps: the previous request's gate (send + observers)
        // is cancelled as a WHOLE before a new one starts, so a slow old
        // request can never overwrite a newer listing.
        filesJob?.cancel()
        val gate = Job()
        filesJob = gate

        viewModelScope.launch(gate) {
            _ui.value = _ui.value.copy(
                files = _ui.value.files.copy(
                    active = true, requesting = true, isError = false,
                    statusText = "Sending the folder request…",
                ),
            )
            var sentAny = false
            // v1.13.0 COLD-WAKE: a frozen kid phone can hold the first push
            // for minutes; re-send (light budget) while nobody answered.
            for (push in 1..Constants.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "File browser",
                        message = wirePath,
                        type = SignalType.file_browse,
                        targetDeviceId = _ui.value.targetDeviceId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    _ui.value = _ui.value.copy(
                        files = _ui.value.files.copy(
                            requesting = true,
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    )
                    observeFileListing(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.value = _ui.value.copy(
                            files = _ui.value.files.copy(
                                requesting = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        )
                        return@launch
                    }
                }
                if (push == Constants.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
                // Listing arrived / error shown / user moved on → stop.
                if (!_ui.value.files.requesting || !gate.isActive) break
            }
        }
    }

    /** Navigate one level up from the displayed folder (stops at the root). */
    fun browseUp() {
        val f = _ui.value.files
        if (f.path.isBlank()) { browseFiles(null); return }
        val root = f.root.ifBlank { "/storage/emulated/0" }
        if (f.path == root) return          // already at the top
        val parent = File(f.path).parent ?: root
        browseFiles(parent)
    }

    /** Re-request the currently displayed folder (refresh button). */
    fun refreshFiles() { browseFiles(_ui.value.files.path.ifBlank { null }) }

    /** Close the file manager (listeners die with the gate in onCleared). */
    fun closeFileManager() {
        filesJob?.cancel()
        filesJob = null
        _ui.value = _ui.value.copy(files = FileBrowserUiState())
    }

    /** Watch one file_browse signal for its listing / failure. [gate] is
     *  the browse's own job — cancelled wholesale by the next tap. */
    private fun observeFileListing(signalId: String, gate: Job) {
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalFileList(signalId).collect { payload ->
                if (payload != null) {
                    val listing = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeFileList(payload)
                    }
                    if (listing != null) {
                        _ui.value = _ui.value.copy(
                            files = _ui.value.files.copy(
                                active = true, requesting = false, isError = false,
                                path = listing.path,
                                root = listing.root,
                                entries = listing.entries,
                                total = listing.total,
                                truncated = listing.truncated,
                                statusText = "",
                            ),
                        )
                    } else {
                        _ui.value = _ui.value.copy(
                            files = _ui.value.files.copy(
                                requesting = false, isError = true,
                                statusText = "Listing received but could not be decoded.",
                            ),
                        )
                    }
                    // Privacy: wipe the encrypted listing from the cloud the
                    // moment it is on screen (same contract as every report).
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileListField(signalId)
                    }
                    gate.cancel()
                }
            }
        }
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.files.requesting) {
                            _ui.value = _ui.value.copy(
                                files = _ui.value.files.copy(
                                    requesting = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            )
                        }
                        gate.cancel()
                    }
                }
        }
        // Honest waiting hints (same pacing as the reports).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(60_000L)
            if (_ui.value.files.requesting && gate.isActive) {
                _ui.value = _ui.value.copy(
                    files = _ui.value.files.copy(
                        statusText = "Still waiting — the other phone has not picked " +
                            "this up yet (offline, dozing, or its push was missed). " +
                            "It lands when that phone wakes; worst case ~15 min.",
                    ),
                )
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.files.requesting && gate.isActive) {
                _ui.value = _ui.value.copy(
                    files = _ui.value.files.copy(
                        requesting = false, isError = true,
                        statusText = "No pickup after 10 min — the other phone is " +
                            "offline right now.",
                    ),
                )
            }
        }
    }

    /**
     * Download ONE file from the kid phone. The kid streams it back as
     * encrypted chunk docs (kind = "file"); this collects the chunks as
     * they arrive (deleting each consumed doc), then assembles + saves the
     * file the moment the done-marker lands.
     */
    fun downloadFile(entry: FileEntry) {
        if (_ui.value.targetDeviceId.isBlank() || entry.isDir) return
        fileDownloadJob?.cancel()
        val gate = Job()
        fileDownloadJob = gate

        viewModelScope.launch(gate) {
            _ui.value = _ui.value.copy(
                fileDownload = FileDownloadUiState(
                    active = true,
                    name = entry.name,
                    path = entry.path,
                    totalBytes = entry.size,
                    statusText = "Sending the download command…",
                ),
            )
            var sentAny = false
            // v1.13.0 COLD-WAKE: same light retry as the folder listing —
            // re-send the download command while the phone has not picked
            // any of them up (fresh pushes land ~2 s after the process
            // wakes; the kid's file service is idempotent per signal doc).
            for (push in 1..Constants.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "File download",
                        message = entry.path,
                        type = SignalType.file_download,
                        targetDeviceId = _ui.value.targetDeviceId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    _ui.value = _ui.value.copy(
                        fileDownload = _ui.value.fileDownload.copy(
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    )
                    collectFileChunks(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.value = _ui.value.copy(
                            fileDownload = _ui.value.fileDownload.copy(
                                isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        )
                        return@launch
                    }
                }
                if (push == Constants.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
                // Chunks started / error shown / user cancelled → stop.
                if (_ui.value.fileDownload.bytesReceived > 0L ||
                    _ui.value.fileDownload.isError || !gate.isActive
                ) break
            }
        }
    }

    /** Collect the encrypted chunks of one download + react to done/failed.
     *  [gate] is the download's own job — cancelled by cancelFileDownload. */
    private fun collectFileChunks(signalId: String, gate: Job) {
        // The chunk listener and the done-marker listener run on DIFFERENT
        // Firestore callback threads — every touch of [chunks] is locked.
        val fileLock = Any()
        val chunks = sortedMapOf<Int, ByteArray>()

        // v1.22.3 (audit H8): the decode used to runBlocking() INSIDE the
        // Firestore event-thread callback — one slow decrypt stalled EVERY
        // other snapshot delivery in the process (a big download on a slow
        // phone = ANR territory). Raw chunks now ride a channel to a
        // dedicated IO consumer; the Firestore thread only enqueues.
        // UNLIMITED is bounded in practice by FILE_DOWNLOAD_MAX_CHUNKS — the
        // same data the decoded map holds anyway.
        val decodePipe = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
        viewModelScope.launch(gate + Dispatchers.IO) {
            for (msg in decodePipe) {
                val plain = PayloadCrypto.decodePayload(msg.second)
                if (plain == null) continue
                val dup = synchronized(fileLock) {
                    if (chunks.containsKey(msg.first)) true
                    else { chunks[msg.first] = plain; false }
                }
                if (dup) continue
                _ui.value = _ui.value.copy(
                    fileDownload = _ui.value.fileDownload.copy(
                        bytesReceived = _ui.value.fileDownload.bytesReceived + plain.size,
                        statusText = "Streaming…",
                    ),
                )
                // Consume server-side (keeps Firestore storage clean).
                app.firestoreRepository.deleteLiveChunk(signalId, msg.first)
            }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    if (chunkKind != "file") return@observeLiveChunks
                    synchronized(fileLock) {
                        if (chunks.containsKey(seq)) return@observeLiveChunks
                    }
                    decodePipe.trySend(seq to data)
                },
            ).collect { }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalFileDone(signalId).collect { payload ->
                if (payload == null) return@collect
                val done = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = PayloadCrypto.decodePayload(payload) ?: return@withContext null
                        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
                        Triple(o.optString("name"), o.optLong("size"), o.optInt("chunks"))
                    }.getOrNull()
                }
                if (done == null) return@collect
                val (name, size, chunkCount) = done

                // Firestore delivers the two listeners on different threads —
                // the last chunk snapshot may still be in flight when the
                // done-marker lands. Settle up to 15 s for the full set.
                val settled = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    while (true) {
                        val have = synchronized(fileLock) { chunks.size }
                        if (have >= chunkCount) return@withTimeoutOrNull true
                        delay(250L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true

                // Assemble + save off the main thread.
                val saved = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val expected = synchronized(fileLock) {
                        (0 until chunkCount).map { chunks[it] }
                    }
                    if (!settled || expected.any { it == null } || expected.isEmpty()) {
                        null
                    } else {
                        // v1.22.3 (audit H9): the old reduce { acc + b } copied
                        // the whole prefix once per chunk — a 20 MB / 40-chunk
                        // download churned ~400 MB of allocations. Stream the
                        // parts into ONE pre-sized buffer instead.
                        val parts = expected.filterNotNull()
                        val bos = java.io.ByteArrayOutputStream(parts.sumOf { it.size })
                        for (b in parts) bos.write(b)
                        val assembled = bos.toByteArray()
                        if (size in 1..assembled.size.toLong() * 2) {
                            saveDownloadedFile(name.ifBlank { "download" }, assembled)
                        } else null
                    }
                }
                _ui.value = _ui.value.copy(
                    fileDownload = _ui.value.fileDownload.copy(
                        active = false,
                        isError = saved == null,
                        savedTo = saved ?: "",
                        statusText = if (saved != null)
                            "Saved to $saved — cloud copies deleted."
                        else
                            "Chunks were lost in transit (received " +
                                "${synchronized(fileLock) { chunks.size }}/$chunkCount). Try again.",
                    ),
                )
                // Cleanup: sweep any leftover chunk docs + wipe the marker.
                wipeCloudPayload {
                    app.firestoreRepository.clearSignalFileDoneField(signalId)
                    runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                }
                gate.cancel()
            }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.fileDownload.active) {
                            _ui.value = _ui.value.copy(
                                fileDownload = _ui.value.fileDownload.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            )
                        }
                        gate.cancel()
                    }
                }
        }

        // 20 min hard ceiling for the whole transfer.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(20 * 60_000L)
            if (_ui.value.fileDownload.active && gate.isActive) {
                _ui.value = _ui.value.copy(
                    fileDownload = _ui.value.fileDownload.copy(
                        active = false, isError = true,
                        statusText = "Download timed out (partial: " +
                            "${_ui.value.fileDownload.bytesReceived} bytes). Try again.",
                    ),
                )
            }
        }
    }

    /** Cancel the active download (before or during the transfer). */
    fun cancelFileDownload() {
        fileDownloadJob?.cancel()
        fileDownloadJob = null
        _ui.value = _ui.value.copy(fileDownload = FileDownloadUiState())
    }

    /** Dismiss the finished-download banner. */
    fun clearFileDownloadBanner() {
        _ui.value = _ui.value.copy(fileDownload = FileDownloadUiState())
    }

    // ------------------------------------------------------------ photo peek

    /**
     * v1.16.0 PHOTO PEEK — ask the kid for an in-app preview of ONE image.
     * Same cold-wake pushes as a download (fresh pushes land ~2 s after the
     * process wakes; the service is idempotent per signal doc), then collect
     * the single preview chunk + done marker, decode it and show it inline.
     *
     * v1.17.0: [posMs] >= 0 asks for the VIDEO frame at that position (the
     * scrub slider) — appended to the wire as "|pos=<ms>"; every other peek
     * (photo / video opening thumb / audio) sends the plain path, exactly
     * the v1.16.0 bytes, so an OLD kid still answers photo peeks.
     */
    fun peekFile(entry: FileEntry, posMs: Long = -1L) {
        if (_ui.value.targetDeviceId.isBlank() || entry.isDir) return
        val isImage = FileBrowser.isImageFileName(entry.name)
        val isVideo = FileBrowser.isVideoFileName(entry.name)
        val isAudio = FileBrowser.isAudioFileName(entry.name)
        if (!isImage && !isVideo && !isAudio) return
        // Only a VIDEO can be scrubbed — the slider only exists for videos.
        val scrub = isVideo && posMs >= 0
        filePeekJob?.cancel()
        lastPeekedEntry = entry
        val gate = Job()
        filePeekJob = gate

        viewModelScope.launch(gate) {
            _ui.value = _ui.value.copy(
                filePeek = FilePeekUiState(
                    active = true,
                    name = entry.name,
                    kind = when { isVideo -> "video"; isAudio -> "audio"; else -> "image" },
                    fullSizeBytes = entry.size,
                    statusText = when {
                        scrub -> "Seeking to ${formatPosMs(posMs)}…"
                        else -> "Opening from the other phone…"
                    },
                ),
            )
            var sentAny = false
            for (push in 1..Constants.FILES_WAKE_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = when { isVideo -> "Video peek"; isAudio -> "Audio peek"; else -> "Photo peek" },
                        message = if (scrub) "${entry.path}|pos=$posMs" else entry.path,
                        type = SignalType.file_peek,
                        targetDeviceId = _ui.value.targetDeviceId,
                    )
                } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

                result.onSuccess { signalId ->
                    sentAny = true
                    _ui.value = _ui.value.copy(
                        filePeek = _ui.value.filePeek.copy(
                            statusText = if (push == 1)
                                "Opening from the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    )
                    collectPeekChunks(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.value = _ui.value.copy(
                            filePeek = _ui.value.filePeek.copy(
                                active = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        )
                        return@launch
                    }
                }
                if (push == Constants.FILES_WAKE_MAX_PUSHES) break
                kotlinx.coroutines.delay(Constants.WAKE_RETRY_INTERVAL_MS)
                if (_ui.value.filePeek.photoBase64 != null ||
                    _ui.value.filePeek.isError || !gate.isActive
                ) break
            }
        }
    }

    /** Collect the preview chunks of one peek + react to done/failed. */
    private fun collectPeekChunks(signalId: String, gate: Job) {
        val peekLock = Any()
        val chunks = sortedMapOf<Int, ByteArray>()

        // v1.22.3 (audit H8): same channel hop as collectFileChunks — the
        // decode must never runBlocking() the Firestore event thread.
        val decodePipe = kotlinx.coroutines.channels.Channel<Pair<Int, String>>(
            kotlinx.coroutines.channels.Channel.UNLIMITED
        )
        viewModelScope.launch(gate + Dispatchers.IO) {
            for (msg in decodePipe) {
                val plain = PayloadCrypto.decodePayload(msg.second)
                if (plain == null) continue
                val dup = synchronized(peekLock) {
                    if (chunks.containsKey(msg.first)) true
                    else { chunks[msg.first] = plain; false }
                }
                if (dup) continue
                _ui.value = _ui.value.copy(
                    filePeek = _ui.value.filePeek.copy(
                        statusText = "Streaming…",
                    ),
                )
                app.firestoreRepository.deleteLiveChunk(signalId, msg.first)
            }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeLiveChunks(
                signalId,
                onChunk = { seq, chunkKind, data ->
                    if (chunkKind != "file") return@observeLiveChunks
                    synchronized(peekLock) {
                        if (chunks.containsKey(seq)) return@observeLiveChunks
                    }
                    decodePipe.trySend(seq to data)
                },
            ).collect { }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalFileDone(signalId).collect { payload ->
                if (payload == null) return@collect
                // v1.17.0: the done marker now also carries the media facts
                // (kind / durMs / w / h / posMs). Old kids send none of those
                // — every read is opt* and falls back to image/0/0x0, so the
                // v1.16.0 photo flow is byte-compatible.
                val done = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = PayloadCrypto.decodePayload(payload) ?: return@withContext null
                        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
                        DoneMarker(
                            name = o.optString("name"),
                            size = o.optLong("size"),
                            chunks = o.optInt("chunks"),
                            kind = o.optString("kind", "image"),
                            durMs = o.optLong("durMs", 0L),
                            w = o.optInt("w", 0),
                            h = o.optInt("h", 0),
                            posMs = o.optLong("posMs", -1L),
                        )
                    }.getOrNull()
                }
                if (done == null) return@collect

                // v1.17.0: a metadata-only answer (audio without album art,
                // or a video whose codec gave no frame) sends ZERO chunks by
                // design — complete immediately with the facts and no image.
                if (done.chunks == 0) {
                    _ui.value = _ui.value.copy(
                        filePeek = _ui.value.filePeek.copy(
                            active = false, isError = false,
                            photoBase64 = null,
                            previewBytes = 0,
                            kind = done.kind,
                            durationMs = done.durMs,
                            width = done.w,
                            height = done.h,
                            posMs = done.posMs,
                            statusText = "",
                        ),
                    )
                    wipeCloudPayload {
                        app.firestoreRepository.clearSignalFileDoneField(signalId)
                        runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                    }
                    gate.cancel()
                    return@collect
                }

                val settled = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    while (true) {
                        val have = synchronized(peekLock) { chunks.size }
                        if (have >= done.chunks) return@withTimeoutOrNull true
                        delay(250L)
                    }
                    @Suppress("UNREACHABLE_CODE")
                    false
                } == true

                val assembled = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val expected = synchronized(peekLock) {
                        (0 until done.chunks).map { chunks[it] }
                    }
                    if (!settled || expected.any { it == null } || expected.isEmpty()) null
                    else {
                        // v1.22.3 (audit H9): pre-sized ByteArrayOutputStream
                        // instead of the O(n^2) reduce { acc + b }.
                        val parts = expected.filterNotNull()
                        val bos = java.io.ByteArrayOutputStream(parts.sumOf { it.size })
                        for (b in parts) bos.write(b)
                        bos.toByteArray()
                    }
                }

                if (assembled != null && done.size in 1..assembled.size.toLong() * 2) {
                    val b64 = android.util.Base64.encodeToString(assembled, android.util.Base64.NO_WRAP)
                    _ui.value = _ui.value.copy(
                        filePeek = _ui.value.filePeek.copy(
                            active = false, isError = false,
                            photoBase64 = b64,
                            previewBytes = assembled.size.toLong(),
                            kind = done.kind,
                            durationMs = done.durMs,
                            width = done.w,
                            height = done.h,
                            posMs = done.posMs,
                            statusText = "",
                        ),
                    )
                } else {
                    _ui.value = _ui.value.copy(
                        filePeek = _ui.value.filePeek.copy(
                            active = false, isError = true,
                            statusText = "The preview was lost in transit. Try again.",
                        ),
                    )
                }
                wipeCloudPayload {
                    app.firestoreRepository.clearSignalFileDoneField(signalId)
                    runCatching { app.firestoreRepository.deleteAllLiveChunks(signalId) }
                }
                gate.cancel()
            }
        }

        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (_ui.value.filePeek.active) {
                            _ui.value = _ui.value.copy(
                                filePeek = _ui.value.filePeek.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            )
                        }
                        gate.cancel()
                    }
                }
        }

        // Peek should be FAST — a stuck request must not linger like a big
        // download can.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(90_000L)
            if (_ui.value.filePeek.active && gate.isActive) {
                _ui.value = _ui.value.copy(
                    filePeek = _ui.value.filePeek.copy(
                        active = false, isError = true,
                        statusText = "Preview timed out. Try again (or use DOWNLOAD).",
                    ),
                )
            }
        }
    }

    /** Cancel the active peek (before or during the transfer). */
    fun cancelFilePeek() {
        filePeekJob?.cancel()
        filePeekJob = null
        _ui.value = _ui.value.copy(filePeek = FilePeekUiState())
    }

    /** Dismiss the arrived preview / close the viewer. */
    fun clearFilePeekViewer() {
        _ui.value = _ui.value.copy(filePeek = FilePeekUiState())
    }

    /** "SAVE FULL COPY" in the viewer — a normal download of the ORIGINAL
     *  file (full quality, saved to Downloads). */
    fun downloadPeekedFile() {
        lastPeekedEntry?.let { downloadFile(it) }
    }

    /**
     * v1.17.0: the video slider settled — re-peek the SAME file for the
     * frame at [posMs]. Only valid for a video (the slider only exists
     * there); guarded again inside so a stale call can never browse-spam.
     */
    fun scrubVideoPeek(posMs: Long) {
        val entry = lastPeekedEntry ?: return
        if (!FileBrowser.isVideoFileName(entry.name)) return
        if (posMs < 0) return
        peekFile(entry, posMs)
    }

    /** "1:23" / "0:07" — shared by the seeking status and the slider labels. */
    private fun formatPosMs(ms: Long): String {
        val total = (ms.coerceAtLeast(0L) / 1000L)
        return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
    }

    /**
     * v1.17.0: the peek done-marker JSON, parsed once in
     * [collectPeekChunks]. kind/durMs/w/h/posMs are absent on old kids —
     * the opt defaults keep those answers byte-compatible with v1.16.0.
     */
    private data class DoneMarker(
        val name: String,
        val size: Long,
        val chunks: Int,
        val kind: String,
        val durMs: Long,
        val w: Int,
        val h: Int,
        val posMs: Long,
    )

    /** Decrypt + parse a file listing payload. */
    private data class DecodedListing(
        val path: String, val root: String,
        val total: Int, val truncated: Boolean,
        val entries: List<FileEntry>,
    )

    private fun decodeFileList(payload: String): DecodedListing? = runCatching {
        val bytes = PayloadCrypto.decodePayload(payload) ?: return null
        val o = org.json.JSONObject(String(bytes, Charsets.UTF_8))
        val arr = o.optJSONArray("entries") ?: return null
        val entries = ArrayList<FileEntry>(arr.length())
        val dirPath = o.optString("path")
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            val name = e.optString("n")
            if (name.isBlank()) continue
            entries.add(
                FileEntry(
                    name = name,
                    path = if (dirPath.endsWith("/")) "$dirPath$name" else "$dirPath/$name",
                    isDir = e.optBoolean("d"),
                    size = e.optLong("s"),
                    lastModified = e.optLong("m"),
                )
            )
        }
        DecodedListing(
            path = dirPath,
            root = o.optString("root"),
            total = o.optInt("total", entries.size),
            truncated = o.optBoolean("truncated"),
            entries = entries,
        )
    }.getOrNull()

    /** Reason-aware failure text for the FILE MANAGER. */
    private fun fileFailureText(reason: String?): String = when (reason) {
        "file_access_missing" ->
            "File manager failed — on the OTHER phone open this app, Setup, " +
                "item \"10. All Files Access\", and allow it (Settings → Apps → " +
                "Device Guard → Permissions → Files and media → Allow management " +
                "of all files). One time only."
        "file_path_rejected" ->
            "That path was rejected on the other phone. Go back and reopen the folder."
        "file_read_failed" ->
            "The other phone could not read that file (moved or protected). Try again."
        "file_too_large" ->
            "That file is larger than 20 MB — the download cap. Open it from a " +
                "smaller copy if you need it."
        "file_upload_failed" ->
            "The other phone lost its connection while streaming the file. Try again."
        "file_browse_failed" ->
            "The other phone could not read that folder (permission revoked or " +
                "folder deleted). Try again."
        "overlay_permission_missing" ->
            "File manager failed — on the OTHER phone enable \"Display over other " +
                "apps\" for this app (Setup item 0.2)."
        "image_unsupported" ->
            "That format is not previewable yet (HEIC etc.) — use DOWNLOAD for " +
                "this file."
        "image_decode_failed" ->
            "The other phone could not decode that image (corrupted or an " +
                "unreadable format). Try DOWNLOAD instead."
        "media_read_failed" ->
            "The other phone could not read that media file (corrupt container " +
                "or an unsupported codec). Try DOWNLOAD instead."
        "file_peek_launch_failed", "file_service_start_failed" ->
            "Could not start the preview on the other phone. Try again."
        else ->
            "File manager request failed on the other phone."
    }

    /** Save assembled bytes where the owner can find them (Downloads). */
    private fun saveDownloadedFile(name: String, bytes: ByteArray): String? {
        return try {
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "download" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, guessMimeType(safeName))
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = app.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: return null
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                "Downloads/$safeName"
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                var target = File(dir, safeName)
                var i = 1
                val base = File(safeName).nameWithoutExtension
                val ext = File(safeName).extension
                while (target.exists()) {
                    target = if (ext.isNotBlank()) File(dir, "$base($i).$ext") else File(dir, "$base($i)")
                    i++
                }
                target.writeBytes(bytes)
                target.absolutePath
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Rough mime guess so gallery/file apps preview the download nicely. */
    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "heic" -> "image/heic"
        "mp4" -> "video/mp4"
        "3gp" -> "video/3gpp"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "wav" -> "audio/wav"
        "amr" -> "audio/amr"
        "ogg" -> "audio/ogg"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "json" -> "application/json"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "zip" -> "application/zip"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    /** STOP button — tells the kid phone to end the session too. */
    fun rtStop() {
        rtClient?.stop(byOwner = true)
        rtClient = null
        _ui.value = _ui.value.copy(rt = RtUiState(checkOk = _ui.value.rt.checkOk, checkText = _ui.value.rt.checkText))
    }

    /** Fresh short session id (no dashes — friendly to Firestore doc ids). */
    private fun newRtSessionId(): String =
        java.util.UUID.randomUUID().toString().replace("-", "").take(20)

    /** Create the signaling doc + wake the kid. False = cannot even start. */
    private suspend fun rtSetupOk(sessionId: String, kind: String, type: SignalType): Boolean {
        // v1.22.3 (audit H1): the session doc records its TARGET device so
        // the rules can bind kid access to exactly that phone.
        val target = _ui.value.targetDeviceId
        if (RealtimeSignaling.createSession(sessionId, kind, target).isFailure) return false
        val sent = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
            app.firestoreRepository.sendSignal(
                title = "Realtime session",
                message = sessionId,
                type = type,
                targetDeviceId = _ui.value.targetDeviceId,
            )
        }
        if (sent == null || sent.isFailure) {
            // v1.21.4 (audit): the wake send failed — the kid will NEVER
            // answer, so the freshly-created session doc is garbage. The
            // TTL cron sweeps signals and LIVE sessions but never-started
            // rt_sessions docs used to linger for 2 h. Delete it now.
            runCatching { RealtimeSignaling.deleteSession(sessionId) }
            return false
        }
        return true
    }

    override fun onCleared() {
        // Release the live player; the receiver's stream self-caps safely.
        stopLiveAudio()
        // v1.21.10 (audit A): end any REALTIME session BY OWNER. The old
        // byOwner=false tore down only OUR side — the kid's PeerConnection
        // saw CLOSED/FAILED late (or never), burned its relay retry, and
        // kept the MIC/CAMERA hot until the 10-minute cap, streaming to a
        // phone that was no longer listening. status=stop makes the kid
        // tear down within its observer latency (~instant). The Sender
        // backstack entry is popped on tab-away (saveState), so the owner's
        // audio/view is gone here anyway — nobody is watching.
        rtClient?.stop(byOwner = true)
        rtClient = null
        // v1.12.0 FILE MANAGER: drop browse + download listeners (chunk
        // docs left in the cloud are swept by the kid's late sweep).
        filesJob?.cancel()
        fileDownloadJob?.cancel()
        super.onCleared()
    }

    private fun observeStatus(signalId: String) {
        // v1.7.5: the old collector NEVER terminated — every sent signal left
        // one more Firestore snapshot listener attached until the ViewModel
        // died. Terminal statuses now cancel the gate so long Sender sessions
        // do not accumulate listeners ("delivered" is NOT terminal: a capture
        // command can still transition delivered -> failed).
        val gate = Job()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatus(signalId).collect { status ->
                val current = _ui.value
                val newText = when(status) {
                    com.signal.receiver.model.SignalStatus.sent -> "Sent — waiting for the other phone…"
                    com.signal.receiver.model.SignalStatus.delivered -> {
                        when (_ui.value.type) {
                            com.signal.receiver.model.SignalType.stop -> "Done — the alarm was stopped on the other phone!"
                            com.signal.receiver.model.SignalType.location_start -> "Delivered — live tracking started. Updates appear in MONITOR › Live Tracking."
                            com.signal.receiver.model.SignalType.location_stop -> "Done — tracking stopped."
                            com.signal.receiver.model.SignalType.message -> "Delivered — the message popped up on the other phone!"
                            com.signal.receiver.model.SignalType.screenshot -> "Screenshot command delivered..."
                            com.signal.receiver.model.SignalType.snapshot -> "Snapshot command delivered..."
                            com.signal.receiver.model.SignalType.record_audio -> "Audio command delivered..."
                            com.signal.receiver.model.SignalType.live_audio -> "LIVE audio starting on the target phone..."
                            com.signal.receiver.model.SignalType.live_video -> "LIVE video starting on the target phone..."
                            com.signal.receiver.model.SignalType.live_screen -> "LIVE screen starting on the target phone..."
                            com.signal.receiver.model.SignalType.rt_check -> "Waking the target phone for a REALTIME check..."
                            com.signal.receiver.model.SignalType.rt_audio -> "Starting REALTIME audio (direct link)..."
                            com.signal.receiver.model.SignalType.rt_camera -> "Starting REALTIME camera (direct link)..."
                            com.signal.receiver.model.SignalType.rt_cam_audio -> "Starting REALTIME video call (camera + voice)..."
                            com.signal.receiver.model.SignalType.rt_screen -> "Starting REALTIME screen (direct link)..."
                            com.signal.receiver.model.SignalType.rt_screen_audio -> "Starting REALTIME screen cast (screen + voice)..."
                            com.signal.receiver.model.SignalType.usage_report -> "Asking the other phone for its app usage..."
                            com.signal.receiver.model.SignalType.callsms_report -> "Asking the other phone for calls + SMS..."
                            com.signal.receiver.model.SignalType.notif_report -> "Asking the other phone for its notifications..."
                            com.signal.receiver.model.SignalType.rt_back_camera -> "Starting REALTIME back camera (direct link)..."
                            com.signal.receiver.model.SignalType.file_browse -> "Asking the other phone for its folder listing..."
                            com.signal.receiver.model.SignalType.file_download -> "Asking the other phone to send that file..."
                            else -> "Delivered — the alarm is now RINGING on the other phone!"
                        }
                    }
                    com.signal.receiver.model.SignalStatus.stopped -> "Done — the receiver stopped the alarm!"
                    com.signal.receiver.model.SignalStatus.failed -> "Failed — the other phone did not respond. It may be offline, out of network, or the app was killed on that phone."
                    com.signal.receiver.model.SignalStatus.expired -> "Expired — the other phone never picked this up (offline too long). Try again later."
                    else -> "Status: ${status.name}"
                }
                // v1.10.0: "expired" is a FAILURE for the owner (nothing
                // happened) — it used to render in the success-green card.
                _ui.value = _ui.value.copy(
                    resultText = newText,
                    isError = status == com.signal.receiver.model.SignalStatus.failed ||
                        status == com.signal.receiver.model.SignalStatus.expired,
                )
                if (status == SignalStatus.failed || status == SignalStatus.expired ||
                    status == SignalStatus.stopped
                ) {
                    gate.cancel()
                }
            }
        }
    }
}

