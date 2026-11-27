package com.signal.receiver.ui.sender

import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** v1.23.33 (audit H-21 phase 2): the 25 s stuck-at-sent probe delay —
 *  moved here with the tracking controller (it has exactly one caller). */
internal const val TRACKING_STATUS_PROBE_MS = 25_000L

/** v1.23.77 (deep-audit D-2): the PICKUP CEILING — how long a sent
 *  location_start may sit unpicked (status still "sent") before the
 *  owner's START button is un-stuck. A kid that never polls leaves
 *  trackingActive=true forever (START disabled, "tracking running"
 *  implied) with nothing but the kid's 60-min GPS session cap to end the
 *  lie. 10 min matches the VM's observeStatus give-up ceiling, so the
 *  generic command verdict and the tracking-session verdict land
 *  together. */
internal const val TRACKING_PICKUP_CEILING_MS = 10 * 60_000L

/**
 * =============================================================================
 * v1.23.33 (audit H-21, phase 2): the GPS TRACKING controller — the second
 * feature slice out of the SenderViewModel god-class (phase 1 was the live
 * audio engine; the file manager follows in this same release).
 *
 * Owns EXACTLY what it did as inline ViewModel members (bodies are verbatim
 * moves, only `ui.value`→[readState], `_ui.update{}`→[updateState] and the
 * observeStatus/observed-probe hops changed):
 *  - [trackingJob] (the location listener + START command coroutine),
 *  - [trackingDeviceId] (the device the ACTIVE session started on — the
 *    v1.22.3 no-orphan guarantee),
 *  - the START/STOP command pair with their honest failure texts,
 *  - the v1.22.16 stuck-at-sent diagnostic probe.
 *
 * The ViewModel keeps what belongs to it: the tracking/map UI state
 * (trackingActive / targetLat / targetLng / targetLocationUpdatedAt — the
 * same SenderUiState fields as before) and the shared generic
 * [observeStatus] machinery (its observedSignalId/observedStatus pair is
 * read through the [observedProbe] lambda at exactly the moments the old
 * inline code read the fields).
 * =============================================================================
 */
