package com.signal.receiver.ui.sender

import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.AmbientAudio
import com.signal.receiver.util.Presence
import org.webrtc.VideoTrack

// =============================================================================
// v1.22.7 (audit H10 part 3 — god-file split): the thirteen top-level UI-state
// data classes moved VERBATIM out of SenderViewModel.kt (they preceded the
// class itself). Same package, same names, same visibility — every reference
// in SenderViewModel / SenderScreen / SenderDialogs / SenderScreenHelpers
// resolves exactly as before; no import changed anywhere.
// =============================================================================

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
    /** v1.23.61 (audit idea 2): the TARGET phone's cloud-channel state as
     *  reported by its own bridge telemetry (btel on the device doc).
     *  null = unknown (old app / unreadable); true = the phone's direct
     *  Firestore channel stalled recently and it is living on the HTTPS
     *  rescue lane; false = healthy. lastSeen alone can NOT tell these
     *  apart — the bridge KEEPS lastSeen fresh, which is exactly why the
     *  “deeply asleep” lie of 2026-11-13 was invisible. */
    val channelDegraded: Boolean? = null,
    /** v1.23.61 (idea 2): the human-readable one-liner for the above
     *  (stall/bridge/kick counts + how long ago) — rendered verbatim
     *  under the receiver line on the CHECK card. */
    val channelNote: String? = null,
)

/** State of a LIVE broadcast session (near-live audio, video or screen feed). */
data class LiveStreamUiState(
    val active: Boolean = false,
    val kind: String = "audio",          // LiveStreamService.KIND_AUDIO / KIND_VIDEO / KIND_SCREEN
    val signalId: String = "",
    // v1.23.32 (audit H-17): audioChunksPlayed MOVED OUT — it changed on
    // EVERY played chunk and each bump copied the whole SenderUiState,
    // recomposing the entire SenderScreen at the chunk cadence. The counter
    // now rides [SenderViewModel.liveAudioChunks] (same treatment as the
    // v1.22.3 frame fix).
    // v1.23.33 (audit I-05): dead lastAudioBase64 REMOVED with it — nothing
    // read it anymore (H-17's fix orphaned the field).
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
     *  camera session). v1.23.90: drives the FLIP label only — the
     *  renderer mirror is gone ([LiveViewMirrorPolicy]). */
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
    /** v1.22.15 WIDE VIEW: the kid is capturing the sensor's FULL readout
     *  mode (the snapshot's view) instead of the in-cap "video" mode —
     *  the fix for HALs that center-crop every listed smaller mode. */
    val wideOn: Boolean = false,
    /** v1.22.15: a wide-view toggle request is in flight (button disabled). */
    val widePending: Boolean = false,
    /** v1.22.15: the kid's camera-mode report — "capture=1600x1200@15;
     *  native=3264x2448;wide=off". Field-diagnosis without logcat. */
    val cameraInfo: String = "",
    /** v1.22.18 HONEST FRAME METER: what the kid's camera REALLY delivers
     *  for the current mode ("816x612@7"), measured before the encoder —
     *  next to cameraInfo's REQUEST it exposes a silently cropping/scaling
     *  camera driver on the screen alone. */
    val cameraActual: String = "",
    /** v1.22.19 CROP BADGE: the kid's caminfo verdict (";fov=full|crop").
     *  null = pre-v1.22.19 kid / not reported yet (badge hidden — never
     *  cry wolf without evidence), true = the whole sensor area is being
     *  streamed, false = the current mode is a suspected CENTER CROP (the
     *  live picture's edges are cut). Field case: wide off on the 8 MP
     *  front camera = 1440x1080 crop vs the 3264x2448 readout. */
    val fovFull: Boolean? = null,
    /** v1.22.20 SMOOTH VIDEO: the camera phone's uplink level from its
     *  5 s netinfo reports — "good|weak|bad" ("" = no report yet: the
     *  first seconds of the session, or a pre-v1.22.20 kid). Capacity-
     *  based (its own bandwidth estimate + RTT) — the SOFT-but-smooth
     *  side of the verdict. */
    val netKidLevel: String = "",
    /** v1.22.20: the kid report's raw numbers ("up=310|bw=350|rtt=210|
     *  fps=15|816x612") for the detail line under the video. */
    val netKidText: String = "",
    /** v1.22.20: THIS phone's own arrival level ("good|weak|bad", "" =
     *  not measured yet) — EXPERIENCE-based (inbound loss / freezes /
     *  decode fps), the packets-died-on-arrival side of the verdict. */
    val netOwnLevel: String = "",
    /** v1.22.20: this phone's arrival numbers ("in=2300|loss=0.4|rtt=
     *  120|fps=24") for the detail line under the video. */
    val netOwnText: String = "",
    /** v1.22.21 PATH VERDICT: true = the live session rides a TURN relay
     *  (a cloud server carries the video bytes — its quota/data is being
     *  spent, and a v1.22.21+ camera phone also caps itself at 2 Mbps to
     *  spare it), false = DIRECT phone-to-phone (no cloud server, no
     *  quota), null = not measured yet (the first seconds). Fed by BOTH
     *  5 s reports — this phone's own candidate-pair read and the kid's
     *  netinfo via= member describe the same pair and agree; either may
     *  land first and the newest wins. */
    val netViaRelay: Boolean? = null,
    /** v1.23.56 LOCAL PLAYBACK MUTE: true = the owner silenced THIS
     *  phone's playback of the session's sound (watch without hearing —
     *  the video and the session keep running, the other phone keeps
     *  sending). The owner's clarified mute; defaults false (audible) and
     *  every NEW session starts audible. */
    val muted: Boolean = false,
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

