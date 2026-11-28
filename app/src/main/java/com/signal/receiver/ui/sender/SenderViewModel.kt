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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL

import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.realtime.RtAudioRoute
import com.signal.receiver.util.AmbientAudio
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.LiveStream
import com.signal.receiver.util.Presence

/**
 * v1.19.4: how long the LINK ACCOUNT card follows the sent signal's fate
 * (kid polls within ~45-55 s when its app is alive; the foreground-guarded
 * apply of v1.19.4 can legitimately take a couple of minutes on a slow
 * link). Poll cadence for the watcher itself.
 */
private const val LINK_WATCH_MS = 4 * 60_000L
private const val LINK_POLL_MS = 6_000L

/** v1.23.33 (audit L-16): the previously-inline magic delays, named.
 *  60 s = "still waiting" hint cadence for every report-style card
 *  (usage/calls/notif/files + the device-list refresh poll); 20 s = the
 *  live command stall hint. (The 25 s slow-send status probe moved with
 *  the tracking controller — SenderTrackingController.kt, audit H-21
 *  phase 2. The 30 s second-photo grace timer and the 45/90 s capture
 *  ceilings moved with the capture controller — SenderCaptureController.kt,
 *  audit H-21 phase 3.) */
private const val REPORT_HINT_MS = 60_000L
private const val DEVICE_REFRESH_MS = 60_000L
private const val LIVE_STALL_HINT_MS = 20_000L

// v1.23.33 (audit H-21 phase 1): the live-PCM ceiling consts moved WITH
// the playback engine to SenderLiveAudioEngine.kt (they were file-private
// here; the engine owns them now).

/**
 * v1.22.7 (audit H10 part 3): the thirteen UI-state data classes that
 *  used to sit here moved VERBATIM to SenderUiModels.kt (same package —
 *  no reference changes); the pure helpers moved to SenderVmDecoders.kt
 *  and SenderVmParsers.kt. What remains is the stateful orchestration.
 *  v1.23.33 (audit H-21): the feature areas are leaving as controllers —
 *  the live-audio engine (phase 1), tracking + the file manager (phase 2),
 *  capture / reports / call-rec / realtime (phase 3) — leaving this class
 *  the device list + link machinery, the alarm/message send path, the LIVE
 *  broadcast plumbing, the security powers and the shared observeStatus
 *  machinery, delegating to the controllers through a byte-identical
 *  public API.
 */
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

    // v1.23.32 (audit H-17): the live-audio chunk counter. It used to live in
    // LiveStreamUiState — every played chunk copied the whole SenderUiState
    // and recomposed the ENTIRE SenderScreen at the chunk cadence. It now
    // rides its own flow, exactly like the v1.22.3 frame fix (liveFrame).
    private val _liveAudioChunks = MutableStateFlow(0)
    val liveAudioChunks: StateFlow<Int> = _liveAudioChunks

    /** v1.22.3 (audit H10): drop the current realtime frame (session
     *  end/reset — the preview must not keep painting a dead session). */
    private fun clearRtFrame() {
        _rtFrame.value = RtFramePayload()
    }

    /** v1.23.33 (audit H-21 phase 3): the realtime controller's frame
     *  pump — the same read-modify-write the old inline onFrame listener
     *  did. The flow itself stays here because the preview collects it as
     *  ViewModel state (same split as the played-chunks counter). */
    private fun pushRtFrame(jpeg: ByteArray) {
        _rtFrame.value = RtFramePayload(bytes = jpeg, seq = _rtFrame.value.seq + 1)
    }

    /** v1.19.14 (audit M2): true once the owner picks a target in the
     *  picker — after that the one-time auto-select in [applyDevices]
     *  must never touch the choice again. */
    private var userPickedTarget = false

    /** Round 2 fix (sendervm#1): monotonic generation of the in-flight
     *  device-list loads — see [loadDevices]. */
    private val devicesLoadGen = java.util.concurrent.atomic.AtomicLong(0)

    /** Round 2 fix (sendervm#1): when the last MANUAL refresh (picker
     *  expand / manage-dialog open) was accepted. */
    private var lastManualRefreshAtMs = 0L