internal class SenderTrackingController(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
    private val observeStatus: (String, SignalType) -> Unit,
    /** The (observedSignalId, observedStatus) pair observeStatus currently
     *  owns — read by the stuck-at-sent probe exactly where the old inline
     *  code read the ViewModel's @Volatile fields. */
    private val observedProbe: () -> Pair<String?, SignalStatus?>,
) {
    private var trackingJob: Job? = null

    /** v1.22.3 (audit correctness): the device the ACTIVE tracking session
     *  started on. A target switch mid-tracking used to ORPHAN the old
     *  phone — it kept streaming location (and with the v1.22.3 session cap,
     *  burning GPS for a full hour) while the eventual location_stop went
     *  to the NEW target, which was never streaming. */
    private var trackingDeviceId: String? = null

    /** v1.23.57 (full audit S-1): the device the ACTIVE tracking session
     *  runs on, for the ViewModel's orphan stop on clear. */
    fun activeDeviceId(): String? = trackingDeviceId

    /**
     * v1.23.57 (full audit S-1): a REAL picker switch while a session runs.
     * The old F-10 field clear was instantly refilled by the still-attached
     * getDeviceLocation(oldTarget) collector, so the map kept showing the
     * OLD phone's live GPS presented as the newly picked phone's position,
     * and nothing ever stopped the old phone — it burned GPS to its
     * 60-minute session cap. Send the orphan stop to the device the session
     * actually runs on (the stopTracking discipline: best-effort, the kid
     * cap bounds a failed send), drop the listener, clear the session.
     */
    fun handleTargetSwitch(newTarget: String) {
        val active = trackingDeviceId ?: return
        if (active == newTarget) return
        if (!readState().trackingActive) return
        trackingDeviceId = null
        trackingJob?.cancel()
        trackingJob = null
        updateState { it.copy(
            trackingActive = false,
            targetLat = null,
            targetLng = null,
            targetPlaceName = null,
            targetLocationUpdatedAt = 0L,
        ) }
        scope.launch {
            runCatching {
                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Stop location tracking",
                        message = "",
                        type = SignalType.location_stop,
                        targetDeviceId = active,
                    )
                }
            }.onFailure {
                android.util.Log.w(
                    "SenderViewModel",
                    "target-switch tracking stop failed: ${it.message}"
                )
            }
        }
    }

    fun startTracking() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): the old path called send(), which silently
        // no-ops while ANY other signal is in flight — but still flipped
        // trackingActive=true and started the location listener, so the map
        // showed a session the kid never started. Send the START directly
        // and only claim "tracking" when the kid actually got the command;
        // the re-entrancy guard covers the double-tap window.
        // (v1.23.57: the old "stop a previous session on ITS device" branch
        // below this guard was UNREACHABLE dead code — trackingActive true
        // meant the early return had already fired. Real switches are now
        // stopped by [handleTargetSwitch] before a new start can happen.)
        if (readState().sending || readState().trackingActive) return
        val target = readState().targetDeviceId
        trackingDeviceId = target
        // Replace any previous location listener (no stacking).
        trackingJob?.cancel()
        trackingJob = scope.launch {
            updateState { it.copy(sending = true, isError = false, resultText = "") }
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Location tracking",
                    message = "",
                    type = SignalType.location_start,
                    targetDeviceId = target,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { signalId ->
                // Round 2 fix (sendervm#6): the D-11 frozen-target bail,
                // ported from the capture/reports lanes. handleTargetSwitch
                // can only stop a session whose trackingActive is already
                // true — and that flips only BELOW — so a picker switch
                // inside this send window (up to 10 s) sailed past it: the
                // OLD phone's GPS collector then ran under the NEW
                // selection (the exact S-1/UI-02 class). Bail instead —
                // best-effort stop to the phone that DID get the command,
                // attach nothing.
                if (readState().targetDeviceId != target) {
                    trackingDeviceId = null
                    updateState { it.copy(sending = false) }
                    scope.launch {
                        runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                                app.firestoreRepository.sendSignal(
                                    title = "Stop location tracking",
                                    message = "",
                                    type = SignalType.location_stop,
                                    targetDeviceId = target,
                                )
                            }
                        }.onFailure {
                            android.util.Log.w(
                                "SenderViewModel",
                                "mid-send target-switch tracking stop failed: ${it.message}"
                            )
                        }
                    }
                    return@onSuccess
                }
                updateState { it.copy(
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
                scope.launch {
                    kotlinx.coroutines.delay(TRACKING_STATUS_PROBE_MS)
                    val (probeId, probeStatus) = observedProbe()
                    val stillWaiting = probeId == signalId &&
                        probeStatus == com.signal.receiver.model.SignalStatus.sent
                    if (!stillWaiting || !readState().trackingActive) return@launch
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
                    val locFresh = readState().targetLocationUpdatedAt > 0L &&
                        System.currentTimeMillis() - readState().targetLocationUpdatedAt < 5 * 60_000L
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
                    val (recheckId, recheckStatus) = observedProbe()
                    if (recheckId == signalId &&
                        recheckStatus == com.signal.receiver.model.SignalStatus.sent
                    ) {
                        updateState { it.copy(resultText = text, isError = false) }
                    }
                }
                updateState { it.copy(trackingActive = true) }
                // v1.23.77 (deep-audit D-2): the PICKUP WATCHDOG. trackingActive
                // flips true on send-success alone, so a never-picked-up START
                // left a false "tracking running" + a disabled START button
                // forever. Child of trackingJob (the gate/cancellation pattern
                // the sibling controllers use): stopTracking's success path and
                // handleTargetSwitch cancel trackingJob, which cancels this
                // watchdog with it; an ack (the observed pair leaving "sent"
                // for THIS signal) or arriving GPS data disarms it at fire
                // time. The ViewModel's observeStatus 10-min give-up owns the
                // GENERIC command verdict; this one only clears the session
                // flag and — when OUR signal still owns the observed pair (no
                // newer command superseded it) — adds the tracking-specific
                // advice, so the two bar texts never duplicate each other.
                launch {
                    kotlinx.coroutines.delay(TRACKING_PICKUP_CEILING_MS)
                    if (!readState().trackingActive) return@launch
                    // Arriving GPS data IS the ack — the map is live even if
                    // the status text lags (the 25 s probe's locFresh case).
                    if (readState().targetLocationUpdatedAt > 0L) return@launch
                    val (probeId, probeStatus) = observedProbe()
                    // Any non-sent status for OUR signal = the kid answered
                    // (picked up, failed, expired) — not our case to judge.
                    if (probeId == signalId && probeStatus != null &&
                        probeStatus != com.signal.receiver.model.SignalStatus.sent
                    ) return@launch
                    // Clear the session flag either way (a newer command may
                    // own the bar — only the button state is ours to fix).
                    updateState { it.copy(trackingActive = false) }
                    // Speak only if our signal still owns the observed pair;
                    // otherwise the VM's generic give-up (or the newer
                    // command's own verdict) already said its honest piece.
                    if (probeId == signalId &&
                        probeStatus == com.signal.receiver.model.SignalStatus.sent
                    ) {
                        updateState { it.copy(
                            isError = true,
                            resultText = "No pickup after 10 min — tracking may " +
                                "not be running. Try STOP then START.",
                        ) }
                    }
                }
                app.firestoreRepository.getDeviceLocation(target).collect { loc ->
                    val lat = loc["lat"] as? Double
                    val lng = loc["lng"] as? Double
                    updateState { it.copy(
                        targetLat = lat,
                        targetLng = lng,
                        targetLocationUpdatedAt = (loc["updatedAt"] as? Long) ?: 0L
                    ) }
                    // v1.23.89 (the "map er location er kono name dekha jay
                    // na" round): the PLACE-NAME line. Resolve OFF the
                    // collector (a slow geocode must never stall the GPS
                    // flow) and only apply when the target is still roughly
                    // where we asked about — a stale name against a moved
                    // marker is worse than none. [PlaceNameResolver] caches
                    // per ~110 m cell and throttles the network to 15 s, so
                    // a live session costs a handful of lookups total.
                    if (lat != null && lng != null) {
                        scope.launch {
                            val name = runCatching {
                                PlaceNameResolver.resolve(lat, lng)
                            }.getOrNull() ?: return@launch
                            val cur = readState()
                            if (!cur.trackingActive) return@launch
                            val curLat = cur.targetLat ?: return@launch
                            val curLng = cur.targetLng ?: return@launch
                            // ~0.01 deg ≈ 1.1 km — the phone jumped cells
                            // while we looked it up; the next point retries.
                            if (kotlin.math.abs(curLat - lat) > 0.01 ||
                                kotlin.math.abs(curLng - lng) > 0.01
                            ) return@launch
                            updateState { it.copy(targetPlaceName = name) }
                        }
                    }
                }
            }.onFailure { t ->
                trackingDeviceId = null
                updateState { it.copy(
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
        val current = readState().targetDeviceId
        val stopTarget = activeOn ?: current.takeIf { it.isNotBlank() }
        if (stopTarget == null) {
            trackingDeviceId = null
            trackingJob?.cancel()
            trackingJob = null
            updateState { it.copy(trackingActive = false, targetLat = null, targetLng = null, targetPlaceName = null) }
            return
        }
        scope.launch {
            updateState { it.copy(sending = true, isError = false, resultText = "Sending stop…") }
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
                updateState { it.copy(
                    sending = false, trackingActive = false,
                    targetLat = null, targetLng = null, targetPlaceName = null,
                    resultText = "Tracking stopped — the other phone ends its GPS session.",
                ) }
            }.onFailure { t ->
                updateState { it.copy(
                    sending = false, isError = true,
                    resultText = "STOP failed to send (${t.message}) — the other phone may " +
                        "still be streaming. Tap Stop again.",
                ) }
            }
        }
    }
}