/**
 * v1.23.4 FILE SORT MODE — the owner's file-browser ordering (owner
 * request 2026-11-01: "files er sort-by: notungulo prothome ashbe — erokom
 * filter korar option rakho"). [NEWEST] is the DEFAULT so the newest
 * photos / videos / downloads sit at the top of every folder; the row of
 * chips in the browser flips between modes instantly (local re-sort of
 * the already-received listing — no new request to the kid phone).
 *
 * Ordering contract shared by BOTH sides (see [sortFileEntries]):
 *   - directories ALWAYS form the first block (a file manager the parent
 *     can navigate — folders never drown in a 500-file list),
 *   - the chosen mode orders each block.
 * The kid side (FileBrowser.listDirectory) pre-sorts NEWEST-first for the
 * same reason, so the 500-entry truncation window carries the NEWEST
 * entries — the owner's re-sort can only reorder what arrived.
 */
enum class FileSortMode(val label: String) {
    NEWEST("Newest first"),
    OLDEST("Oldest first"),
    NAME("Name A-Z"),
    LARGEST("Largest first"),
}

/**
 * v1.23.4: order a listing for display. Dirs first, then the mode within
 * each block; ties keep a stable case-insensitive name order. Pure
 * function — unit-tested, used by the ViewModel on arrival and on every
 * mode flip.
 */
fun sortFileEntries(entries: List<FileEntry>, mode: FileSortMode): List<FileEntry> {
    // The MODE's key is PRIMARY; the name is only the tiebreaker for
    // entries that compare equal (same mtime / same size) so the order
    // stays deterministic.
    val inGroup = when (mode) {
        FileSortMode.NEWEST ->
            compareByDescending<FileEntry> { it.lastModified }
                .thenBy { it.name.lowercase() }
        FileSortMode.OLDEST ->
            compareBy<FileEntry> { it.lastModified }
                .thenBy { it.name.lowercase() }
        FileSortMode.NAME ->
            compareBy<FileEntry> { it.name.lowercase() }
        FileSortMode.LARGEST ->
            compareByDescending<FileEntry> { it.size }
                .thenBy { it.name.lowercase() }
    }
    return entries.sortedWith(
        compareByDescending<FileEntry> { it.isDir }.thenComparator { a, b ->
            inGroup.compare(a, b)
        }
    )
}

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
    /** v1.23.4: the owner's chosen ordering — NEWEST by default (the
     *  request this field answers). Flipping it re-sorts [entries]
     *  locally; it never triggers a new request. */
    val sortMode: FileSortMode = FileSortMode.NEWEST,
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

/** v1.23.87 (the "high resolution er photo eto soto keno" round):
 *  what one received photo ACTUALLY is — the dimensions + byte size the
 *  Snapshots card now prints under every photo, so the owner SEES the
 *  difference between the 1600 px standard copy and the landed HD copy
 *  (front AND back, each lens labelled) instead of guessing. [isHd] is
 *  set by the lane that produced the bytes (preview vs HD pull); the
 *  vault-hydration path infers it (a saved copy longer than 2000 px can
 *  only be an HD copy — the preview lane is hard-capped at 1600 px). */
data class PhotoMeta(
    val width: Int,
    val height: Int,
    val bytes: Int,
    val isHd: Boolean,
) {
    /** "3.7 MB" / "240.0 KB" — the card's size half-line, delegating to
     *  the file manager's shared decimal formatter (one formatter, no
     *  drifting copies). */
    fun sizeText(): String = formatFileSize(bytes.toLong())

    /** "4608×3456 • 3.7 MB — HD copy" / "1600×1200 • 240 KB — standard". */
    fun line(): String = "${width}×${height} • ${sizeText()} — ${if (isHd) "HD copy" else "standard"}"

    companion object {
        /** The hydration inference boundary: the preview lane tops out at
         *  1600 px, the HD lane's own floor (A3) is 2560 px — anything
         *  longer than 2000 px on disk is an HD copy. */
        const val HD_INFER_MIN_PX = 2000
    }
}