init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.update { it.copy(
                targetDeviceId = s.deviceId,
                // v1.19.12: remembered so every device row can badge the
                // owner's OWN entry ("📱 this phone") — the anchor that makes
                // every OTHER entry identifiable at a glance.
                ownDeviceId = s.deviceId,
                loadingDevices = true,
            ) }
            loadDevices()
        }
        // Keep the device list + presence fresh while the Sender screen is
        // open (quiet — no "Loading..." flicker). Auto-cancelled with the VM.
        viewModelScope.launch {
            while (true) {
                delay(DEVICE_REFRESH_MS)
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
                _ui.update { it.copy(deviceLabels = labels) }
            }
        }
        viewModelScope.launch {
            app.settingsStore.rebindAcks.collect { acks ->
                _ui.update { it.copy(rebindAcks = acks) }
            }
        }

        // OWNER MEDIA VAULT: hydrate the locally saved LATEST audio /
        // screenshot into the UI so they survive app restarts. The cloud copy
        // of every payload is wiped right after it is received, so this
        // phone's files are the ONLY copy that exists.
        // v1.23.85 (the per-device photo vault round): photos NO LONGER
        // hydrate from the old global pair here — each kid device's photos
        // live in their own slots and hydrate from the target collect below
        // ("hydrateDevicePhotos"), which fires for the initial target and
        // every switch with the RIGHT device id (the old global read would
        // have painted the last capture of ANY phone under whatever device
        // the picker opened on).
        viewModelScope.launch(Dispatchers.IO) {
            val audio = OwnerMediaStore.readAudioBase64(app)
            val shot = OwnerMediaStore.readScreenshotBase64(app)
            if (audio != null || shot != null) {
                _ui.update { it.copy(
                    audioBase64 = audio ?: _ui.value.audioBase64,
                    screenshotBase64 = shot ?: _ui.value.screenshotBase64,
                ) }
            }
        }

        // v1.23.0 AUTOMATIC CALL RECORDER: hydrate the local vault, then run
        // ONE automatic receive pass — "owner er phone internet pele shob
        // receive kore cloud theke delete kore dey". Every pass saves what
        // the cloud holds, then wipes the cloud docs for exactly the
        // recordings that landed here; per-recording failures skip to the
        // next pass without blocking anything else.
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(
                callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
            ) }
            runCatching { com.signal.receiver.calls.rec.CallRecSync.syncOnce(app) }
                .onSuccess { res ->
                    _ui.update { it.copy(
                        callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
                        callRecCloudWaiting = res.waiting,
                    ) }
                }
        }
    }

    /** Fetch the device list and split it into active / stale. */
    private fun loadDevices(quiet: Boolean = false) {
        if (!quiet) _ui.update { it.copy(loadingDevices = true) }
        // Round 2 fix (sendervm#1): stamp each load with a generation and
        // DROP results of superseded ones. loadDevices has three concurrent
        // callers (init, the 60 s presence loop, refreshDevices) and the
        // 10 s getDevices window lets an OLDER load finish after a NEWER
        // one — its applyDevices then overwrote the fresher list with stale
        // presence data (last-write-wins by completion order).
        val gen = devicesLoadGen.incrementAndGet()
        viewModelScope.launch {
            val devsResult = kotlinx.coroutines.withTimeoutOrNull(10000L) { app.firestoreRepository.getDevices() }
            if (devicesLoadGen.get() != gen) return@launch // a newer load owns the list
            when {
                devsResult == null -> if (!quiet) _ui.update { it.copy(loadingDevices = false) }
                devsResult.isSuccess -> applyDevices(devsResult.getOrDefault(emptyList()))
                else -> if (!quiet) _ui.update { it.copy(loadingDevices = false) }
            }
        }
    }

    private fun applyDevices(devs: List<DeviceInfo>) {
        val now = System.currentTimeMillis()
        // v1.23.93 PERMISSION WATCHDOG: the LIVE half of the owner-side
        // alert scan — every device-list load/refresh passes through here,
        // so a permission flip stamped by a kid phone's heartbeat notifies
        // the owner the moment the app is open (the background half rides
        // the owner's own presence tick). Deduped inside, never throws.
        com.signal.receiver.permission.PermissionAlertNotifier
            .checkAndNotify(app, devs)
        val sorted = devs.sortedByDescending { it.lastSeen }
        // v1.23.77 (deep-audit D-1 atomicity): this used to be a plain
        // read-modify-write (`val next = _ui.value.copy(...)` … `_ui.value =
        // next`) — but live-chunk / file-chunk consumers also _ui.update this
        // state from IO threads, so a write landing in the copy→assign window
        // was silently reverted. The atomic _ui.update { cur -> … } form every
        // other writer in this file already uses closes the window.
        _ui.update { cur ->
            val next = cur.copy(
                devices = sorted,
                activeDevices = sorted.filter { now - it.lastSeen < Presence.DEVICE_STALE_MS },
                staleDevices = sorted.filter { now - it.lastSeen >= Presence.DEVICE_STALE_MS },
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
                    return@update next.copy(targetDeviceId = others.first().deviceId)
                }
            }
            next
        }
    }

    /** The currently selected OTHER phone (null = own phone / none).
     *
     *  v1.23.73 (audit UI-01): the v1.23.57 U-2 guard from PowerViewModel,
     *  ported to THIS screen's destructive commands. PowerViewModel routed
     *  its five power actions through selectedDevice() — but the MONITOR
     *  tab's WIPE / LOCK / SET PIN dialogs and the camera-block toggle go
     *  through SenderViewModel, which only checked for a BLANK target: a
     *  fresh install defaults the picker to the owner's OWN phone, and with
     *  two or more other devices the default STAYS the own phone — so a
     *  typed RESET the owner believed targeted the other phone could
     *  factory-reset the owner's own phone (device admin active on a phone
     *  that previously ran the kid flavor). */
    private fun guardOwnPhoneTarget(): Boolean {
        val t = ui.value.targetDeviceId
        val own = ui.value.ownDeviceId
        if (t.isNotBlank() && own.isNotBlank() && t == own) {
            _ui.update { it.copy(
                isError = true,
                resultText = "That command targets THIS phone — pick the other phone first.",
            ) }
            return true
        }
        return false
    }

    fun refreshDevices() {
        // Round 2 fix (sendervm#1): 5 s acceptance window. The picker fires
        // refreshDevices on EVERY expand and the manage dialog on every
        // open — rapid open/close taps used to stack one full getDevices
        // Firestore read per tap with nothing to dedupe them; the 60 s
        // presence loop keeps the list fresh regardless, so a fresh manual
        // load is only owed when the last one is older than this.
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastManualRefreshAtMs < 5_000L) return
        lastManualRefreshAtMs = now
        loadDevices()
    }

    /** Remove one device doc. Self-healing: if the app is still installed on
     *  that phone, its heartbeat re-creates the doc within ~15 min. */
    fun deleteDevice(deviceId: String) {
        viewModelScope.launch {
            app.firestoreRepository.deleteDevice(deviceId)
            if (_ui.value.targetDeviceId == deviceId) {
                _ui.update { it.copy(targetDeviceId = "") }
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
            _ui.update { it.copy(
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
            ) }
        }
    }

    /**
     * v1.19.12 IDENTIFY RING — the definitive answer to "which entry is
     * which phone?". Sends a plain ALARM to the given device, lets it ring
     * for [Presence.IDENTIFY_RING_MS], then auto-sends STOP. Deliberately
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
            _ui.update { it.copy(
                isError = true,
                resultText = "No internet connection — the identify ring cannot be sent.",
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(
                identifyBusyFor = deviceId,
                isError = false,
                resultText = "Identify ring sent — that phone will ring loudly for " +
                    "${Presence.IDENTIFY_RING_MS / 1000} seconds, then stop by itself. " +
                    "Whichever phone just rang is THIS entry.",
            ) }
            var ringId: String? = null
            val ring = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Identify",
                    message = "Identification ring from the owner's phone (auto-stops)",
                    type = SignalType.alarm,
                    targetDeviceId = deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            ring.onSuccess { ringId = it }
            if (ring.isFailure) {
                _ui.update { it.copy(
                    identifyBusyFor = null,
                    isError = true,
                    resultText = "Identify ring could not be sent: ${ring.exceptionOrNull()?.message ?: "unknown error"}",
                ) }
                return@launch
            }
            // Let it ring…
            kotlinx.coroutines.delay(Presence.IDENTIFY_RING_MS)
            // v1.22.14: cancel-before-pickup — a phone that has not picked
            // the ring up yet (frozen process, delayed FCM) must never ring
            // it LATE and orphaned past the 6 s promise. Mark the still-
            // undelivered ring doc stopped; the kid-side v1.22.14 alarm
            // guard then skips it when the delayed push finally lands.
            if (ringId != null) markUnpickedAlarmStopped(ringId!!)
            // …then stop it. Two attempts (network blips are the only failure
            // mode here); a failed stop is honestly reported — the target
            // phone's own STOP action (kid notification / alarm screen) still
            // works as the manual fallback.
            // v1.22.27 (scope): the message MUST keep containing "alarm" —
            // the kid's v1.22.27 stop handler scopes by keyword, so this
            // auto-stop silences ONLY the ring and never a concurrently
            // running LIVE broadcast / realtime session / file download.
            var stopped = false
            for (attempt in 0..1) {
                if (stopped) break
                stopped = runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Stop",
                            message = "Identification ring finished — stopping the alarm",
                            type = SignalType.stop,
                            targetDeviceId = deviceId,
                        )
                    }?.isSuccess
                }.getOrNull() == true
                if (!stopped && attempt == 0) kotlinx.coroutines.delay(3_000L)
            }
            _ui.update { it.copy(
                identifyBusyFor = null,
                isError = !stopped,
                resultText = if (stopped)
                    "Identify ring finished (auto-stopped after ${Presence.IDENTIFY_RING_MS / 1000} s). " +
                        "The phone that just rang is the entry you selected."
                else
                    "The ring was sent, but the auto-stop may have failed — if that phone " +
                        "is still ringing, stop it from its own screen (STOP button).",
            ) }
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
            _ui.update { it.copy(
                linkMessage = "That phone is not linkable yet — update its app " +
                    "to v1.19.0+ and wait for its next heartbeat (~15 min).",
                linkError = true,
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(linkBusy = true, linkMessage = null, linkError = false) }
            // 1. Local password verification — NEVER send a wrong password.
            val verified = app.authGate.verifyPassword(password)
            if (verified.isFailure) {
                _ui.update { it.copy(
                    linkBusy = false,
                    linkMessage = "Wrong password — nothing was sent. (" +
                        (verified.exceptionOrNull()?.message ?: "check and try again") + ")",
                    linkError = true,
                ) }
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
                _ui.update { it.copy(
                    linkBusy = false,
                    linkMessage = "This phone has no account email on file — " +
                        "sign in again on the Account screen first.",
                    linkError = true,
                ) }
                return@launch
            }
            // 3. Send the RSA-encrypted credentials to the target device.
            val result = app.firestoreRepository
                .sendAccountLinkSignal(device.deviceId, publicKey, email, password)
            // v1.23.77 (deep-audit D-1 atomicity): plain `_ui.value =
            // _ui.value.copy(...)` read-modify-write — a concurrent _ui.update
            // (IO-thread consumers) in the copy→assign window was silently
            // reverted. Atomic form, like every other writer in this file.
            _ui.update { cur ->
                if (result.isSuccess) {
                    cur.copy(
                        linkBusy = true, // stays busy until the watcher below resolves
                        linkMessage = "Account sent to '${device.deviceName}'. Waiting for " +
                            "that phone to pick it up…",
                        linkError = false,
                    )
                } else {
                    cur.copy(
                        linkBusy = false,
                        linkMessage = "Could not send: " +
                            (result.exceptionOrNull()?.message ?: "network error"),
                        linkError = true,
                    )
                }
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
            // v1.23.77 (deep-audit D-1 atomicity): same read-modify-write
            // hazard as linkAccount above — this verdict lands minutes after
            // the send, so it must merge onto whatever state is CURRENT
            // (atomic _ui.update), not onto a stale pre-poll snapshot.
            _ui.update { cur -> when (oc) {
                "linked", "consumed" -> cur.copy(
                    linkBusy = false,
                    linkMessage = "Linked — '${device.deviceName}' signed in and is " +
                        "now on the account.",
                    linkError = false,
                )
                null -> cur.copy(
                    linkBusy = false,
                    linkMessage = "No response from '${device.deviceName}' yet — its app " +
                        "has not picked up the link. Open the app once on that phone " +
                        "(keep it open ~1 min) and this message will update, or wait for " +
                        "its next automatic wake (~15 min). If that phone was just " +
                        "reinstalled or factory-reset, its OLD entry can hold the link " +
                        "slot for ~30 min after it went offline — tap Remove on it in " +
                        "Manage devices, open its app once, then send again to clear " +
                        "the slot instantly.",
                    linkError = false,
                )
                else -> {
                    val reason = oc.substringAfter(':')
                    // v1.22.6: the kid phone now reports its REAL failure code
                    // back through the Worker (/api/pair/report), so translate
                    // the machine codes into what the owner should DO about
                    // it. link_serve_limit / account_link_failed remain from
                    // the worker-retirement + paired-kid paths.
                    val hint = when (reason) {
                        "link_serve_limit" ->
                            "That phone received the link several times but could not " +
                                "finish applying it — its app is being killed in the " +
                                "background. Update it to v1.19.4+ and send again."
                        "link_decrypt_failed" ->
                            "That phone could not open the credentials — its key " +
                                "changed (reinstall / data clear). It re-registered its " +
                                "fresh key automatically: wait ~1 min, then send again."
                        "link_signin_failed" ->
                            "That phone received the credentials but the account " +
                                "sign-in was rejected — check the account email and " +
                                "password, then send again."
                        "link_signin_rate_limited" ->
                            "Firebase is rate-limiting sign-ins from that phone — " +
                                "wait a few minutes, then send again."
                        "link_signin_terminal" ->
                            "Firebase rejected the sign-in for this account (wrong " +
                                "password, or the email/password provider is disabled " +
                                "in the Firebase console) — verify the account, then " +
                                "send again."
                        "link_apply_crash" ->
                            "That phone crashed while applying the link — update its " +
                                "app to the latest version, open it once, then send " +
                                "again."
                        else ->
                            "That phone tried to apply the link but failed ($reason). " +
                                "Update it to v1.19.4+ and send again."
                    }
                    cur.copy(
                        linkBusy = false,
                        linkMessage = hint,
                        linkError = true,
                    )
                }
            } }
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
        _ui.update { it.copy(linkMessage = null, linkBusy = false) }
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
            _ui.update { it.copy(connection = ConnectionUiState(checking = true)) }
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
            // v1.23.61 (audit idea 2): the target's CHANNEL TELEMETRY — the
            // heartbeat reports how many direct-channel stalls / bridge
            // rescues that phone's process lived through (btel on its
            // device doc). lastSeen alone cannot tell a healthy phone from
            // one living on the rescue lane: the bridge KEEPS lastSeen
            // fresh, which is exactly why the 2026-11-13 "deeply asleep"
            // lie was invisible. Direct doc read first; the read-bridge is
            // the fallback when THIS phone's channel is the stalled one
            // (RT-F) — the same direct-then-bridge shape every lane uses.
            val deviceDoc = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    app.firestoreRepository.peekDeviceStatus(_ui.value.targetDeviceId)
                } ?: com.signal.receiver.firebase.ReadBridgeClient
                    .getDevice(app, _ui.value.targetDeviceId)
            }.getOrNull()
            val btel = com.signal.receiver.util.BridgeTelemetry
                .parse(deviceDoc?.get("btel") as? String)
            val channelDegraded = btel?.recentStall(System.currentTimeMillis())
            // v1.23.68 (the 2026-11-17 field loop): the RECEIVER'S APP
            // VERSION rides the connection card. The 13:42 field report —
            // "Signal sent. Waiting for photos…" at 83 s with the channel
            // line showing bridge rescues — was indistinguishable from a
            // stale kid build (pre-v1.23.65: no photo fast lane, no
            // restart-safe stamp; the old 2 x 45 s direct ladder alone
            // reproduces exactly an 83 s+ first photo) because NOTHING on
            // the card said which build the kid runs. The device doc
            // already carries appVersion (the heartbeat refreshes it); the
            // picker's VersionLine has shown it since v1.16.1 — now the
            // CHECK card says it too, next to the channel line it belongs
            // with, so "slow captures" self-diagnoses as "old build on
            // that phone" in one screenshot.
            val theirVer = deviceDoc?.get("appVersion") as? String
            val theirsSem = versionSemver(theirVer)
            val mineSem = versionSemver(Constants.APP_VERSION)
            val versionLine = when {
                theirVer == null ->
                    "Receiver app version not reported yet (old build or first heartbeat pending) — update that phone"
                theirsSem == null || mineSem == null -> null
                semverLess(theirsSem, mineSem) ->
                    "Receiver app v$theirVer is OLDER than yours (v${Constants.APP_VERSION}) — " +
                        "UPDATE that phone: captures stay slow on pre-v1.23.65 builds " +
                        "(no photo fast lane / restart-safe stamp there)"
                semverLess(mineSem, theirsSem) ->
                    "Receiver app v$theirVer is NEWER than yours (v${Constants.APP_VERSION}) — update YOUR phone"
                else -> "Receiver app v$theirVer — up to date ✓"
            }
            val channelNote = buildList {
                btel?.let { b ->
                    val minsAgo = if (b.lastStallAtMs <= 0L) null
                    else (System.currentTimeMillis() - b.lastStallAtMs) / 60_000L
                    add(
                        "Receiver's cloud link: ${if (channelDegraded == true) "WEAK" else "ok"} — " +
                            "${b.stalls} stall(s), ${b.bridgeWrites} bridge rescue(s), " +
                            "${b.kicks} channel restart(s)" +
                            (if (b.lastStallAtMs > 0L && minsAgo != null) {
                                ", last stall " + (if (minsAgo < 1) "just now" else "$minsAgo min ago")
                            } else "") +
                            (if (channelDegraded == true) {
                                " — it is running on the HTTPS backup lane; captures still " +
                                    "arrive, and from v1.23.64 they arrive FAST on this lane " +
                                    "(15 s command poll + quick upload) once that phone updates."
                            } else "")
                    )
                }
                versionLine?.let { add(it) }
            }.joinToString("\n").ifEmpty { null }
            _ui.update { it.copy(
                connection = ConnectionUiState(
                    checking = false,
                    internet = internet,
                    firebase = firebase,
                    backend = backend,
                    receiverLastSeenMin = receiverMin,
                    channelDegraded = channelDegraded,
                    channelNote = channelNote,
                )
            ) }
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

    fun setTitle(v: String) { _ui.update { it.copy(title = v) } }
    fun setMessage(v: String) { _ui.update { it.copy(message = v) } }
    fun setType(v: SignalType) { _ui.update { it.copy(type = v) } }
    fun setTargetDeviceId(v: String) {
        // v1.19.14 (audit M2): any manual pick locks the target — the
        // one-time auto-select in applyDevices() only ever replaces the
        // untouched own-phone default, never the owner's explicit choice.
        userPickedTarget = true
        // v1.23.57 (full audit S-1): a REAL switch mid-tracking must stop
        // the old phone's session and drop its listener — before this, the
        // F-10 field clear below was instantly refilled by the still-live
        // getDeviceLocation(oldTarget) collector, so the map showed the OLD
        // phone's live GPS presented as the NEWLY picked phone's position.
        // v1.23.76 (audit UI-02): the same discipline for the capture,
        // reports and file-manager lanes — their still-attached observers
        // used to refill the cleared slices below with the OLD phone's
        // photos/reports/listings (presented under the NEW selection), and
        // their wake/nudge loops kept pushing to whatever phone was picked
        // NOW. Retire them all on a real switch; the owner re-taps what
        // they want from the new target.
        if (_ui.value.targetDeviceId != v) {
            tracking.handleTargetSwitch(v)
            capture.handleTargetSwitch()
            reports.handleTargetSwitch()
            fileManager.handleTargetSwitch()
        }
        _ui.update { cur ->
            if (cur.targetDeviceId == v) {
                cur
            } else {
                // v1.23.46 (full-project audit F-10): a target switch used to
                // keep EVERY per-device slice of the PREVIOUS phone on
                // screen — its snapshot/screenshot/audio results, calls/SMS/
                // notifications/usage lists, file browser path + peek +
                // download state, the tracking pin, and the stale result
                // line all read as if they belonged to the newly picked
                // phone. Clear them all on a real switch; the owner re-taps
                // what they want from the new target. (The call-recording
                // card already filters by targetDeviceId on its own.)
                // v1.23.76 (audit UI-02): the requesting/busy flags ride
                // along — the controllers' gates above were just cancelled,
                // so leaving them true kept the buttons disabled on
                // "REQUESTING…"/"TAKING PHOTOS…" for up to the 10-minute
                // give-up that would never fire (its timer died with the
                // gate) — a stuck-looking UI on the NEW phone.
                cur.copy(
                    targetDeviceId = v,
                    resultText = "",
                    isError = false,
                    sending = false,
                    isTakingSnapshot = false,
                    isTakingScreenshot = false,
                    isRecordingAudio = false,
                    isRequestingUsage = false,
                    isRequestingCalls = false,
                    isRequestingNotif = false,
                    frontImageBase64 = null,
                    backImageBase64 = null,
                    frontPhotoMeta = null,
                    backPhotoMeta = null,
                    screenshotBase64 = null,
                    audioBase64 = null,
                    usageApps = emptyList(),
                    callEntries = emptyList(),
                    smsEntries = emptyList(),
                    notifEntries = emptyList(),
                    targetLat = null,
                    targetLng = null,
                    targetPlaceName = null,
                    targetLocationUpdatedAt = 0L,
                    files = FileBrowserUiState(),
                    fileDownload = FileDownloadUiState(),
                    filePeek = FilePeekUiState(),
                )
            }
        }
    }
    fun setAudioDurationSec(v: Int) {
        _ui.update { it.copy(
            audioDurationSec = v.coerceIn(AmbientAudio.AUDIO_DURATION_MIN_SEC, AmbientAudio.AUDIO_DURATION_MAX_SEC)
        ) }
    }

    fun send() {
        val current = _ui.value
        if (current.sending) return
        if (current.targetDeviceId.isBlank()) {
            _ui.update { it.copy(
                isError = true,
                resultText = "No target device ID. Open the app once to register.",
            ) }
            return
        }
        if (!Extensions.isOnline(app)) {
            _ui.update { it.copy(
                isError = true,
                resultText = "No internet connection.",
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "") }
            val sentType = _ui.value.type
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                title = _ui.value.title.ifBlank { "Signal" },
                message = _ui.value.message,
                type = sentType,
                targetDeviceId = _ui.value.targetDeviceId,
            )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess {
                // v1.22.14: remember ringing-type signals so STOP REMOTE
                // ALARM can cancel them before pickup on a frozen phone.
                if (sentType == SignalType.alarm || sentType == SignalType.both) {
                    if (sentAlarmSignalIds.size >= 8) sentAlarmSignalIds.removeFirst()
                    sentAlarmSignalIds.addLast(it)
                }
                _ui.update { it.copy(
                    sending = false,
                    isError = false,
                    // v1.10.0: plainer language — the owner should never have
                    // to guess what "sent" means. The pinned status bar at the
                    // bottom of the screen shows this text with a live timer.
                    resultText = "Signal sent — waiting for the other phone to pick it up…",
                    title = "",
                    message = "",
                ) }
                observeStatus(it, sentType)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false,
                    isError = true,
                    resultText = "Failed to send signal: ${t.message ?: "unknown error"}",
                ) }
            }
        }
    }

    /**
     * v1.22.14: the ALERT tab's red button — "STOP REMOTE ALARM".
     *
     * Sends a plain `stop` WITHOUT touching the shared Signal Type
     * selection. The old button did setType(stop) + send(): after pressing
     * it once the type row showed nothing selected, and a later "SEND
     * SIGNAL" re-sent STOP instead of the typed message (the audit's
     * type-leak footgun, most dangerous form).
     *
     * Also performs CANCEL-BEFORE-PICKUP for alarms: every alarm/both
     * signal still sitting undelivered (status=sent) gets its doc marked
     * stopped, so a frozen phone that delivers the ALARM push LATE (after
     * this stop, or even overtaking it) SKIPS the ring instead of playing
     * it orphaned — the kid-side guard added in v1.22.14 honors the mark.
     * Pressing STOP when the alarm already stopped stays a harmless no-op
     * on the phone (its alarm service starts, satisfies the Android
     * foreground contract for a fraction of a second, and exits).
     *
     * v1.22.27 (scope): the message below MUST keep containing "alarm" —
     * the kid's stop handler scopes by keyword, so this button silences
     * ONLY the siren and leaves a concurrently running LIVE broadcast /
     * realtime session / file download alone (it used to kill them too).
     */
    fun stopRemoteAlarm() {
        val current = _ui.value
        if (current.sending) return
        if (current.targetDeviceId.isBlank()) {
            _ui.update { it.copy(
                isError = true,
                resultText = "No target device ID. Open the app once to register.",
            ) }
            return
        }
        if (!Extensions.isOnline(app)) {
            _ui.update { it.copy(
                isError = true,
                resultText = "No internet connection.",
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "") }
            // Cancel every still-undelivered alarm this owner sent
            // (best-effort; already-delivered/failed docs keep their
            // honest status — read-first inside).
            val ids = sentAlarmSignalIds.toList()
            for (sid in ids) markUnpickedAlarmStopped(sid)
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Stop",
                    message = "Stopping the remote alarm",
                    type = SignalType.stop,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess {
                _ui.update { it.copy(
                    sending = false,
                    isError = false,
                    resultText = "Stop sent — waiting for the other phone…",
                ) }
                observeStatus(it, SignalType.stop)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false,
                    isError = true,
                    resultText = "Failed to send stop: ${t.message ?: "unknown error"}",
                ) }
            }
        }
    }

    /** v1.22.14: mark ONE still-undelivered alarm doc stopped (read-first —
     *  a doc already delivered/failed/expired keeps its honest status). An
     *  unreadable doc (offline) is still marked: Firestore queues the write
     *  and syncs it later, exactly what a frozen-phone cancel needs. */
    private suspend fun markUnpickedAlarmStopped(signalId: String) {
        runCatching {
            val st = app.firestoreRepository.readSignalStatus(signalId)
            if (st == null || st == SignalStatus.sent) {
                app.firestoreRepository.markSignalStopped(signalId)
            }
        }.onFailure {
            android.util.Log.w(
                "SenderViewModel",
                "alarm cancel-before-pickup write failed: ${it.message}"
            )
        }
    }
    // v1.23.33 (audit H-21 phase 3): the CAPTURE feature area — the
    // snapshot / screenshot / ambient-audio command trio, their observers
    // (progressive display, per-attempt gates + active-id re-tap
    // protection, the 45/90 s ceilings and the 30 s old-kid grace), the
    // sniff-before-save guards (M-11) and the enc3 key-retry decode (N4) —
    // now lives in SenderCaptureController.kt (the FOURTH controller out
    // of this class; phase 1 the live-audio engine, phase 2 tracking +
    // the file manager). Bodies are verbatim moves; the VM keeps the UI
    // slices (isTakingSnapshot / isTakingScreenshot / isRecordingAudio +
    // the base64 fields in SenderUiState) and the shared plumbing
    // (newGate / wipeCloudPayload / unlinkedTargetNote), handed over as
    // lambdas — the same shape as the file manager's.
    private val capture = SenderCaptureController(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
        newGate = { newGate() },
        wipeCloudPayload = { wipe -> wipeCloudPayload(wipe) },
        unlinkedTargetNote = { unlinkedTargetNote() },
    )

    // v1.23.51 (SNR-3): REOPEN RECOVERY for pending capture payloads —
    // the CallRecSync contract, extended to snapshots / screenshots /
    // ambient audio. A capture that landed while this screen was closed
    // used to sit unconsumed in Firestore until the next capture's privacy
    // sweep deleted it ("functionally lost" though the kid did its job).
    // Every time the target changes (restore at init, or the owner picks
    // another phone — F-10 clears that phone's stale media slots first),
    // one bounded pass looks up that device's newest unconsumed payload
    // docs, decodes + saves them (checked-save-before-wipe) and clears
    // the cloud fields. The controller dedupes per device per screen life.
    //
    // This init block sits DELIBERATELY after [capture]: viewModelScope
    // rides Dispatchers.Main.immediate, so a launch in the FIRST init
    // block would run its collect body inline — before `capture`'s
    // initializer ever executed.
    init {
        viewModelScope.launch {
            ui.map { it.targetDeviceId }.distinctUntilChanged().collect { deviceId ->
                if (deviceId.isNotBlank()) {
                    // v1.23.85: the per-device photo vault — put the newly
                    // picked phone's OWN saved photos on screen first, then
                    // the pending-recovery pass overlays anything still
                    // unconsumed in the cloud (the recovery's saves land in
                    // the same per-device slots and its UI write is the
                    // fresher verdict when both have something).
                    capture.hydrateDevicePhotos(deviceId)
                    capture.recoverPendingCaptureResults(deviceId)
                }
            }
        }
    }

    /** Record ambient audio on the target phone (v1.22.13 guarded path). */
    fun startAudioRecording() = capture.startAudioRecording()

    /** Stealth front + back photo pair on the target phone. */
    fun startCameraSnapshot() = capture.startCameraSnapshot()

    /** Remote screenshot via the kid's accessibility service. */
    fun startScreenshot() = capture.startScreenshot()
    
    /** v1.22.13 (full-project audit): observer gates were detached root
     *  `Job()`s — `viewModelScope.launch(gate)` REPLACES the scope's Job as
     *  the coroutine's parent, so cancelling viewModelScope on VM clear did
     *  NOT cancel them: Firestore listeners + their ceiling timers (up to
     *  90 s snapshots, 10 min reports, 20 min downloads) outlived the dead
     *  ViewModel, retained it, and kept writing to a UI nobody saw. A gate
     *  that is a CHILD of the viewModelScope job keeps both properties the
     *  design needs: gate.cancel() still retires one attempt instantly
     *  (re-tap), and viewModelScope.cancel() (VM clear) now tears down every
     *  observer through the parent-child chain. */
    private fun newGate(): Job = Job(viewModelScope.coroutineContext[Job])

    // v1.23.33 (audit H-21 phase 3): observeSnapshotResult — the snapshot
    // result observer (progressive dual-lens display, the photoSetComplete
    // marker, the 30 s grace for old kids, the 90 s ceiling) — moved with
    // the capture controller (SenderCaptureController.kt).

    /** v1.17.4: reason-mapped photo failure text — the photo path was the
     *  last capture feature still showing one generic guess ("check its
     *  camera permission / Display over other apps") for EVERY failure,
     *  including "camera busy" which the kid has reported precisely since
     *  v1.3.x. Mirrors screenshotFailureText()/audioFailureText(). */
    /** v1.22.5: photoFailureText moved to SenderVmParsers.kt (pure when-map). */

    // v1.23.33 (audit H-21 phase 3): startScreenshot moved with the
    // capture controller (SenderCaptureController.kt) — delegate above.

    // v1.23.33 (audit H-21 phase 3): observeScreenshotResult
    // (gate-per-attempt + the 45 s ceiling) moved with the capture
    // controller (SenderCaptureController.kt).

    /** v1.6.1: human-readable text for each machine-readable reason the
     *  receiver can write for a failed screenshot — this replaces the old
     *  single "enable Accessibility" message that showed for EVERY failure. */
    /** v1.22.5: screenshotFailureText moved to SenderVmParsers.kt (pure when-map). */

    /** v1.22.5: audioFailureText moved to SenderVmParsers.kt (pure when-map). */

    // v1.23.33 (audit H-21 phase 3): observeAudioResult (the
    // duration-scaled hard ceiling) moved with the capture controller
    // (SenderCaptureController.kt).

    /** Fire-and-forget cloud wipe after a payload was received + saved
     *  locally. Best-effort with a timeout — a failed wipe (e.g. the phone
     *  went offline right then) is retried implicitly: the next capture of
     *  the same kind clears old docs via clearPreviousAudio / fresh doc. */
    private fun wipeCloudPayload(wipe: suspend () -> Result<Unit>) {
        viewModelScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(8000L) { runCatching { wipe() } }
        }
    }

    // v1.23.33 (audit H-21 phase 3): plausibleImageBytes /
    // plausibleAudioBytes (the M-11 sniff-before-save guards) and
    // decodePayloadWithKeyRetry (the N4 enc3 key-ring refresh + retry)
    // moved with the capture controller (SenderCaptureController.kt).

    // v1.23.33 (audit H-21 phase 3): the capture attempt owners
    // (activeSnapshot / activeScreenshot / activeAudio signal ids + their
    // gates) moved with the capture controller — the re-tap protection is
    // entirely the controller's internal state now.

    /** v1.22.5: toPlainBase64 moved to SenderVmParsers.kt (pure Base64 helper). */

    // v1.23.33 (audit H-21 phase 2): the GPS tracking feature area (the
    // START/STOP command pair, the location listener, the v1.22.3
    // no-orphan device bookkeeping and the v1.22.16 stuck-at-sent probe)
    // now lives in SenderTrackingController.kt — the SECOND controller out
    // of this class (phase 1 was the live audio engine). The VM keeps the
    // tracking/map UI state (trackingActive / targetLat / targetLng /
    // targetLocationUpdatedAt in SenderUiState) and the shared generic
    // observeStatus machinery the probe still reads through its lambda.
    private val tracking = SenderTrackingController(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
        observeStatus = { id, type -> observeStatus(id, type) },
        observedProbe = { observedSignalId to observedStatus },
    )

    /** Start GPS tracking on the target phone (v1.22.13 direct-send path). */
    fun startTracking() = tracking.startTracking()

    /** Stop the active tracking session on ITS device (v1.22.3 guarantee). */
    fun stopTracking() = tracking.stopTracking()

    /** v1.22.14: recent alarm/both signal ids (bounded ring buffer) — the
     *  STOP REMOTE ALARM button and the identify-ring's auto-stop mark the
     *  still-undelivered ones stopped so a late-delivered alarm is skipped
     *  on the kid (cancel-before-pickup, the same pattern the LIVE paths
     *  have had since v1.11.0). */
    private val sentAlarmSignalIds = ArrayDeque<String>(8)

    /** v1.22.14: signal types whose "delivered" is TERMINAL — nothing ever
     *  writes that signal doc again afterwards. Used by observeStatus to
     *  retire its Firestore listener instead of accumulating one per sent
     *  signal for the rest of the session. */
    private val deliveredTerminalTypes = setOf(
        SignalType.stop, SignalType.alarm, SignalType.both,
        SignalType.message, SignalType.location_start, SignalType.location_stop,
    )

    /** v1.22.16: the signal observeStatus is CURRENTLY watching + its last
     *  seen status. The location "stuck at Sent" watchdog (now inside the
     *  tracking controller, reached through its observedProbe lambda) reads
     *  these to know whether its own signal was picked up while it was
     *  counting — without them it would have to parse resultText strings.
     *  Written only by observeStatus's collector (single coroutine), read
     *  by the watchdog after its delay — the fields are @Volatile for the
     *  cross-coroutine visibility; a stale read costs one unnecessary
     *  probe at worst. */
    @Volatile private var observedSignalId: String? = null
    @Volatile private var observedStatus: com.signal.receiver.model.SignalStatus? = null

    // ------------------------------------------------------------ LIVE broadcast

    /** One chunk collector per wake-retry signal — all feed the same UI.
     *  v1.23.75 (audit SND-05): CONCURRENT — cancelLiveJobs() runs from
     *  ANY thread (the decode-failure path hops it onto Dispatchers.Default
     *  at handleLiveChunk; onCleared is Main) while the wake loop appends
     *  here from Main — a plain ArrayList's forEach raced the add and
     *  crashed STOP LIVE with a ConcurrentModificationException. Tiny list,
     *  iteration is a snapshot, add is atomic: CopyOnWriteArrayList (the
     *  same cure liveSeenDocs got in v1.23.12 / audit H1). */
    private val liveCollectors: MutableList<Job> =
        java.util.concurrent.CopyOnWriteArrayList()
    /** One status watcher per wake-retry signal.
     *  v1.23.75 (audit SND-05): same concurrent cure — cleared from
     *  Default, appended from Main. */
    private val liveWatchers: MutableList<Job> =
        java.util.concurrent.CopyOnWriteArrayList()
    /** v1.13.0 COLD-WAKE: the wake loop itself (sends the retry signals). */
    private var liveWakeJob: Job? = null

    /** v1.23.57 (full audit S-4): the device THIS live session started on.
     *  The wake-retry loop, STOP LIVE and the onCleared orphan stop used to
     *  re-read the PICKER every time — a mid-session target switch sent the
     *  stop to a phone that never streamed, leaving the real one's mic hot
     *  to its 10-minute cap (the same class the tracking controller fixed
     *  with trackingDeviceId in v1.22.3). */
    private var liveDeviceId: String? = null
    /** Every signal id sent for the current live session (for the end-of-
     *  session chunk sweep + cancel-before-pickup on STOP).
     *  v1.23.75 (audit SND-05): CONCURRENT — added from the wake loop
     *  (Main), filtered/cleared from the STOP path which can run on
     *  Default (see handleLiveChunk's hop); CopyOnWriteArrayList. */
    private val liveWakeIds: MutableList<String> =
        java.util.concurrent.CopyOnWriteArrayList()
    /** Signal ids the kid already picked up (delivered) — the others get
     *  status=stopped so their delayed pushes are skipped by the kid.
     *  v1.23.75 (audit SND-05): CONCURRENT set — added from the watcher
     *  coroutines, cleared from the STOP path. */
    private val livePickedUp: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Doc-key dedupe "{sid}:{seq}" — seq numbers restart per retry signal.
     *  v1.23.12 (audit H1): CONCURRENT set — it was a plain HashSet mutated
     *  from the Firestore snapshot-listener thread while the Main thread
     *  cleared it at end-of-stream (lost dedupe → double playback; a
     *  theoretical CME besides). */
    private val liveSeenDocs: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** v1.21.5 (audit N3): the live session's reorder buffers, by signal id —
     *  flushed at end-of-stream so a tail behind a lost chunk is neither
     *  lost playback nor a leaked chunk doc.
     *  v1.23.75 (audit SND-05): CONCURRENT map — the synchronized blocks
     *  below stay (they make the flush+clear composite atomic), but the
     *  map itself is a ConcurrentHashMap so no iteration of it can ever
     *  CME against a collector-thread put, re-entrant or not. */
    private val liveReorderers: MutableMap<String, ChunkReorderer> =
        java.util.concurrent.ConcurrentHashMap()

    /** v1.19.10: idle-finish watchdog — restarted on every chunk doc that
     *  lands; when it fires, data was flowing and has gone silent → the
     *  stream finished (max length) or the phone went offline. */
    @Volatile private var liveIdleJob: Job? = null

    // v1.23.33 (audit H-21 phase 2): the ENTIRE v1.12.0 file-manager
    // feature area — remote browse, chunked download, photo/video/audio
    // peek, their per-request gates, the last-peeked bookkeeping and the
    // Downloads saver — now lives in SenderFileManager.kt (the THIRD
    // controller out of this class). The VM keeps only the UI slices
    // (files / fileDownload / filePeek in SenderUiState) and the shared
    // gate factory + privacy wipe helper, both handed over as lambdas.
    private val fileManager = SenderFileManager(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
        newGate = { newGate() },
        wipeCloudPayload = { wipe -> wipeCloudPayload(wipe) },
        reportHintMs = REPORT_HINT_MS,
    )

    // --- live audio playback (v1.6.0: gapless AudioTrack) ---
    // v1.5.x created a MediaPlayer per 5 s chunk: every chunk boundary had
    // a prepare() gap (audible silence) and the whole chunk had to arrive
    // first (~8-10 s behind live). Since v1.6.0 a single streaming
    // AudioTrack drains a byte-capped PCM queue — zero gap between chunks,
    // and 2 s chunks from the new receiver land ~3-4 s behind live.
    // v1.23.33 (audit H-21 phase 1): the whole playback engine (queue,
    // AudioTrack, burst pump, speaker routing) now lives in
    // SenderLiveAudioEngine.kt — the FIRST controller out of this class.
    // The VM keeps only the UI-visible state: the played-chunks counter
    // (its own StateFlow, H-17) and the phase/statusText lines the chunk
    // collector writes. Concurrency contract unchanged (M-10 monitor now
    // inside the engine).
    private val liveAudio = LiveAudioEngine(
        scope = viewModelScope,
        appContext = app,
        isSessionActive = { _ui.value.live.active },
        speakerOn = { _ui.value.speakerOn },
        onChunkPlayed = { _liveAudioChunks.update { it + 1 } },
        realtimeOwnsRoute = { realtime.hasClient },
    )

    // v1.23.33 (audit M-08): the queue drains at PLAYBACK rate (real time).
    // A hostile or buggy kid sending faster than that used to grow it
    // without bound — owner-side OOM. Queued PCM is now capped at ~60 s of
    // 8 kHz 16-bit mono; overflow drops the OLDEST audio (live monitoring
    // wants the RECENT end) and says so honestly on screen.
    // v1.23.33 (audit M-13): the cap/drop-oldest arithmetic now lives in the
    // unit-tested CappedPcmQueue (SenderVmDecoders.kt) — this lock-guarded
    // inline copy was the untested version.
    // v1.23.33 (audit M-10): live-session field mutations are now confined
    // behind one monitor (+ @Volatile for cross-thread readers). The IO
    // consumer (chunk arrival: pump start, idle re-arm, sample-rate parse)
    // and the Main thread (stop button / onCleared: cancels) used to
    // interleave freely — double-pumped AudioTracks and idle watchdogs that
    // nothing could ever cancel again.
    // v1.23.33 (audit H-21 phase 1): the pump/sampleRate/track/routeApplied
    // fields moved INTO LiveAudioEngine (its own monitor); the remaining
    // liveLock below still guards THIS class's live-session fields
    // (idle re-arm etc.).
    private val liveLock = Any()

    /**
     * v1.23.52 (realtime audit LV-11): endLiveStreamLocally defers the
     * engine stop ~2 s so the reorder-flush's queued tail (v1.21.5 N3:
     * "plays what it can") actually plays instead of being cleared
     * ~20 lines later. The epoch invalidates that pending stop the moment
     * a NEW session starts (startLiveStream) or another end runs — the
     * delayed stop of a dead session must never kill a live one.
     */
    private val liveStopEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * v1.23.52 (realtime audit LV-10): consecutive undecodable chunks this
     * session (decrypt failure or junk WAV). The old code returned early
     * on a bad chunk WITHOUT deleting its doc and WITHOUT any counter — a
     * hostile/buggy kid could keep a session green forever on garbage
     * (the idle watchdog re-arms on every landing chunk). Reset at every
     * start and every successful decode; 5 in a row ends the session with
     * an honest verdict.
     */
    private val liveDecodeFailures = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * v1.23.77 (deep-audit D-4): chunks this session that actually DECODED
     * (frame or playable audio) — unlike [liveSeenDocs], which is populated
     * the moment a chunk doc is SEEN, before decrypt/WAV decode. The old
     * delivered-no-data watchdog keyed on liveSeenDocs.isEmpty(), so a kid
     * that delivered 1-4 UNDECODABLE chunks and then went silent kept the
     * LIVE card on "starting the stream…" forever: the watchdog saw a
     * non-empty set, and the idle watchdog waits for phase=="live" which
     * undecodable chunks never produce. This counter is the honest signal:
     * zero after the 2-min window means nothing PLAYABLE ever arrived.
     * Reset beside [liveDecodeFailures] at every session start; incremented
     * ONLY on a successful decode (the `decoded` branch in handleLiveChunk).
     */
    private val liveDecodedChunks = java.util.concurrent.atomic.AtomicInteger(0)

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
        // v1.23.57 (full audit S-4): pin the session to the device it
        // starts on — every later stop/wake retry targets THIS phone even
        // if the picker moves.
        liveDeviceId = _ui.value.targetDeviceId

        liveWakeJob?.cancel()
        cancelLiveJobs()
        _liveAudioChunks.value = 0
        // v1.23.52 (realtime audits LV-4 + LV-11): a fresh session re-arms
        // the engine (clears the stop latch a previous endLiveStreamLocally
        // set) and invalidates any still-pending delayed stop from the
        // previous session.
        liveAudio.beginSession()
        liveStopEpoch.incrementAndGet()
        liveDecodeFailures.set(0)
        liveDecodedChunks.set(0)
        // v1.23.47 (full-project audit F-31): a fresh LIVE session starts
        // FRAME-LESS. The frame payload used to survive the previous
        // session — the new session's card showed the OLD stream's last
        // frame with a stale "Frames received" counter until the new kid
        // sent its first frame (on a slow cold-wake that is MINUTES of the
        // wrong picture). Same reset the unlock-replay screen does on its
        // own frame flow.
        _liveFrame.value = RtFramePayload()
        _ui.update { it.copy(
            sending = true, isError = false, resultText = "",
            live = LiveStreamUiState(active = true, kind = kind),
        ) }

        // v1.13.0 COLD-WAKE LOOP: on a deeply frozen kid phone the first
        // push can sit in the delivery queue for 2-6 MINUTES. Re-send a
        // fresh signal every 25 s while the phone has not picked ANY of
        // them up — whichever push penetrates wakes the process, and the
        // kid answers (chunks flow from whichever signal it picked up; a
        // later duplicate start replaces the stream and its collector
        // follows seamlessly). This is the user's manual "stop, tap again,
        // it works" workaround — automated.
        liveWakeJob = viewModelScope.launch {
            for (push in 1..FileTransfer.WAKE_RETRY_MAX_PUSHES) {
                if (!isActive) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.sendSignal(
                        title = if (push == 1) title else "$title (wake retry)",
                        message = title,
                        type = type,
                        targetDeviceId = liveDeviceId ?: _ui.value.targetDeviceId,
                    )
                }
                val sid = result?.getOrNull()
                if (sid == null) {
                    // Own network hiccup — try the next push soon (the loop
                    // budget keeps this from spinning forever).
                    if (push == FileTransfer.WAKE_RETRY_MAX_PUSHES) break
                    kotlinx.coroutines.delay(2_000L)
                    continue
                }
                liveWakeIds.add(sid)
                startLiveCollectorFor(sid, kind)
                startLiveWatcherFor(sid, kind)
                if (_ui.value.live.signalId.isBlank()) {
                    _ui.update { it.copy(sending = false) }
                }
                _ui.update { it.copy(
                    live = _ui.value.live.copy(
                        signalId = sid,
                        phase = "sent",
                        statusText = if (push == 1)
                            "Command sent — waiting for the phone to pick it up..." + unlinkedTargetNote()
                        else
                            "Still waking the phone — wake push $push/" +
                                "${FileTransfer.WAKE_RETRY_MAX_PUSHES} sent (a deeply " +
                                "sleeping phone can take a couple of minutes)…",
                    ),
                ) }
                if (push == FileTransfer.WAKE_RETRY_MAX_PUSHES) break
                kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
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
            kotlinx.coroutines.delay(FileTransfer.WAKE_RETRY_INTERVAL_MS)
            if (isActive && _ui.value.live.active) {
                val ph = _ui.value.live.phase
                if (ph == "" || ph == "sent" || ph == "stalled") {
                    _ui.update { it.copy(
                        sending = false,
                        live = _ui.value.live.copy(
                            statusText = "The phone did not pick up any of the " +
                                "${FileTransfer.WAKE_RETRY_MAX_PUSHES} wake commands — it is deeply " +
                                "frozen, offline, or was swiped away. If it wakes up late the " +
                                "stream can still start on its own; otherwise open the app " +
                                "once on that phone, tap STOP LIVE, and try again.",
                        ),
                    ) }
                    // v1.23.52 (realtime audit LV-8): the session used to stay
                    // live.active=true FOREVER after this honest give-up — the
                    // collectors stayed armed for a late thaw, but the owner
                    // could not start a NEW stream (startLiveStream's
                    // early-return) and the card sat half-alive indefinitely.
                    // One more grace minute for a late pickup, then the
                    // session closes terminally (STOP LIVE always worked too —
                    // this just removes the need to remember it).
                    kotlinx.coroutines.delay(60_000L)
                    if (isActive && _ui.value.live.active) {
                        val ph2 = _ui.value.live.phase
                        if (ph2 == "" || ph2 == "sent" || ph2 == "stalled") {
                            _ui.update { it.copy(
                                isError = true,
                                resultText = "LIVE session closed — the phone never picked " +
                                    "the command up. Open the app once on that phone (or tap " +
                                    "STOP LIVE there), then start the stream again.",
                            ) }
                            endLiveStreamLocally(false)
                        }
                    }
                }
            }
        }
    }

    /** Owner-tapped STOP LIVE: tell the receiver to stop, drop our listener. */
    fun stopLiveStream(keepResultText: Boolean = true) {
        if (!_ui.value.live.active) return
        // v1.23.57 (full audit S-4): capture BEFORE the async send below —
        // endLiveStreamLocally clears the field synchronously right after.
        val stopTarget = liveDeviceId ?: _ui.value.targetDeviceId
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
                    // v1.23.57 (full audit S-4): the device the session
                    // actually runs on, not the picker's current pick.
                    targetDeviceId = stopTarget,
                )
            }
        }
        endLiveStreamLocally(keepResultText)
    }

    private fun endLiveStreamLocally(keepResultText: Boolean) {
        liveWakeJob?.cancel()
        liveWakeJob = null
        liveDeviceId = null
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
        // v1.23.52 (realtime audit LV-11 — replacing the direct
        // liveAudio.stop()): the reorder-flush above queued its tail at
        // PLAYBACK rate; stopping ~20 lines later cleared the queue before
        // a second of it could play. The stop now runs after a short drain
        // grace — epoch-guarded so a new session (or a second end) cancels
        // it, and onCleared still stops directly (viewModelScope is dead by
        // then anyway).
        // v1.23.52 (LV-4): the engine's own stop latch (set inside stop())
        // is what blocks post-stop straggler pumps; the delay only widens
        // the honest tail's playback window.
        val stopEpoch = liveStopEpoch.incrementAndGet()
        viewModelScope.launch {
            kotlinx.coroutines.delay(2_000L)
            if (liveStopEpoch.get() == stopEpoch) liveAudio.stop()
        }
        // v1.19.10: `sending` MUST clear here. startLiveStream only clears
        // it after a SUCCESSFUL send — when every send failed on this
        // phone's own network (or the user STOPs mid-wake) it stayed true
        // forever: the LIVE buttons stayed greyed-out and the bottom status
        // bar kept its "waiting" classification (⏳ + a ticking timer) on
        // "Live broadcast ended." for HOURS (measured: 3164 s in the wild).
        _ui.update { it.copy(
            sending = false,
            live = LiveStreamUiState(),
            resultText = if (keepResultText) "Live broadcast ended." else _ui.value.resultText,
        ) }
    }

    /** Cancel every collector/watcher of the current live session. */
    private fun cancelLiveJobs() {
        synchronized(liveLock) {
            liveIdleJob?.cancel()
            liveIdleJob = null
        }
        liveCollectors.forEach { it.cancel() }
        liveCollectors.clear()
        liveWatchers.forEach { it.cancel() }
        liveWatchers.clear()
        liveWakeIds.clear()
        livePickedUp.clear()
        liveSeenDocs.clear()
    }

    private fun startLiveCollectorFor(signalId: String, kind: String) {
        // v1.23.12 (audit H1): the collector runs on IO — the consumer loop
        // below (decrypt + decode + state writes) must never touch Main.
        liveCollectors += viewModelScope.launch(Dispatchers.IO) {
            // v1.21.4 (audit M8): per-signal reorder buffer — chunks feed
            // through it so playback/rendering sees strictly seq-ordered
            // data regardless of parallel-upload completion order.
            val reorderer = ChunkReorderer()
            synchronized(liveReorderers) { liveReorderers[signalId] = reorderer }
            // v1.23.12 (audit H1): CHANNEL HOP — the LIVE chunk body used to
            // run INLINE on the Firestore snapshot-listener thread: AES
            // decrypt per chunk, WAV→PCM decode, UI state copies and the
            // delete write all rode the ONE thread that delivers EVERY
            // snapshot in the process. The FILE download path got this exact
            // fix in v1.22.3 (audit H8 — "one slow decrypt stalled every
            // other snapshot delivery; ANR territory"); LIVE never did.
            // Now the listener thread only dedupes + buffers, and a single
            // IO consumer owns the heavy body — strictly ordered per stream.
            val pipe = kotlinx.coroutines.channels.Channel<Triple<Int, String, String>>(
                kotlinx.coroutines.channels.Channel.UNLIMITED
            )
            val producer = launch {
                // v1.23.52 (realtime audit LV-7): the re-attach ladder the
                // file/status observers have had since F-17 — the LIVE chunk
                // listener's onError was `= { }` and a hard listener loss
                // (rules regression, credential loss) left the owner
                // listening to NOTHING while the 45 s idle watchdog blamed
                // "the phone stopped sending" — the phone was fine, OUR
                // listener was dead. Re-attach with the F-17 cadence; the
                // idle watchdog stays the honest session backstop.
                var listenerLosses = 0
                try {
                    while (true) {
                        app.firestoreRepository.observeLiveChunks(
                            signalId,
                            onChunk = { seq, chunkKind, data ->
                                // Dedupe by sid+seq — seq restarts on every retry signal.
                                if (!liveSeenDocs.add("$signalId:$seq")) return@observeLiveChunks
                                for (ordered in reorderer.offer(seq, chunkKind, data)) {
                                    pipe.trySend(ordered)
                                }
                            },
                            onError = { t ->
                                android.util.Log.w(
                                    "SenderViewModel",
                                    "live chunk listener lost: ${t.message}"
                                )
                            },
                        ).collect { /* events arrive via onChunk */ }
                        // Flow closed on its own — hard listener failure.
                        if (!isActive) break
                        listenerLosses++
                        _ui.update {
                            it.copy(live = it.live.copy(
                                statusText = "Live feed connection lost — " +
                                    "reconnecting (attempt $listenerLosses)…",
                            ))
                        }
                        delay(if (listenerLosses < 3) 5_000L else 30_000L)
                    }
                } finally {
                    pipe.close()
                }
            }
            for ((oseq, okind, odata) in pipe) {
                handleLiveChunk(signalId, oseq, okind, odata)
            }
            producer.cancel()
        }
    }

    /**
     * v1.21.4 (audit M8): the per-chunk body, extracted so the reorder
     * buffer can feed it strictly in seq order (the old body ran directly
     * on arrival order — see ChunkReorderer for why that garbled audio).
     */
    private fun handleLiveChunk(signalId: String, seq: Int, chunkKind: String, data: String) {
        // v1.23.12 (audit H1): STRAGGLER GUARD — a chunk decoded after the
        // session ended (the collector was cancelled but one chunk was
        // already inside the pipe) must not resurrect playback:
        // liveAudio.stop() already released the AudioTrack and cleared the
        // queue, and the engine's pump would have built a fresh track to play
        // one stale tail. Mirrors the idle-watchdog's st.active check.
        if (!_ui.value.live.active) return
        // v1.19.10 idle-finish watchdog: every landing chunk
        // pushes it back. Chunk cadence is 1.2-2 s, so 45 s of
        // total silence means the stream hit its max length or
        // the phone went offline — close the session as finished
        // instead of leaving a stale "streaming..." card forever.
        synchronized(liveLock) {
            liveIdleJob?.cancel()
            liveIdleJob = viewModelScope.launch {
            delay(LiveStream.LIVE_IDLE_FINISH_MS)
            val st = _ui.value.live
            if (st.active && st.phase == "live") {
                _ui.update { it.copy(
                    resultText = "Live broadcast finished — the " +
                        "phone stopped sending (max length reached " +
                        "or it went offline mid-stream).",
                ) }
                endLiveStreamLocally(false)
            }
            }
        }
        // Chunks are encrypted in the cloud (owner-only privacy)
        // — decode here, then hand PLAIN base64 to the existing
        // playback / frame-render paths.
        // v1.23.52 (realtime audit LV-10): a chunk that cannot be decoded
        // is CONSUMED (its doc deleted below either way — the listener
        // never re-emits it, leaving it was a 26 h orphan) and COUNTED —
        // five consecutive failures with no success between them end the
        // session honestly instead of a forever-green garbage feed.
        val plainBytes = PayloadCrypto.decodePayload(data)
        var decoded = false
        if (plainBytes != null) {
            if (chunkKind == "video" || chunkKind == "screen") {
            // v1.22.3 (audit H10): the frame payload AND its counter ride
            // their OWN StateFlow — the old per-frame SenderUiState copy
            // recomposed the whole screen at the stream cadence. The main
            // state keeps only the once-per-session facts (the copy below
            // is idempotent: after the first frame it produces an EQUAL
            // state and StateFlow suppresses the re-emission).
            // v1.23.33 (audit M-10): seq RMW made atomic (IO consumer vs
            // any Main-thread reset used to lose a frame's counter bump).
            _liveFrame.update {
                RtFramePayload(bytes = plainBytes, seq = it.seq + 1)
            }
            // v1.23.12 (audit H1): atomic update — this now runs on the IO
            // consumer thread while Main-thread writers (stop button,
            // end-of-stream) can interleave; the old read-modify-write could
            // silently drop their changes.
            _ui.update { it.copy(live = it.live.copy(phase = "live", statusText = "")) }
            decoded = true
        } else if (chunkKind == com.signal.receiver.live.LiveStreamService.KIND_AUDIO_AMR) {
            // v1.24.02 (the "Live audio microphone block" round): the kid's
            // MediaRecorder FALLBACK lane — an AMR-NB 3GP clip instead of the
            // WAV. Decode it to the same 8 kHz PCM WAV the WAV lane carries
            // and feed the unchanged engine; the status chip tells the owner
            // the compat lane is in use (near-live, few seconds behind).
            val wav = SenderAmrDecoder.decodeToWav(plainBytes, app.cacheDir)
            val overflowNote = wav?.let { liveAudio.offerWav(it) }
            if (overflowNote != null) {
                decoded = true
                _ui.update {
                    it.copy(live = it.live.copy(
                        phase = "live",
                        statusText = overflowNote.ifEmpty { "Live (compat recorder)" },
                    ))
                }
            }
        } else {
            // v1.23.33 (audit H-21 phase 1): decode + cap + pump is the
            // LiveAudioEngine's now. null = undecodable WAV — counted by
            // the LV-10 streak below (the chunk COUNT is bumped by the
            // engine when the chunk is PLAYED, not when merely received —
            // see _liveAudioChunks.)
            val overflowNote = liveAudio.offerWav(plainBytes)
            if (overflowNote != null) {
                decoded = true
                _ui.update {
                    it.copy(live = it.live.copy(phase = "live", statusText = overflowNote))
                }
            }
        }
        }
        // Consume server-side too (keeps Firestore storage clean). The doc
        // is consumed whether or not it decoded — the listener never
        // re-emits it (liveSeenDocs), so skipping the delete on a bad chunk
        // only left a 26 h orphan (LV-10).
        app.firestoreRepository.deleteLiveChunk(signalId, seq)
        // v1.23.52 (LV-10): the honest streak — 5 consecutive undecodable
        // chunks (decrypt failure or junk WAV) means this feed is garbage;
        // end the session honestly instead of re-arming the idle watchdog
        // forever on data nothing can play.
        if (decoded) {
            liveDecodeFailures.set(0)
            // v1.23.77 (deep-audit D-4): count ONLY real decodes — see
            // [liveDecodedChunks].
            liveDecodedChunks.incrementAndGet()
        } else if (liveDecodeFailures.incrementAndGet() >= 5) {
            _ui.update { it.copy(
                isError = true,
                resultText = "Live stream data could not be decoded — the app on that " +
                    "phone may be outdated or its data corrupted. Try again; if it " +
                    "repeats, update the app on that phone.",
            ) }
            // Hop OFF this thread: handleLiveChunk also runs from inside
            // endLiveStreamLocally's reorder-flush, and a re-entrant call
            // would iterate liveReorderers while this frame's caller is
            // still inside its own synchronized flush. v1.23.75 (SND-05):
            // the map is a ConcurrentHashMap now, so that iteration can no
            // longer CME — the hop stays as hygiene (never run a stream
            // teardown on the snapshot-delivery frame).
            viewModelScope.launch(Dispatchers.Default) { endLiveStreamLocally(false) }
        }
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
                delay(LIVE_STALL_HINT_MS)
                if (_ui.value.live.signalId == signalId && _ui.value.live.phase == "sent") {
                    _ui.update { it.copy(
                        live = _ui.value.live.copy(
                            phase = "stalled",
                            statusText = "The phone has not picked the command up yet — " +
                                "its power manager may delay delivery by a minute or two. " +
                                "Keep this screen open; this app keeps re-sending the " +
                                "wake-up automatically and the stream will start on its own.",
                        )
                    ) }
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
                                _ui.update { it.copy(
                                    live = _ui.value.live.copy(
                                        signalId = signalId,
                                        phase = "delivered",
                                        statusText = "Phone picked it up — starting the $kind stream...",
                                    )
                                ) }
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
                                    delay(LiveStream.LIVE_DELIVERED_NO_DATA_MS)
                                    val st = _ui.value.live
                                    // v1.23.77 (deep-audit D-4): fire not only
                                    // when NO chunk doc was seen, but also when
                                    // chunks arrived yet NONE decoded — an
                                    // undecodable trickle used to populate
                                    // liveSeenDocs, fail both this watchdog and
                                    // the idle one (which waits for
                                    // phase=="live"), and hang the card on
                                    // "starting the stream…" forever.
                                    if (st.active && st.phase == "delivered" &&
                                        (liveSeenDocs.isEmpty() ||
                                            liveDecodedChunks.get() == 0)
                                    ) {
                                        _ui.update { it.copy(
                                            isError = true,
                                            resultText = "The phone picked the " +
                                                "command up but no playable stream data " +
                                                "arrived within 2 minutes — the stream died " +
                                                "or is stuck on that phone (deep freeze, " +
                                                "undecodable chunks, or refused uploads). " +
                                                "The session was closed here; try again, and " +
                                                "if it repeats, update the app on that " +
                                                "phone.",
                                        ) }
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
                            _ui.update { it.copy(
                                isError = true,
                                resultText = "LIVE $kind failed on the phone: $reason",
                            ) }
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
    /** v1.22.5: friendlyLiveFailure moved to SenderVmParsers.kt (pure when-map). */

    /**
     * v1.14.0: SPEAKER / EARPIECE toggle for live sound sessions (REALTIME
     * audio/video-call/screen-cast + LIVE audio). Default: loud speaker.
     */
    fun setSpeakerMode(speakerOn: Boolean) {
        _ui.update { it.copy(speakerOn = speakerOn) }
        // v1.23.33 (audit H-21 phase 3): rtClient lives in the realtime
        // controller now — hasClient / setLoudspeaker read it at exactly
        // the moment the old inline code held the field.
        if (realtime.hasClient) {
            realtime.setLoudspeaker(speakerOn)
        } else if (liveAudio.hasTrack) {
            RtAudioRoute.apply(app, speakerOn)
        }
    }

    /**
     * v1.23.56: LOCAL playback mute for the realtime session — the owner's
     * CLARIFIED ask ("realtim video chola kalin jodi chai kono shobdo
     * dhunbo na shudhu dekhbo — tokhon jeno mute hoy"): watching the live
     * video with THIS phone's speaker silent. The session, the video and
     * the other phone's sending are untouched; the speaker/earpiece route
     * choice survives; a NEW session always starts audible again.
     */
    fun setRtAudioMuted(muted: Boolean) {
        _ui.update { cur -> cur.copy(rt = cur.rt.copy(muted = muted)) }
        realtime.setRtMuted(muted)
    }

    // =====================================================================
    // v1.7.0 REALTIME — direct phone-to-phone (WebRTC) sessions.
    // v1.23.33 (audit H-21 phase 3): the whole feature area — the CHECK
    // probe, the five stream kinds, FLIP CAMERA / WIDE VIEW, the cold-wake
    // retry loop, the session-doc setup and both teardowns — now lives in
    // SenderRealtimeController.kt (the SEVENTH controller out of this
    // class). The VM keeps the rt UI slice (RtUiState), the rtFrame flow
    // the preview collects and this shared EglContext window.
    // =====================================================================

    /** GL context shared with the UI's video renderer (null = no session). */
    val rtEglContext: org.webrtc.EglBase.Context?
        get() = realtime.eglContext

    private val realtime = SenderRealtimeController(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
        clearFrame = { clearRtFrame() },
        pushFrame = { jpeg -> pushRtFrame(jpeg) },
    )

    /** THE CHECK BUTTON: proves whether a direct (realtime) connection is
     *  possible right now, and reports the measured round-trip time. */
    fun rtCheck() = realtime.rtCheck()

    /** Start a realtime (direct P2P) stream: audio | camera | screen. */
    fun rtStart(kind: String) = realtime.rtStart(kind)

    /** v1.20.0 FLIP CAMERA: swap the voice+camera session's lens. */
    fun rtFlipCamera() = realtime.rtFlipCamera()

    /** v1.22.15 WIDE VIEW: the full-sensor capture toggle. */
    fun rtToggleWideView() = realtime.rtToggleWideView()

    /** STOP button — tells the kid phone to end the session too. */
    fun rtStop() = realtime.rtStop()

    /** v1.22.15: clear the pinned LAST COMMAND bar (its new ✕). The bar
     *  is pure status text — the underlying command keeps running; the
     *  next phase update simply re-shows it. */
    fun clearResultText() {
        _ui.update { it.copy(resultText = "", isError = false) }
    }

    // v1.23.33 (audit H-21 phase 3): rtCheck / rtStart / rtFlipCamera /
    // rtToggleWideView / rtWakeRetryLoop / rtWakeBudgetMs / viaFromDetail /
    // rtStop / rtSetupOk and the rtClient field moved with the realtime
    // controller (SenderRealtimeController.kt) — the delegates above keep
    // every SenderScreen call site compiling unchanged.

    // =====================================================================
    // v1.7.4 / v1.9.0 REPORTS — usage / calls+SMS / notifications.
    // v1.23.33 (audit H-21 phase 3): all three request + observe pairs
    // (the v1.10.7 recovery pass, the shared gate pattern, the 60 s hint
    // and 10 min ceilings, the decode + cloud-wipe flow) moved to
    // SenderReportsController.kt (the FIFTH controller out of this
    // class). The VM keeps the UI slices (usageApps / callEntries /
    // smsEntries / notifEntries + their requesting flags in SenderUiState)
    // and the shared plumbing, handed over as lambdas.
    // =====================================================================

    private val reports = SenderReportsController(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
        newGate = { newGate() },
        wipeCloudPayload = { wipe -> wipeCloudPayload(wipe) },
        reportHintMs = REPORT_HINT_MS,
    )

    /** Send the usage_report command and watch for the result. */
    fun requestUsageReport() = reports.requestUsageReport()

    /** Send the callsms_report command and watch for the result. */
    fun requestCallsSmsReport() = reports.requestCallsSmsReport()

    /** Send the notif_report command and watch for the result. */
    fun requestNotifReport() = reports.requestNotifReport()

    // =====================================================================
    // v1.9.0 REMOTE SCREEN LOCK — device-admin lockNow() on the kid phone
    // =====================================================================

    /**
     * v1.24.02 (the "deep sleep wake" round): WAKE the other phone from deep
     *  sleep — the owner's "remote button" ask. Silent (no screen, no sound):
     *  the kid holds a 2-min partial wake lock so the owner's NEXT command
     *  lands on a live CPU, refreshes presence, and the delivered ack is the
     *  "I'm awake" report. No confirmation dialog — nothing destructive.
     */
    fun wakeNow() {
        if (ui.value.targetDeviceId.isBlank()) return
        if (guardOwnPhoneTarget()) return
        if (ui.value.sending || ui.value.isSendingWake) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false,
                resultText = "", isSendingWake = true,
            ) }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Wake phone",
                    message = "Wake up — hold the CPU for the next command",
                    type = SignalType.wake,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false, isSendingWake = false,
                    resultText = "Wake-up sent — waiting for the other phone…",
                ) }
                observeWakeResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isSendingWake = false, isError = true,
                    resultText = "Failed to send wake-up: ${t.message}",
                ) }
            }
        }
    }

    /** Dedicated WAKE result watcher — delivered means the kid's process ran
     *  the command (it IS awake, and it is holding the CPU for the next two
     *  minutes); failed / expired carry the honest verdict. Gate + 10-minute
     *  ceiling, same discipline as the lock watcher. */
    private fun observeWakeResult(signalId: String) {
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.update { it.copy(
                                resultText = "⚡ The other phone is AWAKE — it is holding its CPU " +
                                    "up for 2 minutes, so your next command will land on a live " +
                                    "phone. Send what you need now.",
                                isError = false,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = "Wake-up refused on the other phone" +
                                    (if (reason.isNullOrBlank()) "" else " ($reason)") + ". Try again.",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Wake-up expired — that phone is unreachable (off, " +
                                    "no internet, or its ROM blocks background pushes). Try again " +
                                    "when it has signal.",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        else -> Unit
                    }
                }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (gate.isActive) {
                _ui.update { it.copy(
                    resultText = "Wake-up got no answer in 10 minutes — that phone is deeply " +
                        "frozen or offline. Press WAKE again (each push is another chance) or " +
                        "wait for its next heartbeat.",
                    isError = true,
                ) }
                gate.cancel()
            }
        }
    }

    /** Lock the other phone's screen RIGHT NOW (needs the device admin that
     *  was activated during that phone's setup). Instant, no trampoline. */
    fun lockNow() {
        if (ui.value.targetDeviceId.isBlank()) return
        if (guardOwnPhoneTarget()) return
        // v1.22.13 (audit): re-entrancy guard — two taps double-locked and
        // stacked two observeLockResult watchers.
        if (ui.value.sending || ui.value.isSendingLock) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "", isSendingLock = true,
            ) }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote Lock",
                    message = "Lock the screen now",
                    type = SignalType.lock_now,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false, isSendingLock = false,
                    resultText = "Lock command sent — waiting for the other phone…",
                ) }
                observeLockResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isSendingLock = false, isError = true,
                    resultText = "Failed to send lock command: ${t.message}",
                ) }
            }
        }
    }

    /** Dedicated LOCK result watcher — delivered means the screen IS locked
     *  (lockNow() ran), failed carries the machine reason (device admin
     *  missing). Terminal statuses end the listener (v1.7.5 rule). */
    private fun observeLockResult(signalId: String) {
        // v1.23.33 (audit L-14): gate + 10-minute ceiling — this watcher (and
        // its PIN/wipe siblings) used to attach with NO gate and NO ceiling:
        // a kid that never answered kept the collector alive for the
        // ViewModel's whole life, and every tap stacked one more.
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.update { it.copy(
                                resultText = "🔒 Screen LOCKED on the other phone.",
                                isError = false,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = lockFailureText(reason),
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Lock command expired (phone unreachable).",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            // v1.23.57 (full audit S-2): the old isSendingLock check was
            // ALWAYS false by now — the send coroutine clears the flag on
            // success BEFORE this observer attaches, so the honest give-up
            // text below was dead code and the card sat on "waiting…"
            // forever (gate + listener already died silently at 10 min).
            // Reaching this point with the gate alive now means genuinely
            // nothing arrived: every terminal branch above cancels the gate.
            // v1.23.57 (full audit S-8): only speak if the bar still shows a
            // waiting-class text (see resultBarStillWaiting).
            if (resultBarStillWaiting()) {
                _ui.update { it.copy(
                    sending = false, isSendingLock = false,
                    // v1.23.99: the kid-side STALE-LOCK GUARD (SignalHandler,
                    // Constants.LOCK_FRESH_MS) never locks a doc older than
                    // 10 min — the old "stays queued and applies when the
                    // phone returns" promise is gone (it was the re-lock
                    // loop: the same stuck doc locking the phone by itself
                    // every ~30-45 min). Honest text: press again for a
                    // fresh window.
                    resultText = "Lock command sent earlier got no answer for 10 min — the phone was unreachable. Press Lock again when it is back.",
                ) }
            }
            gate.cancel()
        }
    }

    /** v1.23.57 (full audit S-8): shared guard for every give-up/late-check
     *  writer — the bar is a single line shared by ALL commands; a watchdog
     *  must only speak when the bar still shows a WAITING-class text (this
     *  command's own or a newer one's). A newer command that already
     *  RESOLVED ("Photos received…", "Screen LOCKED…") must not be
     *  overwritten by an older command timing out. */
    private fun resultBarStillWaiting(): Boolean {
        // v1.23.77 (deep-audit D-3): lowercase BOTH sides — the writers use
        // capital-W texts ("Signal sent. Waiting for photos…", "…Waiting for
        // screenshot…"), so the old case-sensitive `t.contains("waiting")"
        // never matched them and a give-up watchdog stayed silent while the
        // bar sat on a waiting-class text. "muting"/"unmuting" join the
        // checked words: the in-flight mute texts ("Muting that phone…" /
        // "Unmuting that phone…") are waiting-class too — without them the
        // 10-min mute give-up skipped its own honest line and the bar kept
        // the amber ⏳ forever.
        val t = _ui.value.resultText.lowercase()
        return t.contains("waiting") || t.contains("asking") || t.contains("waking") ||
            t.contains("muting") || t.contains("unmuting")
    }

    // =====================================================================
    // v1.23.55 REMOTE MUTE — silence the kid phone's music / ring /
    // notification streams from the LIVE VIEW card. Rides the exact
    // command/ack machinery the lock uses (sendSignal -> Worker push ->
    // kid handler -> status observer -> the pinned LastCommandBar), plus
    // the callrec_toggle slow path: the phoneMuted device-doc field is
    // merge-written FIRST so a toggle the kid missed while offline still
    // applies at its next heartbeat. The alarm stream is never touched.
    // =====================================================================

    /** Mute (or unmute) the OTHER phone. [mute]=true silences its music /
     *  ring / notification; the ALERT alarm still rings at full volume. */
    fun toggleMutePhone(deviceId: String, mute: Boolean) {
        if (deviceId.isBlank()) return
        if (ui.value.sending || ui.value.isSendingMute) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "", isSendingMute = true,
            ) }
            // Slow path first (the callrec_toggle discipline): the device-doc
            // field survives a kid that is offline right now.
            val fieldOk = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDevicePhoneMuted(deviceId, mute)
                }
            }.getOrNull()?.isSuccess == true
            val result = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Phone Mute",
                    message = if (mute) "on" else "off",
                    type = SignalType.mute_toggle,
                    targetDeviceId = deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false, isSendingMute = false,
                    resultText = if (mute)
                        "Muting that phone… (the ALERT alarm still rings at full volume)"
                    else "Unmuting that phone…",
                ) }
                observeMuteResult(signalId, mute)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isSendingMute = false, isError = true,
                    resultText = if (fieldOk)
                        "Command queued (cloud field saved), but the push failed: ${t.message}"
                    else "Failed to send mute command: ${t.message}",
                ) }
            }
        }
    }

    /** Dedicated MUTE result watcher — delivered means the streams were
     *  silenced (or restored) on the other phone; failed carries the
     *  machine reason. Terminal statuses end the listener. */
    private fun observeMuteResult(signalId: String, mute: Boolean) {
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.update { it.copy(
                                resultText = if (mute)
                                    "🔇 Phone muted — every sound except the ALERT alarm is silent on that phone."
                                else "🔊 Phone unmuted — normal sound restored on that phone.",
                                isError = false,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = "Mute command failed on that phone" +
                                    (reason?.let { " ($it)" } ?: "") + ".",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Mute command expired (phone unreachable) — it applies automatically when that phone returns.",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            // v1.23.57 (full audit S-2): same dead-flag cure as the LOCK
            // observer — write the give-up text unconditionally; the gate
            // dies on every terminal branch above.
            // v1.23.57 (full audit S-8): only speak if the bar still shows a
            // waiting-class text (see resultBarStillWaiting).
            if (resultBarStillWaiting()) {
                _ui.update { it.copy(
                    sending = false, isSendingMute = false,
                    resultText = "Mute command sent earlier got no answer for 10 min — it stays queued and applies when the phone returns.",
                ) }
            }
            gate.cancel()
        }
    }

    // =====================================================================
    // v1.23.19 SECURITY POWERS — Find Hub parity (wipe / new PIN) + the
    // camera-block extra. All three ride the exact command/ack machinery
    // the lock uses: sendSignal → Worker push → kid handler → status
    // observer → the pinned LastCommandBar.
    // =====================================================================

    /** Replace the other phone's screen-unlock PIN/password (4-16
     *  letters/digits — the dialog validates, this re-validates). */
    fun setUnlockPin(pin: String) {
        if (ui.value.targetDeviceId.isBlank()) return
        if (guardOwnPhoneTarget()) return
        if (ui.value.sending || ui.value.isSendingPin) return
        if (!com.signal.receiver.admin.SecurityAdmin.isValidUnlockPin(pin)) {
            _ui.update { it.copy(
                isError = true,
                resultText = "PIN must be 4-16 letters or digits (no spaces).",
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "", isSendingPin = true,
            ) }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                // v1.23.46 (audit F-04): RSA-sealed to the target's
                // linkPublicKey by the repo helper (plaintext only as the
                // old-phone compat fallback).
                app.firestoreRepository.sendSetPinSignal(
                    targetDeviceId = _ui.value.targetDeviceId,
                    pin = pin,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false, isSendingPin = false,
                    resultText = "PIN command sent — waiting for the other phone…",
                ) }
                observeSetPinResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isSendingPin = false, isError = true,
                    resultText = "Failed to send the PIN command: ${t.message}",
                ) }
            }
        }
    }

    /** Delivered = the new PIN is live on the other phone. */
    private fun observeSetPinResult(signalId: String) {
        // v1.23.33 (audit L-14): gate + 10-minute ceiling — this watcher (and
        // its PIN/wipe siblings) used to attach with NO gate and NO ceiling:
        // a kid that never answered kept the collector alive for the
        // ViewModel's whole life, and every tap stacked one more.
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.update { it.copy(
                                resultText = "🔑 New unlock PIN applied on the other phone — " +
                                    "the old PIN / pattern no longer unlocks it. (Enrolled " +
                                    "fingerprints still work; the new PIN is wiped from the " +
                                    "cloud the moment it is applied.)",
                                isError = false,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = pinFailureText(reason),
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "PIN command expired (phone unreachable).",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            // v1.23.57 (full audit S-2): same dead-flag cure as the LOCK
            // observer — write the give-up text unconditionally; the gate
            // dies on every terminal branch above.
            // v1.23.57 (full audit S-8): only speak if the bar still shows a
            // waiting-class text (see resultBarStillWaiting).
            if (resultBarStillWaiting()) {
                _ui.update { it.copy(
                    sending = false, isSendingPin = false,
                    resultText = "PIN command sent earlier got no answer for 10 min — it stays queued and applies when the phone returns.",
                ) }
            }
            gate.cancel()
        }
    }

    /** FACTORY RESET the other phone. Destructive + final: the dialog this
     *  is reachable from demands the typed word RESET first. Delivered =
     *  the wipe STARTED (the kid acks before wiping — no report can ever
     *  follow, the app is erased with everything else). */
    fun wipeNow() {
        if (ui.value.targetDeviceId.isBlank()) return
        if (guardOwnPhoneTarget()) return
        if (ui.value.sending || ui.value.isWiping) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "", isWiping = true,
            ) }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote wipe",
                    message = "Factory reset now",
                    type = SignalType.wipe_now,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false, isWiping = false,
                    resultText = "Wipe command sent — waiting for the other phone…",
                ) }
                observeWipeResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isWiping = false, isError = true,
                    resultText = "Failed to send the wipe command: ${t.message}",
                ) }
            }
        }
    }

    /** Delivered = the reset is running (the phone acks first, then wipes). */
    private fun observeWipeResult(signalId: String) {
        // v1.23.33 (audit L-14): gate + 10-minute ceiling — this watcher (and
        // its PIN/wipe siblings) used to attach with NO gate and NO ceiling:
        // a kid that never answered kept the collector alive for the
        // ViewModel's whole life, and every tap stacked one more.
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    when (status) {
                        SignalStatus.delivered -> {
                            _ui.update { it.copy(
                                resultText = "💥 Factory reset STARTED on the other phone — " +
                                    "it reboots empty within a few minutes. This app is " +
                                    "erased with everything else; no further reports will " +
                                    "arrive from that phone.",
                                isError = false,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = wipeFailureText(reason),
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Wipe command expired (phone unreachable).",
                                isError = true,
                            ) }
                            gate.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            // v1.23.57 (full audit S-2): same dead-flag cure as the LOCK
            // observer — write the give-up text unconditionally; the gate
            // dies on every terminal branch above. This one matters most:
            // the owner must learn whether the phone was actually wiped.
            // v1.23.57 (full audit S-8): only speak if the bar still shows a
            // waiting-class text (see resultBarStillWaiting).
            if (resultBarStillWaiting()) {
                _ui.update { it.copy(
                    sending = false, isWiping = false,
                    resultText = "Wipe command sent earlier got no answer for 10 min — it stays queued and applies when the phone returns.",
                ) }
            }
            gate.cancel()
        }
    }

    /** Toggle the camera block for ONE kid phone: device-doc field (source
     *  of truth, survives an offline kid) + the camera_block signal (instant
     *  effect when the phone is reachable) — the toggleCallRec shape. */
    fun toggleCameraBlock(deviceId: String, on: Boolean) {
        if (deviceId.isBlank() || ui.value.camBlockToggling) return
        // v1.23.73 (audit UI-01): same own-phone guard — the MONITOR rows
        // include THIS phone; blocking its camera here would black-screen
        // the owner's own camera apps until toggled back.
        if (deviceId.isNotBlank() && deviceId == ui.value.ownDeviceId) {
            _ui.update { it.copy(
                isError = true,
                resultText = "That toggle targets THIS phone — pick the other phone's row.",
            ) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(camBlockToggling = true, isError = false) }
            val fieldOk = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDeviceCamBlockedOn(deviceId, on)
                }
            }.getOrNull()?.isSuccess == true
            val signalOk = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Camera block",
                        message = if (on) "on" else "off",
                        type = SignalType.camera_block,
                        targetDeviceId = deviceId,
                    )
                }
            }.getOrNull()?.isSuccess == true
            _ui.update { it.copy(
                camBlockToggling = false,
                resultText = when {
                    fieldOk || signalOk ->
                        if (on) "Camera BLOCKED on that phone — every camera app there now " +
                            "shows a black screen. Your OWN camera commands (photo, live " +
                            "video, realtime camera) still work: they lift the block for " +
                            "the capture and restore it right after."
                        else "Camera UNBLOCKED on that phone."
                    else -> "Could not toggle the camera block — check your connection and try again."
                },
                isError = !(fieldOk || signalOk),
            ) }
        }
    }

    // =====================================================================
    // v1.9.0 CALLS + SMS report (who called / texted the kid phone) —
    // v1.23.33 (audit H-21 phase 3): moved with the reports controller
    // (SenderReportsController.kt); the delegate rides the REPORTS section
    // above.
    // =====================================================================

    // v1.9.0 NOTIFICATIONS report (WhatsApp / Messenger / everything) —
    // v1.23.33 (audit H-21 phase 3): moved with the reports controller
    // (SenderReportsController.kt); the delegate rides the REPORTS section
    // above.

    // =====================================================================
    // v1.23.0 AUTOMATIC CALL RECORDER — owner side.
    //
    // v1.23.33 (audit H-21 phase 3): the feature wiring — manual SYNC, the
    // per-phone on/off toggle and the local play / save-to-phone / delete
    // actions — moved to SenderCallRecController.kt (the SIXTH controller
    // out of this class). The VM keeps the on-open hydration + automatic
    // receive pass in its init block (startup wiring, the same class of
    // on-open job as the device list) and the callRecs / callRecSyncing /
    // callRecToggling / callRecCloudWaiting UI slices in SenderUiState.
    // =====================================================================

    private val callRec = SenderCallRecController(
        scope = viewModelScope,
        app = app,
        readState = { _ui.value },
        updateState = { mut -> _ui.update(mut) },
    )

    /** Auto/manual receive pass: receive + save every cloud recording,
     *  then wipe the cloud copies. */
    fun syncCallRecordings(manual: Boolean = false) = callRec.syncCallRecordings(manual)

    /** Toggle call recording for ONE kid phone (device-doc field + signal). */
    fun toggleCallRec(deviceId: String, on: Boolean) = callRec.toggleCallRec(deviceId, on)

    /** Owner's explicit local delete (this phone's vault entry + audio). */
    fun deleteCallRecording(recId: String) = callRec.deleteCallRecording(recId)

    /** "Save to phone": export one recording into Music/Call Recordings. */
    fun exportCallRecording(recId: String) = callRec.exportCallRecording(recId)

    // v1.23.33 (audit H-21 phase 3): requestNotifReport +
    // observeNotifResult moved with the reports controller
    // (SenderReportsController.kt) — delegate above.

    // =====================================================================
    // v1.12.0 FILE MANAGER — real-time remote browse + chunked download.
    // v1.23.33 (audit H-21 phase 2): the feature area moved VERBATIM to
    // SenderFileManager.kt (browse / download / peek + the Downloads
    // saver). These delegates keep the public API — and therefore every
    // SenderScreen call site — byte-identical.
    // =====================================================================

    /** Open the kid phone's storage root (first screen of the file manager). */
    fun openFileManager() = fileManager.open()

    /** Round 3 (senderui#41): per-chunk download progress, OUTSIDE the
     *  monolithic [ui] state — the download banner collects this directly,
     *  so a chunk no longer recomposes the whole MonitorTab. */
    val fileDownloadBytes: StateFlow<Long> get() = fileManager.downloadBytes

    /** Request a fresh listing of [path] (null / blank = storage root). */
    fun browseFiles(path: String?) = fileManager.browse(path)

    /** Navigate one level up from the displayed folder (stops at the root). */
    fun browseUp() = fileManager.browseUp()

    /** Re-request the currently displayed folder (refresh button). */
    fun refreshFiles() = fileManager.refresh()

    /** v1.23.4: flip the file browser's ordering (purely LOCAL re-sort). */
    fun setFileSort(mode: FileSortMode) = fileManager.setSort(mode)

    /** Close the file manager (listeners die with the gate in onCleared). */
    fun closeFileManager() = fileManager.close()

    /** Download ONE file from the kid phone (chunked, saved to Downloads). */
    fun downloadFile(entry: FileEntry) = fileManager.download(entry)

    /** Cancel the active download (before or during the transfer). */
    fun cancelFileDownload() = fileManager.cancelDownload()

    /** Dismiss the finished-download banner. */
    fun clearFileDownloadBanner() = fileManager.clearDownloadBanner()

    /** v1.16.0 PHOTO PEEK — in-app preview of ONE image / video / audio. */
    fun peekFile(entry: FileEntry, posMs: Long = -1L) = fileManager.peek(entry, posMs)

    /** Cancel the active peek (before or during the transfer). */
    fun cancelFilePeek() = fileManager.cancelPeek()

    /** Dismiss the arrived preview / close the viewer. */
    fun clearFilePeekViewer() = fileManager.clearPeekViewer()

    /** "SAVE FULL COPY" in the viewer — a normal download of the ORIGINAL
     *  file (full quality, saved to Downloads). */
    fun downloadPeekedFile() = fileManager.downloadPeeked()

    /** v1.17.0: the video slider settled — re-peek the SAME file for the
     *  frame at [posMs]. */
    fun scrubVideoPeek(posMs: Long) = fileManager.scrubVideoPeek(posMs)

    // v1.23.33 (audit H-21 phase 3): rtStop moved with the realtime
    // controller — the delegate rides the REALTIME section above.

    /** Fresh short session id — v1.22.7: moved to SenderVmDecoders.kt
     *  (pure). */

    // v1.23.33 (audit H-21 phase 3): rtSetupOk (the shared
    // RealtimeSignaling.setupWake twin, M-27) moved with the realtime
    // controller (SenderRealtimeController.kt).

    override fun onCleared() {
        // Release the live player; the receiver's stream self-caps safely.
        liveAudio.stop()
        // v1.21.10 (audit A): end any REALTIME session BY OWNER. The old
        // byOwner=false tore down only OUR side — the kid's PeerConnection
        // saw CLOSED/FAILED late (or never), burned its relay retry, and
        // kept the MIC/CAMERA hot until the 10-minute cap, streaming to a
        // phone that was no longer listening. status=stop makes the kid
        // tear down within its observer latency (~instant). The Sender
        // backstack entry is popped on tab-away (saveState), so the owner's
        // audio/view is gone here anyway — nobody is watching.
        realtime.ownerGone()
        // v1.12.0 FILE MANAGER: drop browse + download listeners (chunk
        // docs left in the cloud are swept by the kid's late sweep).
        // v1.23.33 (audit H-21 phase 2): the jobs live in the controller.
        fileManager.cancelJobs()
        // v1.23.47 (full-project audit F-30): the ORPHAN STOPS. Tracking
        // and a LIVE broadcast used to survive this point as orphans — the
        // kid kept GPS hot to its 60-minute cap and the mic to its
        // 10-minute cap, streaming to a phone nobody was watching (this
        // VM dies on tab-away, so its own observers cannot even display
        // them). Best-effort stop signals ride the app scope (viewModelScope
        // dies with this call); a failed send leaves the kid to its caps,
        // exactly the pre-fix behavior.
        val s = _ui.value
        if (s.trackingActive) {
            // v1.23.57 (full audit S-1): the orphan stop goes to the device
            // the session actually runs on — the picker may have moved on.
            val trackingStopTarget = tracking.activeDeviceId() ?: s.targetDeviceId
            app.appScope.launch {
                runCatching {
                    withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Stop location tracking",
                            message = "",
                            type = SignalType.location_stop,
                            targetDeviceId = trackingStopTarget,
                        )
                    }
                }
            }
        }
        if (s.live.active) {
            // v1.23.57 (full audit S-4): same for the LIVE session.
            val liveStopTarget = liveDeviceId ?: s.targetDeviceId
            app.appScope.launch {
                runCatching {
                    withTimeoutOrNull(8_000L) {
                        app.firestoreRepository.sendSignal(
                            title = "Stop live",
                            message = "Stopping live broadcast",
                            type = SignalType.stop,
                            targetDeviceId = liveStopTarget,
                        )
                    }
                }
            }
        }
        super.onCleared()
    }

    private fun observeStatus(signalId: String, sentType: SignalType = _ui.value.type) {
        // v1.22.14: [sentType] is captured AT SEND TIME. The old switch read
        // _ui.value.type AT DELIVERY TIME — any feature button that had
        // called setType() in between made the wrong "delivered" text show
        // (and the type leak meant SEND could dispatch the wrong command
        // entirely — both fixed together in v1.22.14 by removing every
        // stray setType call).
        // v1.7.5: the old collector NEVER terminated — every sent signal left
        // one more Firestore snapshot listener attached until the ViewModel
        // died. Terminal statuses now cancel the gate so long Sender sessions
        // do not accumulate listeners ("delivered" is NOT terminal for
        // capture commands: those can still transition delivered -> failed,
        // but they own dedicated observers and never flow through here —
        // see [deliveredTerminalTypes]).
        val gate = newGate()
        // v1.22.16: record which signal this observer owns + its latest
        // status, so the stuck-at-sent watchdog can check "was MY signal
        // picked up while I was counting" without string-parsing the UI.
        observedSignalId = signalId
        observedStatus = com.signal.receiver.model.SignalStatus.sent
        viewModelScope.launch(gate) {
            // v1.23.47 (full-project audit F-32): the 10-minute GIVE-UP +
            // LAST-CHANCE READ. This was the last ceiling-less observer on
            // the screen: a listener that went silently dead (the very
            // F-17 re-attach class, or a starved watch stream) left the
            // amber "Sent — waiting…" card up FOREVER — every other path
            // (capture, screenshots, photos) has had a hard ceiling since
            // v1.23.37. The watchdog dies with the gate the moment any
            // terminal status arrives; if it FIRES, one bounded one-shot
            // read checks the doc directly, and the card finally says
            // something honest either way.
            launch {
                delay(10 * 60_000L)
                // v1.23.76 (audit UI-02): a superseded observer's give-up must
                // not speak for the bar either — observedSignalId moved on
                // with a newer command (the S-8 waiting-text guard alone
                // still let an OLD command's 10-minute verdict overwrite a
                // NEWER command that was itself still waiting).
                if (observedSignalId != signalId) {
                    gate.cancel()
                    return@launch
                }
                val last = runCatching {
                    // v1.23.70 (audit #26): the bridge tail — the same
                    // readSignalResultOnceViaBridge the capture ladders ride;
                    // a one-shot read that stalls on this phone's own dead
                    // Firestore channel used to miss a verdict that had
                    // already landed.
                    app.firestoreRepository.readSignalResultOnce(signalId, 5_000L)
                        ?: app.firestoreRepository.readSignalResultOnceViaBridge(signalId)
                }.getOrNull()
                val st = last?.status?.lowercase()
                val text: String
                var err = false
                when (st) {
                    "delivered" -> text =
                        "Delivered — confirmed by a late one-shot check " +
                            "(the live status listener had gone quiet)."
                    "failed" -> {
                        text =
                            "Failed — confirmed by a late one-shot check " +
                                "(the live status listener had gone quiet)."
                        err = true
                    }
                    "expired" -> {
                        text =
                            "Expired — the other phone never picked this up " +
                                "(confirmed by a late one-shot check)."
                        err = true
                    }
                    "stopped" -> text =
                        "Stopped on the other phone (confirmed by a late one-shot check)."
                    else -> {
                        text =
                            "Gave up waiting after 10 minutes — the other phone never " +
                                "reported this command (it may be offline, or its app was " +
                                "killed). Try again."
                        err = true
                    }
                }
                // v1.23.57 (full audit S-8): only overwrite the bar when it
                // still shows a waiting-class text — a newer command that
                // already resolved keeps its verdict.
                if (resultBarStillWaiting()) {
                    _ui.update { it.copy(resultText = text, isError = err) }
                }
                gate.cancel()
            }
            // v1.23.30: the WITH-REASON observer — a failed location/message
            // command can now say the REAL machine cause (the kid writes
            // precise reasons: location_permission_missing,
            // location_allow_all_the_time_missing, location_fgs_blocked,
            // location_launch_failed…) instead of one generic "did not
            // respond" that sent the owner hunting ghosts. ONE snapshot
            // feeds both values, so status + reason can never desync.
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, failReason) ->
                // v1.23.76 (audit UI-02): only the signal that OWNS the bar
                // writes it. observeStatus stacks one gated observer per
                // command and nothing retired the previous one, so an older
                // command's late terminal event — a frozen phone's alarm
                // finally delivering minutes later, or the much-later
                // "Expired…" — overwrote whatever newer command the bar was
                // showing. observedSignalId is reassigned by every new
                // observeStatus call; a superseded observer now stays silent
                // (its doc's truth remains in History) while still retiring
                // its own listener on ITS terminal status below.
                val ownsBar = observedSignalId == signalId
                if (ownsBar) observedStatus = status
                val newText = when(status) {
                    com.signal.receiver.model.SignalStatus.sent -> "Sent — waiting for the other phone…"
                    com.signal.receiver.model.SignalStatus.delivered -> {
                        when (sentType) {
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
                    com.signal.receiver.model.SignalStatus.failed -> when {
                        // v1.23.30: reason-mapped location failures — the
                        // kid's honest machine strings, turned into the fix.
                        failReason == "location_permission_missing" ->
                            "Failed — the other phone's location permission is OFF " +
                                "(it was revoked there). Run its setup (the shield) once " +
                                "with the parent present — v1.23.30 takes the rest by itself."
                        failReason == "location_allow_all_the_time_missing" ->
                            "Failed — the other phone lacks \"Allow all the time\" location " +
                                "(or Display over other apps). Its setup walk now fixes " +
                                "this automatically — re-run the shield's setup there."
                        failReason == "location_fgs_blocked" ||
                            failReason == "location_launch_failed" ->
                            "Failed — the other phone's ROM blocked the tracking start. " +
                                "Make sure its accessibility service is ON, then retry."
                        // v1.23.70 (audit #13): the honest partial-mute
                        // verdict — the kid's ROM refused the audible
                        // streams' volume (DND policy access), music IS
                        // silenced, the ringer is not.
                        failReason?.startsWith("mute_partial:") == true ->
                            "Partially muted — that phone's ROM refused the " +
                                failReason.removePrefix("mute_partial:") +
                                " volume (Do-Not-Disturb control not granted). Media is " +
                                "silenced; run that phone's setup with Do-Not-Disturb " +
                                "access to silence the ringer too."
                        failReason != null ->
                            "Failed — the other phone refused this command ($failReason)."
                        else -> "Failed — the other phone did not respond. It may be offline, out of network, or the app was killed on that phone."
                    }
                    com.signal.receiver.model.SignalStatus.expired -> "Expired — the other phone never picked this up (offline too long). Try again later."
                    else -> "Status: ${status.name}"
                }
                // v1.10.0: "expired" is a FAILURE for the owner (nothing
                // happened) — it used to render in the success-green card.
                if (ownsBar) {
                    _ui.update { it.copy(
                        resultText = newText,
                        isError = status == com.signal.receiver.model.SignalStatus.failed ||
                            status == com.signal.receiver.model.SignalStatus.expired,
                    ) }
                }
                // v1.22.14: "delivered" is terminal for the types that
                // actually flow through observeStatus (alarm / stop /
                // message / location_*): nothing ever writes that signal
                // doc again, so retiring the listener here keeps long
                // sessions from accumulating one snapshot listener per
                // sent signal.
                val deliveredDone = status == SignalStatus.delivered &&
                    sentType in deliveredTerminalTypes
                if (status == SignalStatus.failed || status == SignalStatus.expired ||
                    status == SignalStatus.stopped || deliveredDone
                ) {
                    gate.cancel()
                }
            }
        }
    }
}

