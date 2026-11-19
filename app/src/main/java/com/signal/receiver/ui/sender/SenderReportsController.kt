package com.signal.receiver.ui.sender

import com.signal.receiver.SignalApp
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * =============================================================================
 * v1.23.33 (audit H-21, phase 3): the REPORTS controller — the fifth
 * feature slice out of the SenderViewModel god-class.
 *
 * Owns EXACTLY what it did as inline ViewModel members (bodies are verbatim
 * moves — only `viewModelScope`→[scope], `ui.value`→[readState],
 * `_ui.update{}`→[updateState], REPORT_HINT_MS→[reportHintMs]
 * and the [newGate]/[wipeCloudPayload] hops changed):
 *  - the v1.7.4 usage report and the v1.9.0 calls+SMS / notifications
 *    report requesters (each with the v1.22.13 re-entrancy guard and the
 *    v1.10.7 recovery pass for a payload that landed unseen),
 *  - their observers: the shared gate pattern (all collectors die
 *    together), the 60 s still-waiting hint, the 10 min honest give-up,
 *    the decode-on-IO + cloud-wipe-after-display privacy flow.
 *
 * The ViewModel keeps what belongs to it: the report UI slices (usageApps /
 * callEntries / smsEntries / notifEntries + their requesting flags in
 * SenderUiState) and the shared plumbing, handed over as lambdas. The pure
 * decoders / failure-text mappers stayed top-level in SenderVmDecoders.kt
 * (v1.22.7) — same package, unchanged call sites.
 * =============================================================================
 */