data class SenderUiState(
    val title: String = "",
    val message: String = "",
    val type: SignalType = SignalType.both,
    val targetDeviceId: String = "",
    /** All devices, newest lastSeen first. */
    val devices: List<DeviceInfo> = emptyList(),
    /** Devices seen within [Presence.DEVICE_STALE_MS] — shown in the picker. */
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
    /** v1.23.87: what each displayed photo actually is (see [PhotoMeta]) —
     *  recomputed at every swap (preview arrival, HD pull, recovery,
     *  hydration) so the card's size line always matches the pixels. */
    val frontPhotoMeta: PhotoMeta? = null,
    val backPhotoMeta: PhotoMeta? = null,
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
    /** v1.24.02 WAKE feedback ("waking…" while the command travels). */
    val isSendingWake: Boolean = false,
    /** v1.23.55 REMOTE MUTE feedback ("muting…" while the command travels). */
    val isSendingMute: Boolean = false,
    val targetLat: Double? = null,
    val targetLng: Double? = null,
    /** v1.23.89: reverse-geocoded place name of the LIVE tracking target
     *  (village, upazila, district — see [PlaceNameResolver]). Null until
     *  the first successful lookup; cleared with the coordinates. */
    val targetPlaceName: String? = null,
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
    val audioDurationSec: Int = AmbientAudio.AUDIO_DURATION_DEFAULT_SEC,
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
    /** v1.23.0 AUTOMATIC CALL RECORDER — received recordings (ALL devices;
     *  the card filters by the picker's selected phone, which is the
     *  per-phone separation the owner asked for). */
    val callRecs: List<com.signal.receiver.calls.rec.OwnerCallRecStore.Owned> = emptyList(),
    /** A receive/clean pass is running (auto on open, manual via SYNC). */
    val callRecSyncing: Boolean = false,
    /** The on/off toggle command for the selected phone is in flight. */
    val callRecToggling: Boolean = false,
    /** Cloud recordings still waiting for THIS sync pass / next pass. */
    val callRecCloudWaiting: Int = 0,
    /** v1.23.19 SECURITY POWERS: the SET NEW UNLOCK PIN command is in
     *  flight (button shows "SETTING…"). */
    val isSendingPin: Boolean = false,
    /** v1.23.19 SECURITY POWERS: the factory-reset (wipe) command is in
     *  flight (button shows "WIPING…"). */
    val isWiping: Boolean = false,
    /** v1.23.19 SECURITY POWERS: the camera-block toggle for the selected
     *  phone is in flight. */
    val camBlockToggling: Boolean = false,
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
) {
    // v1.23.33 (audit M-19): data-class equals/hashCode are REFERENCE-based
    // for the ByteArray field — every instance looked "new" to
    // distinctUntilChanged/diff, and a future consumer silently relying on
    // structural equality would misbehave. The frame's identity IS its seq;
    // equality/hashCode follow it.
    override fun equals(other: Any?): Boolean =
        other is RtFramePayload && other.seq == seq && other.bytes?.size == bytes?.size
    override fun hashCode(): Int = seq * 31 + (bytes?.size ?: 0)
}

/**
 * =============================================================================
 * v1.23.90: the live-view MIRROR POLICY — the owner is a REMOTE viewer of
 * the kid's camera, never the selfie subject.
 *
 * History: v1.9.0 un-mirrored the BACK lens only ("mirroring it would flip
 * text and signage left-right") but kept the SELFIE mirror for the front
 * lens ("like a selfie call"). That was the wrong mental model: the kid's
 * stock Camera2Capturer sends RAW un-mirrored frames for BOTH lenses
 * (WebRTC never mirrors on the wire — the selfie preview is a LOCAL
 * renderer convention), so mirroring the front lens flipped the owner's
 * whole scene left-right. Field report (2026-11-21): "realtime shoho shob
 * jaygay dan bam ulta — dan ke bam dekhay bam ke dan".
 *
 * The invariant: [mirrorFor] returns false for EVERY lens — the owner sees
 * the TRUE photo-like frame, the same orientation as the un-mirrored HD
 * photos the same cameras already produce. If a future change wants a
 * mirror back, it must change this policy (and its test) deliberately —
 * never a renderer call site.
 * =============================================================================
 */
object LiveViewMirrorPolicy {
    /** The renderer mirror for a live camera session — always the true
     *  (un-flipped) frame, whatever [cameraSide] the kid streams. */
    fun mirrorFor(cameraSide: String): Boolean = false
}
