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

/** v1.23.33 (audit L-16): the previously-inline magic delays, named.
 *  60 s = "still waiting" hint cadence for every report-style card
 *  (usage/calls/notif/files + the device-list refresh poll); 30 s = the
 *  second-photo grace timer (old kids never write the completion marker);
 *  25 s = the slow-send status probe; 20 s = the live command stall hint. */
private const val REPORT_HINT_MS = 60_000L
private const val DEVICE_REFRESH_MS = 60_000L
private const val PHOTO_GRACE_MS = 30_000L
private const val STATUS_PROBE_MS = 25_000L
private const val LIVE_STALL_HINT_MS = 20_000L

/** v1.23.33 (audit M-08): owner-side live-audio RAM ceiling — ~60 s of
 *  8 kHz 16-bit mono PCM. Overflow drops the oldest audio (live wants the
 *  recent end) and reports the loss honestly instead of OOM-ing the app. */
private const val LIVE_PCM_MAX_BYTES = 960_000L
/** Re-notify the owner only after another ~5 s of dropped audio. */
private const val LIVE_PCM_DROP_NOTICE_BYTES = 80_000L

/** v1.22.7 (audit H10 part 3): the thirteen UI-state data classes that
 *  used to sit here moved VERBATIM to SenderUiModels.kt (same package —
 *  no reference changes); the pure helpers moved to SenderVmDecoders.kt
 *  and SenderVmParsers.kt. What remains is the stateful orchestration. */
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

    /** v1.19.14 (audit M2): true once the owner picks a target in the
     *  picker — after that the one-time auto-select in [applyDevices]
     *  must never touch the choice again. */
    private var userPickedTarget = false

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
                _ui.update { it.copy(
                    audioBase64 = audio ?: _ui.value.audioBase64,
                    frontImageBase64 = front ?: _ui.value.frontImageBase64,
                    backImageBase64 = back ?: _ui.value.backImageBase64,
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
        viewModelScope.launch {
            val devsResult = kotlinx.coroutines.withTimeoutOrNull(10000L) { app.firestoreRepository.getDevices() }
            when {
                devsResult == null -> if (!quiet) _ui.update { it.copy(loadingDevices = false) }
                devsResult.isSuccess -> applyDevices(devsResult.getOrDefault(emptyList()))
                else -> if (!quiet) _ui.update { it.copy(loadingDevices = false) }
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
                    "${Constants.IDENTIFY_RING_MS / 1000} seconds, then stop by itself. " +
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
            kotlinx.coroutines.delay(Constants.IDENTIFY_RING_MS)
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
                    "Identify ring finished (auto-stopped after ${Constants.IDENTIFY_RING_MS / 1000} s). " +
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
            _ui.update { it.copy(
                connection = ConnectionUiState(
                    checking = false,
                    internet = internet,
                    firebase = firebase,
                    backend = backend,
                    receiverLastSeenMin = receiverMin,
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
        _ui.update { it.copy(targetDeviceId = v) }
    }
    fun setAudioDurationSec(v: Int) {
        _ui.update { it.copy(
            audioDurationSec = v.coerceIn(Constants.AUDIO_DURATION_MIN_SEC, Constants.AUDIO_DURATION_MAX_SEC)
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



    fun startAudioRecording() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard — two taps in one frame both
        // passed the old blank-only check, sent TWO record signals, and the
        // kid recorded twice (second overwriting the first mid-flight).
        if (ui.value.sending || ui.value.isRecordingAudio) return
        val duration = _ui.value.audioDurationSec

        viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "", isRecordingAudio = true, audioBase64 = null) }

            // PRIVACY FLOW (owner's request): a new recording must be the ONLY
            // audio that exists anywhere.
            // v1.23.32 (audit H-08): the old pre-send sweep (delete the local
            // latest_audio + every previous cloud doc) ran BEFORE the signal
            // was even sent — a failed send or an offline kid then destroyed
            // the ONLY copy of the last recording. Now: the local file is
            // replaced atomically by OwnerMediaStore.saveAudio when the new
            // audio actually ARRIVES, and the cloud sweep runs only after the
            // send SUCCEEDS (see onSuccess below). The temp playback cache is
            // derived data — safe to drop here.
            runCatching { java.io.File(app.cacheDir, "temp_playback.3gp").delete() }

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
                _ui.update { it.copy(sending = false, resultText = "Signal sent. Waiting ${duration}s for audio to be recorded..." + unlinkedTargetNote()) }
                // v1.23.32 (audit H-08): the old-doc cloud sweep moved here —
                // the send succeeded, the new doc exists and is excluded, so
                // only genuinely OLD audio docs go; a FAILED send destroys
                // nothing.
                runCatching { app.firestoreRepository.clearPreviousAudio(_ui.value.targetDeviceId, excludeSignalId = signalId) }
                observeAudioResult(signalId, duration)
            }.onFailure { t ->
                _ui.update { it.copy(sending = false, isError = true, isRecordingAudio = false, resultText = "Failed to send signal: ${t.message}") }
            }
        }
    }
    

    fun startCameraSnapshot() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard — same double-send class as
        // startAudioRecording; also stops a re-tap's clearPrevious* sweep
        // from stranding the first attempt's late-uploaded photos.
        if (ui.value.sending || ui.value.isTakingSnapshot) return

        viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "", isTakingSnapshot = true, frontImageBase64 = null, backImageBase64 = null) }
            // PRIVACY: only the LATEST photos may exist.
            // v1.23.32 (audit H-08): local clearPhotos removed (saveFront /
            // saveBack atomically REPLACE the fixed-name files when the new
            // photos actually arrive) and the cloud sweep moved to the
            // send-success path — a failed send no longer destroys the only
            // copy of the last snapshot.
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Snapshot",
                    message = "Taking stealth photos",
                    type = SignalType.snapshot,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            
            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for photos..." + unlinkedTargetNote(),
                ) }
                // v1.23.32 (audit H-08): cloud sweep AFTER the send succeeded;
                // the live doc (signalId) is excluded from deletion.
                runCatching { app.firestoreRepository.clearPreviousImages(_ui.value.targetDeviceId, excludeSignalId = signalId) }
                observeSnapshotResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(sending = false, isError = true, isTakingSnapshot = false, resultText = "Failed to send signal: ${t.message}") }
            }
        }
    }
    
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

    private fun observeSnapshotResult(signalId: String) {
        // v1.19.7 REWRITE — the old observer killed itself (AND wiped the
        // cloud copy) the moment the FIRST photo arrived. Since v1.19.3
        // the kid uploads front and back as TWO SEPARATE writes (front
        // first since v1.23.5, back seconds later), so the second photo
        // landed after the owner had already stopped listening — captured
        // fine, uploaded fine, and silently thrown away. THIS observer:
        //   - shows each photo PROGRESSIVELY as it lands,
        //   - keeps listening until the kid's photoSetComplete marker
        //     (new kids), or BOTH photos are seen, or a one-shot grace
        //     timer expires ~30 s after the first photo (old kids never
        //     write the marker), or the 90 s ceiling / a failure status
        //     ends the wait,
        //   - only THEN wipes the cloud copy, and
        //   - says plainly when the front (or back) photo never came,
        //     with the kid's own diagnostic reason when it has one.
        val gate = newGate()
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
            _ui.update { it.copy(isTakingSnapshot = false, isError = error) }
            if (text != null) _ui.update { it.copy(resultText = text) }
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
            // v1.23.33 (audit L-17): per-lens "already saved" latches — every
            // snapshot emission used to re-DECODE + re-SAVE BOTH lenses' full
            // payloads (multi-MB) even when only one side had newly landed.
            var frontSaved = false
            var backSaved = false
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
                    if (!frontSaved) front?.let { raw ->
                        // v1.23.33 (audit M-11): sniff before save — junk
                        // must not become the "latest photo" and wipe the
                        // cloud copy (falls through to the honest
                        // "could not be decoded" branch below).
                        decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { f ->
                            if (OwnerMediaStore.saveFront(app, f)) {
                                frontBytes = f
                                frontSaved = true
                            } else saveFailed = true
                        }
                    }
                    if (!backSaved) back?.let { raw ->
                        decodePayloadWithKeyRetry(raw)?.takeIf { plausibleImageBytes(it) }?.let { b ->
                            if (OwnerMediaStore.saveBack(app, b)) {
                                backBytes = b
                                backSaved = true
                            } else saveFailed = true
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
                    _ui.update { it.copy(
                        frontImageBase64 = (frontBytes?.let { toPlainBase64(it) })
                            ?: _ui.value.frontImageBase64,
                        backImageBase64 = (backBytes?.let { toPlainBase64(it) })
                            ?: _ui.value.backImageBase64,
                        isTakingSnapshot = false,
                    ) }
                    val haveFront = _ui.value.frontImageBase64 != null
                    val haveBack = _ui.value.backImageBase64 != null
                    if (haveFront && haveBack) {
                        finish(
                            "Both photos received — saved on this phone (cloud copy deleted).",
                            error = false, wipe = true,
                        )
                    } else {
                        _ui.update { it.copy(
                            resultText = "Photo received — waiting for the other camera..."
                        ) }
                        // OLD kid apps (≤ v1.19.6) never write the completion
                        // marker: start a one-shot grace timer on the first
                        // photo and finalize with whatever arrived.
                        if (graceStarted.compareAndSet(false, true)) {
                            viewModelScope.launch(gate) {
                                kotlinx.coroutines.delay(PHOTO_GRACE_MS)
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
    /** v1.22.5: photoFailureText moved to SenderVmParsers.kt (pure when-map). */

    /** Send the remote SCREENSHOT command and watch for the result. */
    fun startScreenshot() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (ui.value.sending || ui.value.isTakingScreenshot) return

        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "",
                isTakingScreenshot = true, screenshotBase64 = null,
            ) }
            // PRIVACY: only the LATEST screenshot may exist.
            // v1.23.32 (audit H-08): same relocation as the snapshot flow —
            // saveScreenshot atomically replaces the local file on arrival;
            // the old-doc cloud sweep runs after the send succeeds.
            val result = kotlinx.coroutines.withTimeoutOrNull(10000L) {
                app.firestoreRepository.sendSignal(
                    title = "Take Screenshot",
                    message = "Capturing the screen",
                    type = SignalType.screenshot,
                    targetDeviceId = _ui.value.targetDeviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for screenshot..." + unlinkedTargetNote(),
                ) }
                // v1.23.32 (audit H-08): cloud sweep AFTER the send succeeded;
                // the live doc (signalId) is excluded from deletion.
                runCatching { app.firestoreRepository.clearPreviousImages(_ui.value.targetDeviceId, excludeSignalId = signalId) }
                observeScreenshotResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(sending = false, isError = true, isTakingScreenshot = false, resultText = "Failed to send signal: ${t.message}") }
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
        val gate = newGate()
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
            _ui.update { it.copy(isTakingScreenshot = false, isError = error) }
            if (text != null) _ui.update { it.copy(resultText = text) }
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
                        // v1.23.33 (audit M-11): sniffed (see
                        // plausibleImageBytes) — junk never saves + wipes.
                        decoded = decodePayloadWithKeyRetry(base64)
                            ?.takeIf { plausibleImageBytes(it) }
                        if (decoded != null &&
                            !OwnerMediaStore.saveScreenshot(app, decoded!!)
                        ) saveFailed = true
                    }
                    val bytes = decoded
                    if (bytes != null) {
                        _ui.update { it.copy(
                            screenshotBase64 = toPlainBase64(bytes),
                        ) }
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
                    // v1.23.33 (audit M-12): the photo/audio watchers also
                    // treat `expired` as terminal; this screenshot watcher was
                    // the one drifted copy — an expired screenshot signal
                    // then waited out the full 45 s ceiling instead of
                    // failing fast with the honest reason.
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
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
    /** v1.22.5: screenshotFailureText moved to SenderVmParsers.kt (pure when-map). */

    /** v1.22.5: audioFailureText moved to SenderVmParsers.kt (pure when-map). */

    private fun observeAudioResult(signalId: String, durationSec: Int) {
        // v1.21.4 (audit M7+M9): gate-per-attempt + a HARD CEILING scaled to
        // the requested duration. Audio was the LAST capture observer with
        // no ceiling at all: a kid phone that never answered (offline /
        // force-closed) left the owner on "RECORDING…" forever — nothing in
        // the pipeline ever writes a terminal status for the never-picked-up
        // case. Ceiling = duration + 60 s upload margin.
        val gate = newGate()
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
            _ui.update { it.copy(isRecordingAudio = false, isError = error) }
            if (text != null) _ui.update { it.copy(resultText = text) }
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
                        // v1.23.33 (audit M-11): audio sniffed before save.
                        decodePayloadWithKeyRetry(base64)?.takeIf { plausibleAudioBytes(it) }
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
                    _ui.update { it.copy(
                        audioBase64 = toPlainBase64(decoded),
                    ) }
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
    /**
     * v1.23.33 (audit M-11): content sniffing BEFORE a decoded remote payload
     * is trusted enough to SAVE + wipe the cloud copy. Base64 "decoding"
     * succeeds for any bytes (the legacy plain-base64 branch especially), so
     * a hostile or buggy kid could plant junk as the "latest screenshot" —
     * the owner would save the junk and destroy the only good copy. Only the
     * magic numbers the capture pipeline can legitimately produce are
     * accepted; anything else reads as a decode failure (cloud copy KEPT,
     * honest message).
     */
    private fun plausibleImageBytes(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val jpeg = b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        val png = b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val webp = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte()
        return jpeg || png || webp
    }

    /** Same idea for audio: AMR / 3GP-MP4-M4A / OGG / MP3 / AAC / WAV. */
    private fun plausibleAudioBytes(b: ByteArray): Boolean {
        if (b.size < 12) return false
        val amr = b[0] == '#'.code.toByte() && b[1] == '!'.code.toByte() &&
            b[2] == 'A'.code.toByte() && b[3] == 'M'.code.toByte() && b[4] == 'R'.code.toByte()
        val ftyp = b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        val ogg = b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() &&
            b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()
        val mp3 = (b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() &&
            b[2] == '3'.code.toByte()) ||
            (b[0] == 0xFF.toByte() && (b[1].toInt() and 0xE0) == 0xE0)
        val wav = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte()
        return amr || ftyp || ogg || mp3 || wav
    }

    private suspend fun decodePayloadWithKeyRetry(payload: String): ByteArray? {
        PayloadCrypto.decodePayload(payload)?.let { return it }
        // v1.23.33 (audit M-54): the outer runCatching could never fire —
        // the store catches internally and returns Result; the honest
        // failure path rides the Result itself.
        app.mediaKeyStore.ensureAllKeys()
            .onFailure {
                android.util.Log.w("SenderViewModel", "all-keys refresh deferred: ${it.message}")
            }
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

    /** v1.22.5: toPlainBase64 moved to SenderVmParsers.kt (pure Base64 helper). */

    private var trackingJob: Job? = null

    /** v1.22.3 (audit correctness): the device the ACTIVE tracking session
     *  started on. A target switch mid-tracking used to ORPHAN the old
     *  phone — it kept streaming location (and with the v1.22.3 session cap,
     *  burning GPS for a full hour) while the eventual location_stop went
     *  to the NEW target, which was never streaming. */
    private var trackingDeviceId: String? = null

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
     *  seen status. The location "stuck at Sent" watchdog reads these to
     *  know whether its own signal was picked up while it was counting —
     *  without them it would have to parse resultText strings. Written only
     *  by observeStatus's collector (single coroutine), read by the watchdog
     *  after its delay — the fields are @Volatile for the cross-coroutine
     *  visibility; a stale read costs one unnecessary probe at worst. */
    @Volatile private var observedSignalId: String? = null
    @Volatile private var observedStatus: com.signal.receiver.model.SignalStatus? = null

    fun startTracking() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): the old path called send(), which silently
        // no-ops while ANY other signal is in flight — but still flipped
        // trackingActive=true and started the location listener, so the map
        // showed a session the kid never started. Send the START directly
        // and only claim "tracking" when the kid actually got the command;
        // the re-entrancy guard covers the double-tap window.
        if (ui.value.sending || ui.value.trackingActive) return
        val target = ui.value.targetDeviceId
        // v1.22.3: stop a previous session on ITS device before starting the
        // new one — never orphan a streaming phone.
        val previous = trackingDeviceId
        if (previous != null && previous != target && ui.value.trackingActive) {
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
        trackingDeviceId = target
        // Replace any previous location listener (no stacking).
        trackingJob?.cancel()
        trackingJob = viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "") }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Location tracking",
                    message = "",
                    type = SignalType.location_start,
                    targetDeviceId = target,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { signalId ->
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent — waiting for the first GPS fix…",
                ) }
                observeStatus(signalId, SignalType.location_start)
                // v1.22.16 STUCK-AT-SENT DIAGNOSTIC. Field report: "Location
                // start dile signal sent hishebe thakei… location ashse na.
                // Network naki bug?" — the banner sat on "Sent — waiting…"
                // with NO way to tell a slow pickup from a dead phone, while
                // the map data itself proved the kid was streaming (its GPS
                // writes kept landing). After 25 s of the signal still being
                // "sent", probe the target's LAST heartbeat state and say
                // WHICH it is: online-but-pushing-slow, offline, or (the
                // exact reported case) already-tracking-while-the-status-
                // text-lags. One-shot read, no listener; the observeStatus
                // collector keeps owning every later status change.
                viewModelScope.launch {
                    kotlinx.coroutines.delay(STATUS_PROBE_MS)
                    val stillWaiting = observedSignalId == signalId &&
                        observedStatus == com.signal.receiver.model.SignalStatus.sent
                    if (!stillWaiting || !_ui.value.trackingActive) return@launch
                    val doc = runCatching {
                        app.firestoreRepository.peekDeviceStatus(target)
                    }.getOrNull()
                    val lastSeenMs = (doc?.get("lastSeen")
                        as? com.google.firebase.Timestamp)?.toDate()?.time ?: 0L
                    val ageMin = if (lastSeenMs > 0L)
                        ((System.currentTimeMillis() - lastSeenMs) / 60_000L).toInt() else null
                    // Is the kid's GPS ALREADY streaming? A fresh
                    // locationUpdatedAt while the START command sits unpicked
                    // means an older session is still live — the map above is
                    // real, only the status text is stuck.
                    val locFresh = _ui.value.targetLocationUpdatedAt > 0L &&
                        System.currentTimeMillis() - _ui.value.targetLocationUpdatedAt < 5 * 60_000L
                    val net = (doc?.get("net") as? String)?.takeIf { it.isNotBlank() }
                    val wifi = (doc?.get("wifi") as? String)?.takeIf { it.isNotBlank() }
                    val conn = listOfNotNull(net, wifi?.let { "Wi-Fi $it" }).joinToString(", ")
                        .ifBlank { "network unknown" }
                    val text = when {
                        locFresh ->
                            "Still “Sent” — but the other phone's GPS is ALREADY streaming: " +
                                "the map above is live (an older tracking session is running; " +
                                "the new command is just not answered yet). No action needed."
                        lastSeenMs <= 0L ->
                            "Still waiting — no heartbeat from the other phone at all. " +
                                "It may be off / out of network; the command is queued and " +
                                "will start its GPS the moment it reconnects."
                        ageMin != null && ageMin <= 2 ->
                            "Still waiting — the other phone is ONLINE (heartbeat just now, " +
                                "$conn) but has not picked the command up yet: its push " +
                                "channel is delayed or the app is dozing. It will start " +
                                "within a few minutes on its own."
                        else ->
                            "Still waiting — the other phone's last heartbeat was " +
                                "${ageMin ?: "?"} min ago ($conn): it is asleep or has no " +
                                "network. The command is queued; its GPS starts when it " +
                                "wakes (up to ~15 min)."
                    }
                    // Only speak if nothing newer happened while we probed.
                    if (observedSignalId == signalId &&
                        observedStatus == com.signal.receiver.model.SignalStatus.sent
                    ) {
                        _ui.update { it.copy(resultText = text, isError = false) }
                    }
                }
                _ui.update { it.copy(trackingActive = true) }
                app.firestoreRepository.getDeviceLocation(target).collect { loc ->
                    _ui.update { it.copy(
                        targetLat = loc["lat"] as? Double,
                        targetLng = loc["lng"] as? Double,
                        targetLocationUpdatedAt = (loc["updatedAt"] as? Long) ?: 0L
                    ) }
                }
            }.onFailure { t ->
                trackingDeviceId = null
                _ui.update { it.copy(
                    sending = false, isError = true,
                    resultText = "Failed to start tracking: ${t.message}",
                ) }
            }
        }
    }

    fun stopTracking() {
        // v1.22.13 (audit): the same-device branch used to route through
        // send(), which silently no-ops while another signal is in flight —
        // the STOP was dropped, the UI said "stopped", and the kid kept
        // streaming GPS for up to its 60-minute session cap. Send the STOP
        // DIRECTLY (never droppable) and only clear the local session when
        // the kid actually got it; on failure the session stays up so the
        // owner can simply tap STOP again.
        val activeOn = trackingDeviceId
        val current = ui.value.targetDeviceId
        val stopTarget = activeOn ?: current.takeIf { it.isNotBlank() }
        if (stopTarget == null) {
            trackingDeviceId = null
            trackingJob?.cancel()
            trackingJob = null
            _ui.update { it.copy(trackingActive = false, targetLat = null, targetLng = null) }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(sending = true, isError = false, resultText = "Sending stop…") }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Stop location tracking",
                    message = "",
                    type = com.signal.receiver.model.SignalType.location_stop,
                    targetDeviceId = stopTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess {
                trackingDeviceId = null
                trackingJob?.cancel()
                trackingJob = null
                _ui.update { it.copy(
                    sending = false, trackingActive = false,
                    targetLat = null, targetLng = null,
                    resultText = "Tracking stopped — the other phone ends its GPS session.",
                ) }
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isError = true,
                    resultText = "STOP failed to send (${t.message}) — the other phone may " +
                        "still be streaming. Tap Stop again.",
                ) }
            }
        }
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
    /** Doc-key dedupe "{sid}:{seq}" — seq numbers restart per retry signal.
     *  v1.23.12 (audit H1): CONCURRENT set — it was a plain HashSet mutated
     *  from the Firestore snapshot-listener thread while the Main thread
     *  cleared it at end-of-stream (lost dedupe → double playback; a
     *  theoretical CME besides). */
    private val liveSeenDocs: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** v1.21.5 (audit N3): the live session's reorder buffers, by signal id —
     *  flushed at end-of-stream so a tail behind a lost chunk is neither
     *  lost playback nor a leaked chunk doc. */
    private val liveReorderers = mutableMapOf<String, ChunkReorderer>()

    /** v1.19.10: idle-finish watchdog — restarted on every chunk doc that
     *  lands; when it fires, data was flowing and has gone silent → the
     *  stream finished (max length) or the phone went offline. */
    @Volatile private var liveIdleJob: Job? = null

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

    // v1.23.33 (audit M-08): the queue drains at PLAYBACK rate (real time).
    // A hostile or buggy kid sending faster than that used to grow it
    // without bound — owner-side OOM. Queued PCM is now capped at ~60 s of
    // 8 kHz 16-bit mono; overflow drops the OLDEST audio (live monitoring
    // wants the RECENT end) and says so honestly on screen.
    private var livePcmQueuedBytes = 0L
    private var livePcmDroppedBytes = 0L
    // v1.23.33 (audit M-10): live-session field mutations are now confined
    // behind one monitor (+ @Volatile for cross-thread readers). The IO
    // consumer (chunk arrival: pump start, idle re-arm, sample-rate parse)
    // and the Main thread (stop button / onCleared: cancels) used to
    // interleave freely — double-pumped AudioTracks and idle watchdogs that
    // nothing could ever cancel again.
    private val liveLock = Any()
    @Volatile private var livePump: Job? = null
    @Volatile private var liveSampleRate = 8000
    @Volatile private var liveTrack: android.media.AudioTrack? = null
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

        liveWakeJob?.cancel()
        cancelLiveJobs()
        _liveAudioChunks.value = 0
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
                                "${Constants.WAKE_RETRY_MAX_PUSHES} sent (a deeply " +
                                "sleeping phone can take a couple of minutes)…",
                    ),
                ) }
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
                    _ui.update { it.copy(
                        sending = false,
                        live = _ui.value.live.copy(
                            statusText = "The phone did not pick up any of the " +
                                "${Constants.WAKE_RETRY_MAX_PUSHES} wake commands — it is deeply " +
                                "frozen, offline, or was swiped away. If it wakes up late the " +
                                "stream can still start on its own; otherwise open the app " +
                                "once on that phone, tap STOP LIVE, and try again.",
                        ),
                    ) }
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
                try {
                    app.firestoreRepository.observeLiveChunks(
                        signalId,
                        onChunk = { seq, chunkKind, data ->
                            // Dedupe by sid+seq — seq restarts on every retry signal.
                            if (!liveSeenDocs.add("$signalId:$seq")) return@observeLiveChunks
                            for (ordered in reorderer.offer(seq, chunkKind, data)) {
                                pipe.trySend(ordered)
                            }
                        },
                        onError = { },
                    ).collect { /* events arrive via onChunk */ }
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
        // stopLiveAudio() already released the AudioTrack and cleared the
        // queue, and pumpLiveAudio would have built a fresh track to play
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
            delay(Constants.LIVE_IDLE_FINISH_MS)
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
        val plainBytes = PayloadCrypto.decodePayload(data)
            ?: return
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
        } else {
            // WAV in, raw PCM out; playback stays gapless even
            // against an older receiver that still sends 5 s chunks.
            // (the chunk COUNT is bumped by pumpLiveAudio when the chunk is
            // PLAYED, not when merely received — see _liveAudioChunks.)
            val pcm = wavToPcm(plainBytes) ?: return
            var overflowNote: String? = null
            synchronized(livePcmLock) {
                livePcmQueuedBytes += pcm.size
                livePcmQueue.addLast(pcm)
                while (livePcmQueuedBytes > LIVE_PCM_MAX_BYTES && livePcmQueue.size > 1) {
                    val dropped = livePcmQueue.removeFirst()
                    livePcmQueuedBytes -= dropped.size
                    livePcmDroppedBytes += dropped.size
                }
                if (livePcmDroppedBytes >= LIVE_PCM_DROP_NOTICE_BYTES) {
                    overflowNote =
                        "audio lost in transit (~" + (livePcmDroppedBytes / 16_000) +
                            " s) — sender outrunning playback"
                    livePcmDroppedBytes = 0L
                }
            }
            pumpLiveAudio()
            _ui.update {
                it.copy(live = it.live.copy(phase = "live", statusText = overflowNote ?: ""))
            }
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
                                    delay(Constants.LIVE_DELIVERED_NO_DATA_MS)
                                    val st = _ui.value.live
                                    if (st.active && st.phase == "delivered" &&
                                        liveSeenDocs.isEmpty()
                                    ) {
                                        _ui.update { it.copy(
                                            isError = true,
                                            resultText = "The phone picked the " +
                                                "command up but no stream data arrived " +
                                                "within 2 minutes — the stream died on " +
                                                "that phone (deep freeze or its uploads " +
                                                "were refused). Try again; if it repeats, " +
                                                "update the app on that phone.",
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
            // v1.22.25 (audit 2.3): a corrupted chunk header can carry a
            // negative length — `off += 8 + len + (len and 1)` then stalls
            // (len == -8) or runs backwards, and the parser spins forever
            // on the caller's thread. Bail to the graceful null path.
            if (len < 0) return null
            // Chunk DATA starts at off+8; fmt layout (16-byte PCM form):
            // audioFormat@+0, channels@+2, sampleRate@+4, bitsPerSample@+14.
            when (id) {
                "fmt " -> if (len >= 16 && off + 24 <= bytes.size) {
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
        // v1.23.33 (audit M-10): check-then-launch and the stop-side cancel
        // are now serialized on [liveLock] — a stop that raced the launch
        // used to leave a SECOND, unstoppable pump holding a brand-new
        // AudioTrack nobody could release.
        synchronized(liveLock) {
            if (livePump?.isActive == true) return
            livePump = viewModelScope.launch(Dispatchers.IO) {
            // v1.23.33 (M-10): the stop button may have won the race while
            // this coroutine was queued — never start a dead session's pump.
            if (!_ui.value.live.active) return@launch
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
                    val next = synchronized(livePcmLock) {
                        livePcmQueue.removeFirstOrNull()?.also { livePcmQueuedBytes -= it.size }
                    } ?: break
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
                    // v1.23.32 (audit H-17): the per-chunk counter rides its
                    // own StateFlow — the old whole-UiState copy here
                    // recomposed the entire SenderScreen at the audio chunk
                    // cadence just to repaint one "chunks played" number.
                    _liveAudioChunks.update { it + 1 }
                }
            } catch (_: Exception) {
                // Track released mid-write (STOP LIVE) — quiet exit.
            }
            }
        }
    }

    /** Stop live-audio playback and release the track (stream end / VM clear). */
    private fun stopLiveAudio() {
        // v1.23.33 (audit M-10): serialized with pumpLiveAudio's
        // check-then-launch (see there).
        synchronized(liveLock) {
            livePump?.cancel()
            livePump = null
        }
        synchronized(livePcmLock) {
            livePcmQueue.clear()
            livePcmQueuedBytes = 0L
            livePcmDroppedBytes = 0L
        }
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
        _ui.update { it.copy(speakerOn = speakerOn) }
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
        _ui.update { it.copy(
            rt = cur.copy(
                checking = true, checkOk = null, checkText =
                "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES})…",
            )
        ) }
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, RealtimeService.KIND_CHECK, SignalType.rt_check)) {
                _ui.update { it.copy(
                    rt = _ui.value.rt.copy(
                        checking = false, checkOk = false,
                        checkText = "Check failed — network problem. Try again.",
                    )
                ) }
                return@launch
            }
            // v1.22.25 (audit 2.1): the user may have tapped STOP while the
            // session doc was still being created — rtStop() found rtClient
            // == null and did nothing. Do not start a session nobody is
            // waiting for; delete the doc so the wake signal that already
            // left dead-ends at the kid instead of waking it into a timeout.
            if (!_ui.value.rt.active && !_ui.value.rt.checking) {
                runCatching { RealtimeSignaling.deleteSession(sid) }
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
        _ui.update { it.copy(
            rt = RtUiState(active = true, kind = kind, phase = "connecting",
                cameraSide = when (kind) {
                    RealtimeService.KIND_CAMERA, RealtimeService.KIND_CAM_AUDIO -> "front"
                    RealtimeService.KIND_BACK_CAMERA -> "back"
                    else -> ""
                },
                statusText = "Waking the other phone (push 1/${Constants.WAKE_RETRY_MAX_PUSHES}) " +
                    "and connecting directly…")
        ) }
        viewModelScope.launch {
            val sid = newRtSessionId()
            if (!rtSetupOk(sid, kind, type)) {
                clearRtFrame()
                _ui.update { it.copy(
                    rt = RtUiState(active = false, checkText = _ui.value.rt.checkText,
                        checkOk = _ui.value.rt.checkOk)
                ) }
                _ui.update { it.copy(
                    resultText = "Could not start the realtime $label — network problem. Try again.",
                    isError = true
                ) }
                return@launch
            }
            // v1.22.25 (audit 2.1): cancelled while the session doc was being
            // created (rtStop found rtClient == null and did nothing) — tear
            // the doc down quietly instead of starting an unstoppable session.
            if (!_ui.value.rt.active && !_ui.value.rt.checking) {
                clearRtFrame()
                runCatching { RealtimeSignaling.deleteSession(sid) }
                return@launch
            }
            // v1.13.0: set the moment the kid's offer arrives ("negotiating")
            // or the session ends — the cold-wake loop stops pushing then.
            val phoneAnswered = java.util.concurrent.atomic.AtomicBoolean(false)
            // v1.22.17 OLD-KID DETECTOR: a v1.22.15+ kid ALWAYS sends a
            // caminfo report at capture start (queued until the data channel
            // opens, so it can only be late if the channel itself was late —
            // and then there would be no video either). A live camera session
            // with video flowing but NO caminfo after 10 s means the kid runs
            // a pre-v1.22.15 app: it ignores WIDE VIEW (the 8 s timeout)
            // AND still uses the old cropped camera picker. Named on screen
            // instead of failing silently — "wide kaj kore na" answered in
            // one glance. One check per session; a late caminfo clears the
            // warning (see onCameraInfo).
            val oldKidCheckFired = java.util.concurrent.atomic.AtomicBoolean(false)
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
                                    // v1.23.6: the quiet card-vanish is over.
                                    // A session ended BY THE OTHER SIDE now
                                    // leaves its reason on screen (the kid's
                                    // autopsy stopReason rides the phase
                                    // message — RealtimeClient doc observer).
                                    // The owner's own STOP never reaches this
                                    // branch (stop(byOwner = true) fires no
                                    // phase), and an empty message keeps the
                                    // previous resultText untouched.
                                    val endedText = message.trim()
                                    cur.copy(
                                        rt = RtUiState(checkOk = r.checkOk, checkText = r.checkText)
                                            .let { it.copy(statusText = "") },
                                        resultText = if (endedText.isNotEmpty()) endedText else cur.resultText,
                                        isError = false,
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
                    // v1.22.17: video is flowing — arm the ONE old-kid check
                    // for camera kinds (only they have a video track). Fire
                    // once per session, 10 s later, and only name the problem
                    // if caminfo still has not arrived by then.
                    if (oldKidCheckFired.compareAndSet(false, true)) {
                        val k = _ui.value.rt.kind
                        if (k == RealtimeService.KIND_CAM_AUDIO ||
                            k == RealtimeService.KIND_CAMERA ||
                            k == RealtimeService.KIND_BACK_CAMERA
                        ) {
                            viewModelScope.launch {
                                kotlinx.coroutines.delay(10_000L)
                                val cur = _ui.value.rt
                                if (cur.active && cur.phase == "live" &&
                                    cur.cameraInfo.isBlank()
                                ) {
                                    _ui.update { c ->
                                        val r2 = c.rt
                                        if (!r2.active || !r2.cameraInfo.isBlank()) c
                                        else c.copy(
                                            rt = r2.copy(
                                                statusText = "The other phone's app is OLD " +
                                                    "(pre-v1.22.15) — it ignores WIDE VIEW and uses " +
                                                    "the old cropped camera view. Install the latest " +
                                                    "APK on THAT phone."
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // v1.22.20 SMOOTH VIDEO / WHOSE NETWORK: the kid's 5 s
                // uplink report (level + "up=…|bw=…|rtt=…"). Combined with
                // onLocalNet below, this is the "whose network is bad"
                // verdict the owner reads on screen: clean arrival here +
                // weak kid uplink = camera phone's net.
                // v1.22.21: the report may also carry "|via=relay|direct"
                // (the kid's read of the selected candidate pair — the
                // same pair this phone's own onLocalNet reads from the
                // other end; either landing first sets the path verdict).
                override fun onRemoteNet(level: String, detail: String) {
                    val via = viaFromDetail(detail)
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        cur.copy(
                            rt = r.copy(
                                netKidLevel = level, netKidText = detail,
                                netViaRelay = via ?: r.netViaRelay,
                            )
                        )
                    }
                }

                // v1.22.20: THIS phone's own arrival quality every 5 s
                // (inbound loss / freezes / decode fps) — loss on arrival
                // names THIS phone's side; a soft-but-continuous picture
                // stays the kid's report to make. v1.22.21: the detail also
                // carries this phone's OWN path verdict ("|via=…" from the
                // selected candidate pair) — the DIRECT / TURN RELAY badge
                // on screen.
                override fun onLocalNet(level: String, detail: String) {
                    val via = viaFromDetail(detail)
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        cur.copy(
                            rt = r.copy(
                                netOwnLevel = level, netOwnText = detail,
                                netViaRelay = via ?: r.netViaRelay,
                            )
                        )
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

                // v1.22.15 WIDE VIEW: the kid applied / refused the live
                // full-sensor capture toggle. state "on" = the snapshot's
                // whole area, "off" = normal mode, "failed" = honest reason
                // (session keeps the previous mode).
                override fun onCameraWide(state: String, detail: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        when (state) {
                            "on" -> cur.copy(
                                rt = r.copy(
                                    wideOn = true, widePending = false,
                                    statusText = "WIDEST VIEW ON ($detail) — the camera's " +
                                        "full sensor area, the same view a snapshot takes. " +
                                        "The small card and FULLSCREEN both show this " +
                                        "whole area."
                                )
                            )
                            "off" -> cur.copy(
                                rt = r.copy(
                                    wideOn = false, widePending = false,
                                    // v1.22.19: "Normal view" was the misleading
                                    // word — the field report read a cropped
                                    // card as a view-size bug because "normal"
                                    // sounded healthy. The caminfo that follows
                                    // milliseconds later refines this line with
                                    // the kid's ;fov= verdict (see onCameraInfo).
                                    statusText = "Wide view OFF ($detail) — tap " +
                                        "WIDE VIEW any time for the full sensor area."
                                )
                            )
                            else -> cur.copy(
                                rt = r.copy(
                                    widePending = false,
                                    statusText = "Wide view not possible on that phone ($detail)."
                                )
                            )
                        }
                    }
                }

                // v1.22.15: the kid's camera-mode report — shown under the
                // video so a "still cropped?" report is answerable from
                // the screen alone (capture mode, native readout, wide).
                // v1.22.17: its arrival also RETRACTS the old-kid warning —
                // caminfo exists exactly when the kid runs v1.22.15+.
                // v1.22.18 THE FRONT-WIDE FIX: caminfo is now the SOURCE OF
                // TRUTH for the wide state. v1.22.17 auto-wide silently put
                // the KID into wide at session start (front camera: 4:3
                // 8 MP readout, fps gate passed), but the OWNER's wideOn
                // stayed false — the button honestly said "WIDE VIEW: OFF",
                // the user tapped it, and the kid TOGGLED WIDE OFF (the
                // field report: "front e wide hoy na"). The back camera
                // never auto-wides (its 3000x3000 readout is 1:1 — the
                // aspect gate fails), so its first tap really turned wide
                // ON ("pisone wide hoy") — the exact asymmetry reported.
                // Parsing wide=on/off here syncs EVERY path: session-start
                // auto-wide, the flip (each lens re-picks its mode) and the
                // manual toggle's own caminfo refresh.
                override fun onCameraInfo(info: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        val cleanStatus = if (
                            r.statusText.startsWith("The other phone's app is OLD")
                        ) "" else r.statusText
                        val wideNow = info
                            .split(";")
                            .firstOrNull { it.startsWith("wide=") }
                            ?.removePrefix("wide=")
                        val synced = when (wideNow) {
                            "on" -> r.copy(wideOn = true, widePending = false)
                            "off" -> r.copy(wideOn = false, widePending = false)
                            else -> r
                        }
                        // v1.22.19 CROP VERDICT: the kid appends ";fov=full|crop"
                        // to every caminfo (absent on pre-v1.22.19 kids -> null,
                        // badge hidden). false = the current mode is a suspected
                        // center crop — the field report compared FULLSCREEN
                        // (wide on, whole room) with the small card (wide off,
                        // edges cut) and read the difference as a view-SIZE bug;
                        // the badge + refined status line make the truth visible
                        // on the screen alone.
                        val fovTok = info
                            .split(";")
                            .firstOrNull { it.startsWith("fov=") }
                            ?.removePrefix("fov=")
                        val fovFull = when (fovTok) {
                            "full" -> true
                            "crop" -> false
                            else -> null
                        }
                        // Upgrade ONLY our own "Wide view OFF" line once the
                        // verdict proves the edges are really cut — flip /
                        // timeout / old-kid messages are never touched.
                        val status = if (
                            fovFull == false && synced.statusText.startsWith("Wide view OFF")
                        ) {
                            "⚠ CROPPED view — the picture's edges are cut off. " +
                                "Tap WIDE VIEW for the FULL area."
                        } else cleanStatus
                        cur.copy(
                            rt = synced.copy(
                                cameraInfo = info,
                                fovFull = fovFull,
                                statusText = status,
                            )
                        )
                    }
                }

                // v1.22.18 HONEST FRAME METER: the camera's REAL output for
                // the current mode — displayed next to the requested mode so
                // a silently cropping/scaling camera driver is visible from
                // the owner's screen alone.
                override fun onCameraActual(info: String) {
                    _ui.update { cur ->
                        val r = cur.rt
                        if (!r.active) return@update cur
                        cur.copy(rt = r.copy(cameraActual = info))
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
            _ui.update { it.copy(
                rt = r.copy(
                    statusText = "Camera switch not sent — the live link's control channel is not open."
                )
            ) }
            return
        }
        _ui.update { it.copy(
            rt = r.copy(
                flipPending = true,
                flipAck = false,
                statusText = "Asking the other phone to switch camera…"
            )
        ) }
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
                    _ui.update { it.copy(
                        rt = cur.copy(
                            flipPending = false,
                            statusText = "No answer to the camera-switch request — the other " +
                                "phone may be on an older version (needs v1.20.0+)."
                        )
                    ) }
                    return@launch
                }
            }
            val cur = _ui.value.rt
            if (cur.flipPending) {
                _ui.update { it.copy(
                    rt = cur.copy(
                        flipPending = false,
                        statusText = "The camera switch is taking unusually long on the other " +
                            "phone (slow camera re-open). If the view does not change in a " +
                            "moment, tap FLIP again."
                    )
                ) }
            }
        }
    }

    /**
     * v1.22.15 WIDE VIEW: ask the kid (over the live data channel) to
     * toggle its camera capture between the normal mode and the sensor's
     * FULL readout — the mode the still-photo pipeline uses. This is the
     * owner-side control for HALs that center-crop every listed "video"
     * mode (four field reports on the kid phone: 1280x960, 1920x1080 and
     * 1600x1200 were ALL crops while the snapshot showed the whole area).
     * The kid replies camwide:on/off/camwide_failed:; an 8 s honest
     * timeout covers a pre-v1.22.15 kid that ignores the message.
     */
    fun rtToggleWideView() {
        val r = _ui.value.rt
        if (!r.active || r.phase != "live" || r.widePending) return
        if (r.kind != RealtimeService.KIND_CAM_AUDIO &&
            r.kind != RealtimeService.KIND_CAMERA &&
            r.kind != RealtimeService.KIND_BACK_CAMERA
        ) return
        val client = rtClient ?: return
        if (!client.toggleWideView()) {
            _ui.update { it.copy(
                rt = r.copy(
                    statusText = "Wide view not sent — the live link's control channel is not open."
                )
            ) }
            return
        }
        _ui.update { it.copy(
            rt = r.copy(
                widePending = true,
                statusText = "Asking the other phone to switch its camera view…"
            )
        ) }
        viewModelScope.launch {
            var waited = 0L
            while (waited < 8_000L) {
                kotlinx.coroutines.delay(1_000L)
                waited += 1_000L
                if (!_ui.value.rt.widePending) return@launch
            }
            val cur = _ui.value.rt
            if (cur.widePending) {
                _ui.update { it.copy(
                    rt = cur.copy(
                        widePending = false,
                        statusText = "No answer to the wide-view request — the other " +
                            "phone's app is OLDER than v1.22.15 and ignores WIDE VIEW. " +
                            "Install the latest APK on THAT (kid) phone, then try again."
                    )
                ) }
            }
        }
    }

    /** v1.22.15: clear the pinned LAST COMMAND bar (its new ✕). The bar
     * is pure status text — the underlying command keeps running; the
     * next phase update simply re-shows it. */
    fun clearResultText() {
        _ui.update { it.copy(resultText = "", isError = false) }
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
            // v1.22.25 (audit 2.2): the owner stopped the session while the
            // kid had not answered — keep pushing would wake the kid into a
            // session that no longer exists. ScreenControlViewModel's loop
            // has had exactly this guard since birth; this one now matches.
            if (!_ui.value.rt.active && !_ui.value.rt.checking) return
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
                _ui.update { it.copy(
                    rt = if (r.active) r.copy(
                        statusText = "Still waking the other phone — push $pushes/" +
                            "${Constants.WAKE_RETRY_MAX_PUSHES} sent (a deeply sleeping " +
                            "phone can take a couple of minutes; this keeps trying)…"
                    ) else r.copy(
                        checkText = "Still waking the other phone — push $pushes/" +
                            "${Constants.WAKE_RETRY_MAX_PUSHES} sent…"
                    )
                ) }
            }
        }
    }

    /** Total no-answer budget: last push + the standard response window. */
    private fun rtWakeBudgetMs(): Long =
        (Constants.WAKE_RETRY_MAX_PUSHES - 1) * Constants.WAKE_RETRY_INTERVAL_MS +
            Constants.RT_CHECK_TIMEOUT_MS

    /** v1.22.21 PATH VERDICT: pull the "via=" member out of either side's
     *  5 s report detail ("up=310|bw=350|…|via=relay"). Both halves of the
     *  session read the SAME selected candidate pair (this phone via its
     *  inbound stats, the kid via its netinfo text), so the two agree; a
     *  report without the member (old app / stats gap) returns null and
     *  the last known verdict stands — never guessed at. */
    private fun viaFromDetail(detail: String): Boolean? = when {
        detail.contains("via=relay") -> true
        detail.contains("via=direct") -> false
        else -> null
    }

    // =====================================================================
    // v1.7.4 APP USAGE — remote app-usage report (Usage access on the kid)
    // =====================================================================

    /** Send the usage_report command and watch for the result. */
    fun requestUsageReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (ui.value.sending || ui.value.isRequestingUsage) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "",
                isRequestingUsage = true, usageApps = emptyList(),
            ) }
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
                        _ui.update { it.copy(
                            sending = false, isRequestingUsage = false,
                            usageApps = entries,
                            resultText = "Recovered the app-usage report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalUsageField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.update { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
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
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the usage report...",
                ) }
                observeUsageResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isError = true, isRequestingUsage = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    private fun observeUsageResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalUsage(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeUsageReport(payload)
                    }
                    if (entries != null) {
                        _ui.update { it.copy(
                            isRequestingUsage = false,
                            usageApps = entries,
                            resultText = "Usage report received (cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalUsageField(signalId)
                        }
                    } else {
                        _ui.update { it.copy(
                            isRequestingUsage = false, isError = true,
                            resultText = "Usage report received but could not be decoded.",
                        ) }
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
                            _ui.update { it.copy(
                                isRequestingUsage = false, isError = true,
                                resultText = usageFailureText(reason),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting: hint at 60 s, spinner off at 10 min. The
        // collectors above stay attached — a report that lands late still
        // displays and wipes its cloud copy.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(REPORT_HINT_MS)
            if (_ui.value.isRequestingUsage) {
                _ui.update { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingUsage) {
                _ui.update { it.copy(
                    sending = false, isRequestingUsage = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                ) }
            }
        }
    }

    /** v1.10.7: human "when" for a recovered report — v1.22.7: moved to
     *  SenderVmDecoders.kt (pure). */

    // =====================================================================
    // v1.9.0 REMOTE SCREEN LOCK — device-admin lockNow() on the kid phone
    // =====================================================================

    /** Lock the other phone's screen RIGHT NOW (needs the device admin that
     *  was activated during that phone's setup). Instant, no trampoline. */
    fun lockNow() {
        if (ui.value.targetDeviceId.isBlank()) return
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
                            this.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = lockFailureText(reason),
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Lock command expired (phone unreachable).",
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isSendingLock) {
                _ui.update { it.copy(
                    sending = false, isSendingLock = false,
                    resultText = "Lock command sent earlier got no answer for 10 min — it stays queued and applies when the phone returns.",
                ) }
            }
            gate.cancel()
        }
    }

    /** Reason-aware failure text for the remote LOCK — v1.22.7: moved to
     *  SenderVmDecoders.kt (pure). */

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
                app.firestoreRepository.sendSignal(
                    title = "Set new unlock PIN",
                    message = pin,
                    type = SignalType.set_password,
                    targetDeviceId = _ui.value.targetDeviceId,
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
                            this.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = pinFailureText(reason),
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "PIN command expired (phone unreachable).",
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isSendingPin) {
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
                            this.cancel()
                        }
                        SignalStatus.failed -> {
                            _ui.update { it.copy(
                                resultText = wipeFailureText(reason),
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        SignalStatus.expired -> {
                            _ui.update { it.copy(
                                resultText = "Wipe command expired (phone unreachable).",
                                isError = true,
                            ) }
                            this.cancel()
                        }
                        else -> Unit
                    }
                }
        }

        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isWiping) {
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
    // v1.9.0 CALLS + SMS report (who called / texted the kid phone)
    // =====================================================================

    /** Send the callsms_report command and watch for the result. */
    fun requestCallsSmsReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (ui.value.sending || ui.value.isRequestingCalls) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "",
                isRequestingCalls = true, callEntries = emptyList(), smsEntries = emptyList(),
            ) }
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
                        _ui.update { it.copy(
                            sending = false, isRequestingCalls = false,
                            callEntries = decoded.first, smsEntries = decoded.second,
                            resultText = "Recovered the calls + SMS report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalCallsField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.update { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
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
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the calls + SMS report...",
                ) }
                observeCallsSmsResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isError = true, isRequestingCalls = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    private fun observeCallsSmsResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalCalls(signalId).collect { payload ->
                if (payload != null) {
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeCallsSmsReport(payload)
                    }
                    if (decoded != null) {
                        _ui.update { it.copy(
                            isRequestingCalls = false,
                            callEntries = decoded.first,
                            smsEntries = decoded.second,
                            resultText = "Calls + SMS report received (cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalCallsField(signalId)
                        }
                    } else {
                        _ui.update { it.copy(
                            isRequestingCalls = false, isError = true,
                            resultText = "Calls + SMS report received but could not be decoded.",
                        ) }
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
                            _ui.update { it.copy(
                                isRequestingCalls = false, isError = true,
                                resultText = callsSmsFailureText(reason),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(REPORT_HINT_MS)
            if (_ui.value.isRequestingCalls) {
                _ui.update { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingCalls) {
                _ui.update { it.copy(
                    sending = false, isRequestingCalls = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                ) }
            }
        }
    }

    /** Encrypted payload -> (calls, sms) rows — v1.22.7: moved to
     *  SenderVmDecoders.kt (pure). */

    // =====================================================================
    // v1.9.0 NOTIFICATIONS report (WhatsApp / Messenger / everything)
    // =====================================================================

    // =====================================================================
    // v1.23.0 AUTOMATIC CALL RECORDER — owner side.
    //
    // The feature is a fully separate module (calls/rec/*); this ViewModel
    // only wires its UI state: an automatic receive pass on open (the
    // "owner phone receives as soon as it has internet" half of the spec),
    // the on/off toggle for the SELECTED phone, and the local
    // play / save-to-phone / delete actions on received recordings.
    // =====================================================================

    /** Auto pass on open: receive + save every cloud recording, then wipe
     *  the cloud copies. Manual SYNC runs the exact same code. */
    fun syncCallRecordings(manual: Boolean = false) {
        if (ui.value.callRecSyncing) return
        if (!manual && ui.value.callRecs.isNotEmpty()) {
            // Something local already — one auto pass per app session is
            // plenty (manual SYNC always re-runs).
        }
        viewModelScope.launch {
            _ui.update { it.copy(callRecSyncing = true) }
            runCatching {
                val res = com.signal.receiver.calls.rec.CallRecSync.syncOnce(app)
                _ui.update { it.copy(
                    callRecSyncing = false,
                    callRecCloudWaiting = res.waiting,
                    callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
                    resultText = if (manual || res.received > 0 || res.cleanedOnly > 0) {
                        "Call recordings: received ${res.received}, cleaned ${res.cleanedOnly}" +
                            (if (res.waiting > 0) ", ${res.waiting} still uploading/waiting" else "") +
                            (if (res.decodeFailures > 0) ", ${res.decodeFailures} could not be decrypted" else "") +
                            "."
                    } else _ui.value.resultText,
                    isError = false,
                ) }
            }.onFailure {
                _ui.update { it.copy(
                    callRecSyncing = false,
                    resultText = "Call recording sync failed: ${it.message ?: "unknown error"}",
                    isError = true,
                ) }
            }
        }
    }

    /** Toggle call recording for ONE kid phone: device-doc field (source of
     *  truth, survives an offline kid) + the callrec_toggle signal (instant
     *  effect when the phone is reachable). */
    fun toggleCallRec(deviceId: String, on: Boolean) {
        if (deviceId.isBlank() || ui.value.callRecToggling) return
        viewModelScope.launch {
            _ui.update { it.copy(callRecToggling = true, isError = false) }
            val fieldOk = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDeviceCallRecOn(deviceId, on)
                }
            }.getOrNull()?.isSuccess == true
            val signalOk = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Call recording",
                        message = if (on) "on" else "off",
                        type = SignalType.callrec_toggle,
                        targetDeviceId = deviceId,
                    )
                }
            }.getOrNull()?.isSuccess == true
            _ui.update { it.copy(
                callRecToggling = false,
                resultText = when {
                    fieldOk || signalOk ->
                        if (on) "Call recording turned ON for that phone — every call is recorded from its next call onward."
                        else "Call recording turned OFF for that phone."
                    else -> "Could not toggle call recording — check your connection and try again."
                },
                isError = !(fieldOk || signalOk),
            ) }
        }
    }

    /** Owner's explicit local delete (the cloud copy is already gone once
     *  received — this only removes this phone's vault entry + audio). */
    fun deleteCallRecording(recId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = com.signal.receiver.calls.rec.OwnerCallRecStore.delete(app, recId)
            _ui.update { it.copy(
                callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
                resultText = if (ok) "Recording deleted from this phone."
                else "Could not delete that recording.",
                isError = !ok,
            ) }
        }
    }

    /** "Save to phone": export one recording into the public Music library
     *  (Music/Call Recordings) so it survives as an ordinary audio file. */
    fun exportCallRecording(recId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val owned = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app)
                .firstOrNull { it.recId == recId }
            if (owned == null) {
                _ui.update { it.copy(
                    resultText = "That recording is no longer on this phone.",
                    isError = true,
                ) }
                return@launch
            }
            val uri = com.signal.receiver.calls.rec.OwnerCallRecStore.exportToMusic(app, owned)
            _ui.update { it.copy(
                resultText = if (uri != null)
                    "Saved to Music / Call Recordings — it now behaves like any ordinary audio file."
                else "Could not save that recording to the phone's Music library.",
                isError = uri == null,
            ) }
        }
    }

    /** Send the notif_report command and watch for the result. */
    fun requestNotifReport() {
        if (ui.value.targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (ui.value.sending || ui.value.isRequestingNotif) return
        viewModelScope.launch {
            _ui.update { it.copy(
                sending = true, isError = false, resultText = "",
                isRequestingNotif = true, notifEntries = emptyList(),
            ) }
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
                        _ui.update { it.copy(
                            sending = false, isRequestingNotif = false,
                            notifEntries = entries,
                            resultText = "Recovered the notification report " +
                                formatReportAge(previous.deliveredAtMs, previous.createdAtMs) +
                                " (it arrived while nobody was watching — cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalNotifField(previous.signalId)
                        }
                        return@launch
                    }
                } else if (System.currentTimeMillis() - previous.createdAtMs < 10 * 60_000L) {
                    _ui.update { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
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
                _ui.update { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the notification report...",
                ) }
                observeNotifResult(signalId)
            }.onFailure { t ->
                _ui.update { it.copy(
                    sending = false, isError = true, isRequestingNotif = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    private fun observeNotifResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        viewModelScope.launch(gate) {
            app.firestoreRepository.observeSignalNotif(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeNotifReport(payload)
                    }
                    if (entries != null) {
                        _ui.update { it.copy(
                            isRequestingNotif = false,
                            notifEntries = entries,
                            resultText = "Notification report received (cloud copy deleted).",
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalNotifField(signalId)
                        }
                    } else {
                        _ui.update { it.copy(
                            isRequestingNotif = false, isError = true,
                            resultText = "Notification report received but could not be decoded.",
                        ) }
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
                            _ui.update { it.copy(
                                isRequestingNotif = false, isError = true,
                                resultText = notifFailureText(reason),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(REPORT_HINT_MS)
            if (_ui.value.isRequestingNotif) {
                _ui.update { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.isRequestingNotif) {
                _ui.update { it.copy(
                    sending = false, isRequestingNotif = false,
                    resultText = "No pickup after 10 min — the other phone is offline " +
                        "right now. The report will be recovered automatically the " +
                        "next time you tap this button.",
                ) }
            }
        }
    }

    /** Encrypted payload -> notification rows + its failure text —
     *  v1.22.7: both moved to SenderVmDecoders.kt (pure). */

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
        val gate = newGate()
        filesJob = gate

        viewModelScope.launch(gate) {
            _ui.update { it.copy(
                files = _ui.value.files.copy(
                    active = true, requesting = true, isError = false,
                    statusText = "Sending the folder request…",
                ),
            ) }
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
                    _ui.update { it.copy(
                        files = _ui.value.files.copy(
                            requesting = true,
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    observeFileListing(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.update { it.copy(
                            files = _ui.value.files.copy(
                                requesting = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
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

    /**
     * v1.23.4: flip the file browser's ordering (owner request: "notungulo
     * prothome ashbe — erokom filter korar option rakho"). Purely LOCAL:
     * the already-received listing is re-sorted instantly — no signal is
     * sent, nothing is re-downloaded, the kid phone is not touched.
     */
    fun setFileSort(mode: FileSortMode) {
        val f = _ui.value.files
        if (f.sortMode == mode) return
        _ui.update { it.copy(
            files = f.copy(
                sortMode = mode,
                entries = sortFileEntries(f.entries, mode),
            ),
        ) }
    }

    /** Close the file manager (listeners die with the gate in onCleared). */
    fun closeFileManager() {
        filesJob?.cancel()
        filesJob = null
        _ui.update { it.copy(files = FileBrowserUiState()) }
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
                        _ui.update { it.copy(
                            files = _ui.value.files.copy(
                                active = true, requesting = false, isError = false,
                                path = listing.path,
                                root = listing.root,
                                // v1.23.4: sort into the owner's chosen
                                // order (NEWEST by default) — the kid may be
                                // an OLD app sending alphabetical order.
                                entries = sortFileEntries(
                                    listing.entries, _ui.value.files.sortMode,
                                ),
                                total = listing.total,
                                truncated = listing.truncated,
                                statusText = "",
                            ),
                        ) }
                    } else {
                        _ui.update { it.copy(
                            files = _ui.value.files.copy(
                                requesting = false, isError = true,
                                statusText = "Listing received but could not be decoded.",
                            ),
                        ) }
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
                            _ui.update { it.copy(
                                files = _ui.value.files.copy(
                                    requesting = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // Honest waiting hints (same pacing as the reports).
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(REPORT_HINT_MS)
            if (_ui.value.files.requesting && gate.isActive) {
                _ui.update { it.copy(
                    files = _ui.value.files.copy(
                        statusText = "Still waiting — the other phone has not picked " +
                            "this up yet (offline, dozing, or its push was missed). " +
                            "It lands when that phone wakes; worst case ~15 min.",
                    ),
                ) }
            }
        }
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (_ui.value.files.requesting && gate.isActive) {
                _ui.update { it.copy(
                    files = _ui.value.files.copy(
                        requesting = false, isError = true,
                        statusText = "No pickup after 10 min — the other phone is " +
                            "offline right now.",
                    ),
                ) }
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
        val gate = newGate()
        fileDownloadJob = gate

        viewModelScope.launch(gate) {
            _ui.update { it.copy(
                fileDownload = FileDownloadUiState(
                    active = true,
                    name = entry.name,
                    path = entry.path,
                    totalBytes = entry.size,
                    statusText = "Sending the download command…",
                ),
            ) }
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
                    _ui.update { it.copy(
                        fileDownload = _ui.value.fileDownload.copy(
                            statusText = if (push == 1)
                                "Command sent — waiting for the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    collectFileChunks(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.update { it.copy(
                            fileDownload = _ui.value.fileDownload.copy(
                                isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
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
                _ui.update { it.copy(
                    fileDownload = _ui.value.fileDownload.copy(
                        bytesReceived = _ui.value.fileDownload.bytesReceived + plain.size,
                        statusText = "Streaming…",
                    ),
                ) }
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
                    // v1.23.32 (audit H-05): build the expectation list ONLY
                    // after the settle window proved the chunk count is real.
                    // The old code ran (0 until chunkCount).map BEFORE the
                    // settled check — a corrupt or hostile done-marker with a
                    // huge "chunks" value allocated a multi-gigabyte list of
                    // nulls and OOM-killed the owner app, even though the
                    // settle loop had already rejected that count.
                    if (!settled) return@withContext null
                    val expected = synchronized(fileLock) {
                        (0 until chunkCount).map { chunks[it] }
                    }
                    if (expected.any { it == null } || expected.isEmpty()) {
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
                _ui.update { it.copy(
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
                ) }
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
                            _ui.update { it.copy(
                                fileDownload = _ui.value.fileDownload.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }

        // 20 min hard ceiling for the whole transfer.
        viewModelScope.launch(gate) {
            kotlinx.coroutines.delay(20 * 60_000L)
            if (_ui.value.fileDownload.active && gate.isActive) {
                _ui.update { it.copy(
                    fileDownload = _ui.value.fileDownload.copy(
                        active = false, isError = true,
                        statusText = "Download timed out (partial: " +
                            "${_ui.value.fileDownload.bytesReceived} bytes). Try again.",
                    ),
                ) }
            }
        }
    }

    /** Cancel the active download (before or during the transfer). */
    fun cancelFileDownload() {
        fileDownloadJob?.cancel()
        fileDownloadJob = null
        _ui.update { it.copy(fileDownload = FileDownloadUiState()) }
    }

    /** Dismiss the finished-download banner. */
    fun clearFileDownloadBanner() {
        _ui.update { it.copy(fileDownload = FileDownloadUiState()) }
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
        val gate = newGate()
        filePeekJob = gate

        viewModelScope.launch(gate) {
            _ui.update { it.copy(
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
            ) }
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
                    _ui.update { it.copy(
                        filePeek = _ui.value.filePeek.copy(
                            statusText = if (push == 1)
                                "Opening from the other phone…"
                            else
                                "Still waking the phone — push $push/" +
                                    "${Constants.FILES_WAKE_MAX_PUSHES} sent…",
                        ),
                    ) }
                    collectPeekChunks(signalId, gate)
                }.onFailure { t ->
                    if (!sentAny) {
                        _ui.update { it.copy(
                            filePeek = _ui.value.filePeek.copy(
                                active = false, isError = true,
                                statusText = "Failed to send: ${t.message}",
                            ),
                        ) }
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
                _ui.update { it.copy(
                    filePeek = _ui.value.filePeek.copy(
                        statusText = "Streaming…",
                    ),
                ) }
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
                    _ui.update { it.copy(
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
                    ) }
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
                    _ui.update { it.copy(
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
                    ) }
                } else {
                    _ui.update { it.copy(
                        filePeek = _ui.value.filePeek.copy(
                            active = false, isError = true,
                            statusText = "The preview was lost in transit. Try again.",
                        ),
                    ) }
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
                            _ui.update { it.copy(
                                filePeek = _ui.value.filePeek.copy(
                                    active = false, isError = true,
                                    statusText = fileFailureText(reason),
                                ),
                            ) }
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
                _ui.update { it.copy(
                    filePeek = _ui.value.filePeek.copy(
                        active = false, isError = true,
                        statusText = "Preview timed out. Try again (or use DOWNLOAD).",
                    ),
                ) }
            }
        }
    }

    /** Cancel the active peek (before or during the transfer). */
    fun cancelFilePeek() {
        filePeekJob?.cancel()
        filePeekJob = null
        _ui.update { it.copy(filePeek = FilePeekUiState()) }
    }

    /** Dismiss the arrived preview / close the viewer. */
    fun clearFilePeekViewer() {
        _ui.update { it.copy(filePeek = FilePeekUiState()) }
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

    /** "1:23" / "0:07" + the peek done-marker/listing types + the file
     *  decoders + mime guess — v1.22.7: all moved to SenderVmDecoders.kt
     *  (pure). */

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
                try {
                    val os = resolver.openOutputStream(uri)
                        ?: error("openOutputStream returned null")
                    os.use { it.write(bytes) }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    "Downloads/$safeName"
                } catch (t: Exception) {
                    // v1.23.33 (audit L-18): the IS_PENDING row used to stay
                    // orphaned in MediaStore on every write failure (and on a
                    // null stream) — invisible to the user, lingering for
                    // days. Delete it; the caller reports the miss honestly.
                    runCatching { resolver.delete(uri, null, null) }
                    android.util.Log.w("SenderVM", "download save failed: ${t.message}")
                    null
                }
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

    /** Rough mime guess — v1.22.7: moved to SenderVmDecoders.kt (pure). */

    /** STOP button — tells the kid phone to end the session too. */
    fun rtStop() {
        rtClient?.stop(byOwner = true)
        rtClient = null
        _ui.update { it.copy(rt = RtUiState(checkOk = _ui.value.rt.checkOk, checkText = _ui.value.rt.checkText)) }
    }

    /** Fresh short session id — v1.22.7: moved to SenderVmDecoders.kt
     *  (pure). */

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
            // v1.23.30: the WITH-REASON observer — a failed location/message
            // command can now say the REAL machine cause (the kid writes
            // precise reasons: location_permission_missing,
            // location_allow_all_the_time_missing, location_fgs_blocked,
            // location_launch_failed…) instead of one generic "did not
            // respond" that sent the owner hunting ghosts. ONE snapshot
            // feeds both values, so status + reason can never desync.
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, failReason) ->
                observedStatus = status
                val current = _ui.value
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
                        failReason != null ->
                            "Failed — the other phone refused this command ($failReason)."
                        else -> "Failed — the other phone did not respond. It may be offline, out of network, or the app was killed on that phone."
                    }
                    com.signal.receiver.model.SignalStatus.expired -> "Expired — the other phone never picked this up (offline too long). Try again later."
                    else -> "Status: ${status.name}"
                }
                // v1.10.0: "expired" is a FAILURE for the owner (nothing
                // happened) — it used to render in the success-green card.
                _ui.update { it.copy(
                    resultText = newText,
                    isError = status == com.signal.receiver.model.SignalStatus.failed ||
                        status == com.signal.receiver.model.SignalStatus.expired,
                ) }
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

