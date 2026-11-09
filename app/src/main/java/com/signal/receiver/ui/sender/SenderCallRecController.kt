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
     *  the cloud copies. Manual SYNC runs the exact same code. */
    fun syncCallRecordings(manual: Boolean = false) {
        if (readState().callRecSyncing) return
        if (!manual && readState().callRecs.isNotEmpty()) {
            // Something local already — one auto pass per app session is
            // plenty (manual SYNC always re-runs).
        }
        scope.launch {
            updateState { it.copy(callRecSyncing = true) }
            runCatching {
                val res = com.signal.receiver.calls.rec.CallRecSync.syncOnce(app)
                updateState { it.copy(
                    callRecSyncing = false,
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
            }.onFailure {
                updateState { it.copy(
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
