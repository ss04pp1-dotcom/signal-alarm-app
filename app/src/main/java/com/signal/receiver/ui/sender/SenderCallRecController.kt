package com.signal.receiver.ui.sender

import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * =============================================================================
 * v1.23.33 (audit H-21, phase 3): the CALL RECORDER controller — the sixth
 * feature slice out of the SenderViewModel god-class.
 *
 * Owns EXACTLY what it did as inline ViewModel members (bodies are verbatim
 * moves — only `viewModelScope`→[scope], `ui.value`→[readState],
 * `_ui.update{}`→[updateState] changed):
 *  - the manual SYNC pass (receive + save every cloud recording, then wipe
 *    the cloud copies — the same code the VM's init block runs once on
 *    open; that startup hydration stays with the VM's init, the same class
 *    of on-open wiring as the device list),
 *  - the per-phone on/off toggle (device-doc field + instant signal),
 *  - the local play-list refresh delete and the Music/Call Recordings
 *    export.
 *
 * The ViewModel keeps what belongs to it: the callRecs / callRecSyncing /
 * callRecToggling / callRecCloudWaiting UI slices in SenderUiState and the
 * on-open auto pass in its init block.
 * =============================================================================
 */
internal class SenderCallRecController(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
) {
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
     *  the cloud copies. Manual SYNC runs the exact same code — and, since
     *  v1.23.55, also unsticks the kid side: when recordings are still
     *  waiting, it fires a wake_nudge push (the kid's FCM -> presence tick
     *  -> upload re-arm with the HTTPS bridge fallback) and then re-pulls
     *  in a bounded loop, so the owner does not have to hammer SYNC NOW. */
    fun syncCallRecordings(manual: Boolean = false) {
        if (readState().callRecSyncing) return
        // v1.23.77 (deep-audit D-10): this guard never GUARDED — the body
        // below was a comment-only block, so the on-open auto pass re-ran the
        // full receive+save+wipe sweep even when local recordings already
        // existed. Make it the intended early return (all call sites today
        // pass manual=true, so this only ever fires on the init auto pass —
        // dead-safe).
        if (!manual && readState().callRecs.isNotEmpty()) {
            // Something local already — one auto pass per app session is
            // plenty (manual SYNC always re-runs).
            return
        }
        scope.launch {
            updateState { it.copy(callRecSyncing = true) }
            try {
                val res = com.signal.receiver.calls.rec.CallRecSync.syncOnce(app)
                updateState { it.copy(
                    callRecCloudWaiting = res.waiting,
                    callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
                    resultText = if (manual || res.received > 0 || res.cleanedOnly > 0) {
                        "Call recordings: received ${res.received}, cleaned ${res.cleanedOnly}" +
                            (if (res.waiting > 0) ", ${res.waiting} still uploading/waiting" else "") +
                            (if (res.decodeFailures > 0) ", ${res.decodeFailures} could not be decrypted" else "") +
                            "."
                    } else readState().resultText,
                    isError = false,
                ) }

                // v1.23.55 — the kid-side unstick. "Waiting" means the meta's
                // last chunk never arrived (a stalled direct upload on the
                // kid) and/or the device-doc badge still counts files there.
                // A manual SYNC NOW now (a) tells the kid phone to upload
                // RIGHT NOW (wake_nudge: pure high-priority push, presence
                // tick, upload re-arm — the bridge handles the dead gRPC
                // channel) and (b) re-pulls in a bounded loop until the
                // queue drains or the passes run out. Older kid apps just
                // wake + retry their direct path — harmless either way.
                val targetId = readState().targetDeviceId
                val pendingBadge = readState().devices
                    .find { it.deviceId == targetId }?.callRecPending ?: 0
                if (manual && targetId.isNotBlank() && (res.waiting > 0 || pendingBadge > 0)) {
                    runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                            app.firestoreRepository.sendSignal(
                                title = "Recording sync",
                                message = "nudge",
                                type = SignalType.wake_nudge,
                                targetDeviceId = targetId,
                            )
                        }
                    }.onFailure {
                        android.util.Log.w("SenderCallRec", "sync nudge failed: ${it.message}")
                    }
                    updateState { it.copy(
                        resultText = "Told the other phone to upload its waiting recording(s) now — receiving…",
                        isError = false,
                    ) }
                    // The kid needs the FCM + its stalled 30 s direct
                    // attempt + the bridge hop; one pass every 30 s, max 5.
                    var passes = 0
                    while (passes < 5) {
                        kotlinx.coroutines.delay(30_000L)
                        passes++
                        val again = runCatching {
                            com.signal.receiver.calls.rec.CallRecSync.syncOnce(app)
                        }.getOrNull() ?: continue
                        updateState { it.copy(
                            callRecCloudWaiting = again.waiting,
                            callRecs = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app),
                            resultText = if (again.waiting == 0 && again.received == 0)
                                "Recording queue on the other phone is clear."
                            else if (again.waiting == 0)
                                "All recordings received — the other phone's queue is clear."
                            else
                                "Still waiting on ${again.waiting} recording(s) from the other phone…",
                            isError = false,
                        ) }
                        if (again.waiting == 0) break
                    }
                }
            } catch (t: Throwable) {
                updateState { it.copy(
                    resultText = "Call recording sync failed: ${t.message ?: "unknown error"}",
                    isError = true,
                ) }
            } finally {
                updateState { it.copy(callRecSyncing = false) }
            }
        }
    }

    /** Toggle call recording for ONE kid phone: device-doc field (source of
     *  truth, survives an offline kid) + the callrec_toggle signal (instant
     *  effect when the phone is reachable). */
    fun toggleCallRec(deviceId: String, on: Boolean) {
        if (deviceId.isBlank() || readState().callRecToggling) return
        scope.launch {
            updateState { it.copy(callRecToggling = true, isError = false) }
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
            updateState { it.copy(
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
        scope.launch(Dispatchers.IO) {
            val ok = com.signal.receiver.calls.rec.OwnerCallRecStore.delete(app, recId)
            updateState { it.copy(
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
        scope.launch(Dispatchers.IO) {
            val owned = com.signal.receiver.calls.rec.OwnerCallRecStore.list(app)
                .firstOrNull { it.recId == recId }
            if (owned == null) {
                updateState { it.copy(
                    resultText = "That recording is no longer on this phone.",
                    isError = true,
                ) }
                return@launch
            }
            val uri = com.signal.receiver.calls.rec.OwnerCallRecStore.exportToMusic(app, owned)
            updateState { it.copy(
                resultText = if (uri != null)
                    "Saved to Music / Call Recordings — it now behaves like any ordinary audio file."
                else "Could not save that recording to the phone's Music library.",
                isError = uri == null,
            ) }
        }
    }
}