internal class SenderReportsController(
    private val scope: CoroutineScope,
    private val app: SignalApp,
    private val readState: () -> SenderUiState,
    private val updateState: (((SenderUiState) -> SenderUiState) -> Unit),
    private val newGate: () -> Job,
    private val wipeCloudPayload: ((suspend () -> Result<Unit>) -> Unit),
    /** 60 s "still waiting" hint cadence — the shared v1.23.33 audit L-16
     *  value, passed in by the ViewModel (the file manager rides it too). */
    private val reportHintMs: Long = 60_000L,
) {
    // =====================================================================
    // v1.7.4 APP USAGE — remote app-usage report (Usage access on the kid)
    // =====================================================================
    /** Send the usage_report command and watch for the result. */
    fun requestUsageReport() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (readState().sending || readState().isRequestingUsage) return
        scope.launch {
            updateState { it.copy(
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
                    readState().targetDeviceId, SignalType.usage_report, "usageReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeUsageReport(previous.payload)
                    }
                    if (entries != null) {
                        updateState { it.copy(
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
                    updateState { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
                    observeUsageResult(previous.signalId)
                    return@launch
                }
            }
            // v1.23.76 (audit UI-02): freeze the request's target — the
            // send window is up to 10 s, and a picker switch in it must not
            // attach this phone's report observer under the NEW selection
            // (the report stays in its signal doc; the recovery pass picks
            // it up the next time the owner taps the button on THIS phone).
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "App Usage",
                    message = "Report the last 24 h of app usage",
                    type = SignalType.usage_report,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isRequestingUsage = false) }
                    return@launch
                }
                updateState { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the usage report...",
                ) }
                observeUsageResult(signalId)
            }.onFailure { t ->
                updateState { it.copy(
                    sending = false, isError = true, isRequestingUsage = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    /** v1.23.76 (audit UI-02): the stored observer gates — a REAL picker
     *  switch (and a re-request) must retire the still-attached report
     *  observers of the OLD phone. The gates used to be LOCAL to each
     *  observe*Result call, so nothing could ever stop them: a late report
     *  refilled the F-10-cleared slices (the old phone's app list under
     *  the NEWLY picked phone's selection) and its "report received"
     *  verdict clobbered the bar whatever command owned it. One live
     *  observer per feature is the contract the UI already assumes. */
    private var usageGate: Job? = null
    private var callsGate: Job? = null
    private var notifGate: Job? = null

    /**
     * v1.23.76 (audit UI-02): the S-1 tracking discipline for the reports
     * lane — cancels every still-attached report observer (and their
     * 60 s hint / 10 min give-up timers, which ride the same gates) so a
     * picker switch starts every feature slice clean.
     */
    fun handleTargetSwitch() {
        usageGate?.cancel()
        usageGate = null
        callsGate?.cancel()
        callsGate = null
        notifGate?.cancel()
        notifGate = null
    }

    private fun observeUsageResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        usageGate?.cancel() // v1.23.76 (UI-02): one live usage observer
        usageGate = gate
        scope.launch(gate) {
            app.firestoreRepository.observeSignalUsage(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeUsageReport(payload)
                    }
                    if (entries != null) {
                        // v1.23.76 (audit UI-02): the lists ALWAYS display + the
                        // cloud copy ALWAYS wipes, but the shared BAR only
                        // speaks while this feature still owns it (the same
                        // discipline the failure branch below already had) —
                        // a report landing after the owner moved on to
                        // another command no longer overwrites that
                        // command's verdict.
                        val ownsBar = readState().isRequestingUsage
                        updateState { cur -> cur.copy(
                            isRequestingUsage = false,
                            usageApps = entries,
                            resultText = if (ownsBar)
                                "Usage report received (cloud copy deleted)."
                            else cur.resultText,
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalUsageField(signalId)
                        }
                    } else {
                        val ownsBar = readState().isRequestingUsage
                        updateState { cur -> cur.copy(
                            isRequestingUsage = false, isError = ownsBar || cur.isError,
                            resultText = if (ownsBar)
                                "Usage report received but could not be decoded."
                            else cur.resultText,
                        ) }
                    }
                    gate.cancel()
                }
            }
        }
        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().isRequestingUsage) {
                            updateState { it.copy(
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
        scope.launch(gate) {
            kotlinx.coroutines.delay(reportHintMs)
            if (readState().isRequestingUsage) {
                updateState { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        scope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (readState().isRequestingUsage) {
                updateState { it.copy(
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
    // v1.9.0 CALLS + SMS report (who called / texted the kid phone)
    // =====================================================================

    /** Send the callsms_report command and watch for the result. */
    fun requestCallsSmsReport() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (readState().sending || readState().isRequestingCalls) return
        scope.launch {
            updateState { it.copy(
                sending = true, isError = false, resultText = "",
                isRequestingCalls = true, callEntries = emptyList(), smsEntries = emptyList(),
            ) }
            // v1.10.7 RECOVERY — same rationale as requestUsageReport.
            val previous = runCatching {
                app.firestoreRepository.findRecentReportSignal(
                    readState().targetDeviceId, SignalType.callsms_report, "callsReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeCallsSmsReport(previous.payload)
                    }
                    if (decoded != null) {
                        updateState { it.copy(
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
                    updateState { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
                    observeCallsSmsResult(previous.signalId)
                    return@launch
                }
            }
            // v1.23.76 (audit UI-02): frozen request target — see the usage twin.
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Calls + SMS",
                    message = "Report the last calls and SMS messages",
                    type = SignalType.callsms_report,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isRequestingCalls = false) }
                    return@launch
                }
                updateState { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the calls + SMS report...",
                ) }
                observeCallsSmsResult(signalId)
            }.onFailure { t ->
                updateState { it.copy(
                    sending = false, isError = true, isRequestingCalls = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    private fun observeCallsSmsResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        callsGate?.cancel() // v1.23.76 (UI-02): one live calls observer
        callsGate = gate
        scope.launch(gate) {
            app.firestoreRepository.observeSignalCalls(signalId).collect { payload ->
                if (payload != null) {
                    val decoded = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeCallsSmsReport(payload)
                    }
                    if (decoded != null) {
                        // v1.23.76 (audit UI-02): bar speaks only while the
                        // feature owns it — see the usage twin.
                        val ownsBar = readState().isRequestingCalls
                        updateState { cur -> cur.copy(
                            isRequestingCalls = false,
                            callEntries = decoded.first,
                            smsEntries = decoded.second,
                            resultText = if (ownsBar)
                                "Calls + SMS report received (cloud copy deleted)."
                            else cur.resultText,
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalCallsField(signalId)
                        }
                    } else {
                        val ownsBar = readState().isRequestingCalls
                        updateState { cur -> cur.copy(
                            isRequestingCalls = false, isError = ownsBar || cur.isError,
                            resultText = if (ownsBar)
                                "Calls + SMS report received but could not be decoded."
                            else cur.resultText,
                        ) }
                    }
                    gate.cancel()
                }
            }
        }
        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().isRequestingCalls) {
                            updateState { it.copy(
                                isRequestingCalls = false, isError = true,
                                resultText = callsSmsFailureText(reason),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        scope.launch(gate) {
            kotlinx.coroutines.delay(reportHintMs)
            if (readState().isRequestingCalls) {
                updateState { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        scope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (readState().isRequestingCalls) {
                updateState { it.copy(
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

    /** Send the notif_report command and watch for the result. */
    fun requestNotifReport() {
        if (readState().targetDeviceId.isBlank()) return
        // v1.22.13 (audit): re-entrancy guard (double-send class).
        if (readState().sending || readState().isRequestingNotif) return
        scope.launch {
            updateState { it.copy(
                sending = true, isError = false, resultText = "",
                isRequestingNotif = true, notifEntries = emptyList(),
            ) }
            // v1.10.7 RECOVERY — same rationale as requestUsageReport.
            val previous = runCatching {
                app.firestoreRepository.findRecentReportSignal(
                    readState().targetDeviceId, SignalType.notif_report, "notifReport",
                )
            }.getOrNull()
            if (previous != null && !previous.terminal) {
                if (previous.payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeNotifReport(previous.payload)
                    }
                    if (entries != null) {
                        updateState { it.copy(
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
                    updateState { it.copy(
                        sending = false,
                        resultText = "The previous request is still waiting — the other " +
                            "phone has not picked it up yet. Watching it; the report " +
                            "appears the moment that phone wakes (worst case ~15 min).",
                    ) }
                    observeNotifResult(previous.signalId)
                    return@launch
                }
            }
            // v1.23.76 (audit UI-02): frozen request target — see the usage twin.
            val requestTarget = readState().targetDeviceId
            val result = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Notifications",
                    message = "Report the last 48 h of notifications",
                    type = SignalType.notif_report,
                    targetDeviceId = requestTarget,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))

            result.onSuccess { signalId ->
                if (readState().targetDeviceId != requestTarget) {
                    updateState { it.copy(sending = false, isRequestingNotif = false) }
                    return@launch
                }
                updateState { it.copy(
                    sending = false,
                    resultText = "Signal sent. Waiting for the notification report...",
                ) }
                observeNotifResult(signalId)
            }.onFailure { t ->
                updateState { it.copy(
                    sending = false, isError = true, isRequestingNotif = false,
                    resultText = "Failed to send signal: ${t.message}",
                ) }
            }
        }
    }

    private fun observeNotifResult(signalId: String) {
        // GATE FIX pattern: both collectors die together (see observeSnapshotResult).
        val gate = newGate()
        notifGate?.cancel() // v1.23.76 (UI-02): one live notif observer
        notifGate = gate
        scope.launch(gate) {
            app.firestoreRepository.observeSignalNotif(signalId).collect { payload ->
                if (payload != null) {
                    val entries = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        decodeNotifReport(payload)
                    }
                    if (entries != null) {
                        // v1.23.76 (audit UI-02): bar speaks only while the
                        // feature owns it — see the usage twin.
                        val ownsBar = readState().isRequestingNotif
                        updateState { cur -> cur.copy(
                            isRequestingNotif = false,
                            notifEntries = entries,
                            resultText = if (ownsBar)
                                "Notification report received (cloud copy deleted)."
                            else cur.resultText,
                        ) }
                        wipeCloudPayload {
                            app.firestoreRepository.clearSignalNotifField(signalId)
                        }
                    } else {
                        val ownsBar = readState().isRequestingNotif
                        updateState { cur -> cur.copy(
                            isRequestingNotif = false, isError = ownsBar || cur.isError,
                            resultText = if (ownsBar)
                                "Notification report received but could not be decoded."
                            else cur.resultText,
                        ) }
                    }
                    gate.cancel()
                }
            }
        }
        scope.launch(gate) {
            app.firestoreRepository.observeSignalStatusWithReason(signalId)
                .collect { (status, reason) ->
                    if (status == SignalStatus.failed || status == SignalStatus.expired) {
                        if (readState().isRequestingNotif) {
                            updateState { it.copy(
                                isRequestingNotif = false, isError = true,
                                resultText = notifFailureText(reason),
                            ) }
                        }
                        gate.cancel()
                    }
                }
        }
        // v1.10.7 honest waiting (see observeUsageResult).
        scope.launch(gate) {
            kotlinx.coroutines.delay(reportHintMs)
            if (readState().isRequestingNotif) {
                updateState { it.copy(
                    resultText = "Still waiting — the other phone has not picked this " +
                        "up yet (offline, dozing, or its push was missed). It lands " +
                        "when that phone wakes; worst case ~15 min.",
                ) }
            }
        }
        scope.launch(gate) {
            kotlinx.coroutines.delay(10 * 60_000L)
            if (readState().isRequestingNotif) {
                updateState { it.copy(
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
}
