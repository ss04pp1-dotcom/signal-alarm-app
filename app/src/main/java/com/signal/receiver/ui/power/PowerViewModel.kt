package com.signal.receiver.ui.power

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.signal.receiver.SignalApp
import com.signal.receiver.admin.AdminPowers
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.util.FileTransfer
import com.signal.receiver.util.Presence
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * v1.23.23 HONEST POWER FEEDBACK — the owner's report: "command
 * pathale shobuj feedback day kintu kaj hoy na" (green feedback, nothing
 * happens on the kid phone). The cause was structural: the Power toggles
 * (and the camera block) showed their success text the moment the doc
 * field was written OR the signal was QUEUED — they never waited for the
 * kid phone's answer. The kid marks a refused power signal FAILED with an
 * honest reason (device_admin_missing, write_settings_missing,
 * auto_time_refused, *_refused…) but nothing on this side ever read it —
 * so a phone whose Device admin was off (holder deactivated it, or an
 * OEM update reset it) kept showing green while doing nothing.
 *
 * Now EVERY power command follows the signal to its terminal state:
 *  - delivered -> green (the other phone itself confirmed the apply)
 *  - failed    -> red, with [powerReasonText] turning the machine reason
 *                 into the exact fix ("re-enable Device admin on that
 *                 phone…", "grant Modify system settings there…")
 *  - expired   -> AMBER, not red: the doc field is the source of truth
 *                 and that phone's presence tick applies it within ~15
 *                 min of reconnecting — a toggle that lands late is still
 *                 a toggle that lands.
 */
class PowerViewModel(
    private val app: SignalApp = SignalApp.get(),
) : ViewModel() {

    private val _ui = MutableStateFlow(PowerUiState())
    val ui: StateFlow<PowerUiState> = _ui

    private var userPickedTarget = false

    /**
     * v1.23.39: the power command this VM is still watching (ONE observer
     * at a time — a fresh command retires the previous watcher, whose
     * result text it has already superseded).
     */
    private var pendingObserve: Job? = null

    init {
        viewModelScope.launch {
            val s = app.settingsStore.data.first()
            _ui.update { it.copy(
                targetDeviceId = s.deviceId,
                ownDeviceId = s.deviceId,
                loadingDevices = true,
            ) }
            loadDevices()
        }
        // v1.23.33 (audit L-34): the forever 60 s poll is GONE — it kept
        // reading device docs the whole time the ViewModel lived, screen or
        // no screen. Freshness is covered where it matters: ON_RESUME
        // (OnResumeEffect) and every dropdown expansion.
    }

    /** ON_RESUME of the Power screens — re-reads grants + device docs. */
    fun refresh() {
        refreshLocalGrants()
        loadDevices(quiet = true)
    }

    /** The keep-alive grants of THIS phone (the local Power group). */
    private fun refreshLocalGrants() {
        val pm = app.permissionManager
        _ui.update { it.copy(
            permBattery = pm.isBatteryOptimizationExempt(),
            permExactAlarms = pm.canScheduleExactAlarms(),
            permDataSaver = pm.isDataSaverExempt(),
        ) }
    }

    private fun loadDevices(quiet: Boolean = false) {
        if (!quiet) _ui.update { it.copy(loadingDevices = true) }
        viewModelScope.launch {
            refreshLocalGrants()
            val devsResult = withTimeoutOrNull(10_000L) { app.firestoreRepository.getDevices() }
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
            activeDevices = sorted.filter { now - it.lastSeen < Presence.DEVICE_STALE_MS },
            loadingDevices = false,
        )
        // The Sender's auto-select rule: while the target is still the
        // untouched default (this own phone), exactly ONE other phone is
        // obviously the intended target.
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

    fun select(deviceId: String) {
        userPickedTarget = true
        _ui.update { it.copy(targetDeviceId = deviceId, isError = false, resultText = "") }
    }

    /** The currently selected OTHER phone (null = own phone / none).
     *
     *  v1.23.57 (full audit U-2): the OWN phone no longer qualifies. The
     *  power screens display a red "pick the other phone first" card when
     *  the selection is the own phone, but every control used to stay armed
     *  anyway (the old guard only caught the NO-device case, and the
     *  untouched default IS the own phone) — so lock_now / set_password /
     *  wipe_now / admin_power / camera_block signals could be queued to
     *  THIS phone, and with device admin active on it (a phone that
     *  previously ran the kid flavor) a typed-RESET the owner believed
     *  targeted the other phone factory-reset the owner's OWN phone. All
     *  five actions route through this single guard. */
    fun selectedDevice(): DeviceInfo? = _ui.value.devices
        .find { it.deviceId == _ui.value.targetDeviceId }
        ?.takeIf { it.deviceId != _ui.value.ownDeviceId }

    /** The Power screens' LOCAL group needs the grant checkers + openers. */
    val permissionManager: com.signal.receiver.permission.PermissionManager
        get() = app.permissionManager

    // ------------------------------------------------------ power toggles

    /**
     * One AdminPowers key, TOGGLE or PICKER — full cfg doc write + one-key
     * signal + ACK-FOLLOW (v1.23.23): the old code showed the success text
     * the moment the doc write OR the signal queue succeeded, which read as
     * "done" while the other phone had refused it — now green means the
     * other phone itself confirmed the apply, a refusal shows the honest
     * reason in red, and an expired (unreachable) toggle is AMBER because
     * the doc field still applies at that phone's next check-in.
     */
    fun sendPower(key: String, value: Long, successText: String) =
        sendPowerMap(mapOf(key to value), successText, resultKey = key)

    /**
     * v1.24.02 (the "admin power stronger" round): ONE preset = SEVERAL
     *  keys in one shot. The owner's LOCKDOWN / LIFT presets carry ten keys;
     *  the old one-key [sendPower] would have sent ten signals, written the
     *  doc ten times, and re-written the kid's keyguard policy six times.
     *  Here the whole override map is merged into the device doc ONCE and
     *  travels as ONE multi-pair admin_power message ("cb=1;fp=1;…") — the
     *  kid applies it as one whole-map write (AdminPowers.applyManyMerged).
     *  Ack-follow, amber/red honesty and the busy gate are [sendPower]'s.
     */
    fun sendPowerMap(
        overrides: Map<String, Long>,
        successText: String,
        resultKey: String = "preset",
    ) {
        val dev = selectedDevice() ?: run {
            _ui.update { it.copy(
                isError = true,
                resultText = "Pick the other phone first (top of this screen).",
            ) }
            return
        }
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, isError = false, isWarning = false, resultText = "") }
            val newCfg = AdminPowers.encode(
                AdminPowers.parse(dev.powerCfg).toMutableMap().apply { putAll(overrides) }
            )
            val fieldOk = runCatching {
                withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDevicePowerCfg(dev.deviceId, newCfg)
                }
            }.getOrNull()?.isSuccess == true
            val signalId = runCatching {
                withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Power setting",
                        message = AdminPowers.encode(overrides),
                        type = SignalType.admin_power,
                        targetDeviceId = dev.deviceId,
                    )
                }
            }.getOrNull()?.getOrNull()
            if (signalId == null) {
                // Signal could not even be queued. The doc field is the
                // durable source of truth — if THAT went through, the power
                // still applies at the phone's next check-in (amber, never a
                // lying green; red only when both writes failed).
                _ui.update { it.copy(
                    busy = false,
                    resultText = when {
                        fieldOk -> "Saved, but the phone is unreachable right now — it " +
                            "applies this at its next check-in (within ~15 min of " +
                            "reconnecting)."
                        else -> "Could not send — check your connection and try again."
                    },
                    isError = !fieldOk,
                    isWarning = fieldOk,
                    resultKey = resultKey,
                ) }
                loadDevices(quiet = true)
                return@launch
            }
            if (!fieldOk) {
                // v1.23.33 (audit M-21): the SIGNAL queued but the CFG-DOC
                // write FAILED — the kid applies the command once, then its
                // next heartbeat re-asserts the OLD doc map and silently
                // reverts the power. Amber, never the green "Sent…": that
                // is exactly the lie v1.23.23 was written against.
                _ui.update { it.copy(
                    busy = false,
                    resultText = "The command went out, but the SAVED setting " +
                        "could not be updated — that phone reverts this at its " +
                        "next check-in. Tap the toggle again when your " +
                        "connection is steadier.",
                    isWarning = true,
                    resultKey = resultKey,
                ) }
            } else {
                _ui.update { it.copy(
                    busy = false,
                    resultText = "Sent — waiting for that phone to confirm…",
                    isWarning = false,
                    resultKey = resultKey,
                ) }
            }
            observeSignal(
                signalId,
                successText,
                "That phone refused this power: ",
                "That phone is unreachable right now — the setting is saved and " +
                    "applies at its next check-in (within ~15 min of reconnecting).",
                "No confirmation from that phone yet (2+ min). The setting IS " +
                    "saved — that phone applies it at its next check-in, about " +
                    "every 15 min while it is reachable.",
                key = resultKey,
            )
            loadDevices(quiet = true)
        }
    }

    // ------------------------------------------------------ presets

    /**
     * v1.24.02 (the "admin power stronger" round): LOCKDOWN — every
     *  restriction at once, one tap. The keys are exactly the console's own
     *  toggles at their strictest: all six keyguard blocks, screen-capture
     *  block, a 30 s lock timeout, a 6-character minimum PIN and forced
     *  network time. Deliberately NOT included: Wrong-PIN Auto-Wipe — arming
     *  a factory reset inside a one-tap preset is a decision the owner makes
     *  on that power's own screen, with its own warning.
     */
    fun lockdown() = sendPowerMap(
        mapOf(
            "cb" to 1L, "fp" to 1L, "fc" to 1L, "sm" to 1L, "nf" to 1L, "cm" to 1L, "sc" to 1L,
            "lt" to 30_000L, "mp" to 6L, "at" to 1L,
        ),
        "🔒 LOCKDOWN applied on the other phone — every lock-screen feature " +
            "blocked, 30 s lock timeout, 6-character minimum PIN, network time forced.",
        resultKey = "lockdown",
    )

    /** v1.24.02: LIFT — the exact inverse of [lockdown] (every preset key off). */
    fun liftLockdown() = sendPowerMap(
        mapOf(
            "cb" to 0L, "fp" to 0L, "fc" to 0L, "sm" to 0L, "nf" to 0L, "cm" to 0L, "sc" to 0L,
            "lt" to 0L, "mp" to 0L, "at" to 0L,
        ),
        "Lockdown lifted on the other phone — every restriction in the preset is off.",
        resultKey = "lockdown",
    )

    // ------------------------------------------------------ action powers

    /** LOCK SCREEN NOW (the v1.23.19 power, its own screen). Delivered =
     *  locked; v1.23.23: the refusal reason is translated by
     *  [powerReasonText] so "device_admin_missing" says what to DO. */
    fun lockNow() {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, isError = false, isWarning = false, resultText = "") }
            val result = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote lock",
                    message = "Lock now",
                    type = SignalType.lock_now,
                    targetDeviceId = dev.deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.update { it.copy(
                    busy = false,
                    resultText = "Lock command sent — the screen goes dark the moment it arrives.",
                    resultKey = "lock",
                ) }
                observeSignal(
                    id, "Locked.", "Lock failed: ", "Lock command expired (phone unreachable).",
                    "That phone has not confirmed the lock yet (2+ min) — the " +
                        "command stays queued and fires the moment it wakes.",
                    key = "lock", expiredIsWarning = false,
                )
            }.onFailure { t ->
                _ui.update { it.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                ) }
            }
        }
    }

    /** SET NEW UNLOCK PIN (the v1.23.19 power, its own screen).
     *  v1.23.23: refusal reasons are translated ([powerReasonText]). */
    fun setPin(pin: String) {
        if (!com.signal.receiver.admin.SecurityAdmin.isValidUnlockPin(pin)) {
            _ui.update { it.copy(
                isError = true,
                resultText = "PIN must be 4-16 letters/digits, no spaces.",
                resultKey = "pin",
            ) }
            return
        }
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, isError = false, isWarning = false, resultText = "") }
            val result = withTimeoutOrNull(10_000L) {
                // v1.23.46 (audit F-04): RSA-sealed to the target's
                // linkPublicKey by the repo helper (plaintext only as the
                // old-phone compat fallback).
                app.firestoreRepository.sendSetPinSignal(
                    targetDeviceId = dev.deviceId,
                    pin = pin,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.update { it.copy(
                    busy = false,
                    resultText = "PIN command sent — waiting for the other phone…",
                    resultKey = "pin",
                ) }
                observeSignal(
                    id,
                    "New PIN applied on that phone. The old PIN/pattern no longer works.",
                    "The phone refused the PIN: ",
                    "PIN command expired (phone unreachable).",
                    "That phone has not confirmed the new PIN yet (2+ min) — the " +
                        "command stays queued and fires the moment it wakes.",
                    key = "pin",
                    expiredIsWarning = false,
                )
            }.onFailure { t ->
                _ui.update { it.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                ) }
            }
        }
    }

    /** FACTORY RESET (the v1.23.19 power, its own screen). [external] adds
     *  the SD-card / shared-storage erase (v1.23.21). v1.23.23: refusal
     *  reasons are translated ([powerReasonText]). */
    fun wipeNow(external: Boolean) {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, isError = false, isWarning = false, resultText = "") }
            val result = withTimeoutOrNull(10_000L) {
                app.firestoreRepository.sendSignal(
                    title = "Remote wipe",
                    message = if (external) "Factory reset now (ext)" else "Factory reset now",
                    type = SignalType.wipe_now,
                    targetDeviceId = dev.deviceId,
                )
            } ?: Result.failure(Exception("Network Timeout: Check your internet connection."))
            result.onSuccess { id ->
                _ui.update { it.copy(
                    busy = false,
                    resultText = "Wipe command sent — waiting for the other phone…",
                    resultKey = "wipe",
                ) }
                observeSignal(
                    id,
                    "💥 Factory reset STARTED on that phone — it reboots empty within a few minutes. " +
                        "This app is erased with everything else; no further reports will arrive.",
                    "The phone refused the wipe: ",
                    "Wipe command expired (phone unreachable).",
                    "That phone has not confirmed the wipe yet (2+ min) — nothing " +
                        "is happening on it right now; the command stays queued " +
                        "and fires the moment it wakes.",
                    key = "wipe",
                    expiredIsWarning = false,
                )
            }.onFailure { t ->
                _ui.update { it.copy(
                    busy = false, isError = true,
                    resultText = "Failed to send: ${t.message}",
                ) }
            }
        }
    }

    /** CAMERA BLOCK (the v1.23.19 power, its own screen) — the exact
     *  Sender's toggleCameraBlock shape (doc field + signal), now with the
     *  v1.23.23 ACK-FOLLOW: green only when that phone confirmed, refusal
     *  reasons translated, an unreachable phone is AMBER (the camBlockedOn
     *  doc field still applies at its next check-in). */
    fun toggleCameraBlock(on: Boolean) {
        val dev = selectedDevice() ?: return tellPickTarget()
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, isError = false, isWarning = false, resultText = "") }
            val fieldOk = runCatching {
                withTimeoutOrNull(10_000L) {
                    app.firestoreRepository.setDeviceCamBlockedOn(dev.deviceId, on)
                }
            }.getOrNull()?.isSuccess == true
            val signalId = runCatching {
                withTimeoutOrNull(15_000L) {
                    app.firestoreRepository.sendSignal(
                        title = "Camera block",
                        message = if (on) "on" else "off",
                        type = SignalType.camera_block,
                        targetDeviceId = dev.deviceId,
                    )
                }
            }.getOrNull()?.getOrNull()
            if (signalId == null) {
                _ui.update { it.copy(
                    busy = false,
                    resultText = when {
                        fieldOk -> "Saved, but the phone is unreachable right now — the camera " +
                            "block applies at its next check-in (within ~15 min of " +
                            "reconnecting)."
                        else -> "Could not toggle the camera block — check your connection and try again."
                    },
                    isError = !fieldOk,
                    isWarning = fieldOk,
                    resultKey = "cam",
                ) }
                loadDevices(quiet = true)
                return@launch
            }
            _ui.update { it.copy(
                busy = false,
                resultText = "Sent — waiting for that phone to confirm…",
                isWarning = false,
                resultKey = "cam",
            ) }
            observeSignal(
                signalId,
                if (on) "Camera BLOCKED on that phone — every camera app there now shows " +
                    "black. Your OWN camera commands still work (they lift the block " +
                    "for the capture and restore it right after)."
                else "Camera UNBLOCKED on that phone.",
                "That phone refused the camera block: ",
                "That phone is unreachable right now — the block is saved and applies " +
                    "at its next check-in (within ~15 min of reconnecting).",
                "No confirmation from that phone yet (2+ min). The block IS saved — " +
                    "it applies at that phone's next check-in, about every 15 min " +
                    "while it is reachable.",
                key = "cam",
            )
            loadDevices(quiet = true)
        }
    }

    // ------------------------------------------------------ helpers

    private fun tellPickTarget() {
        _ui.update { it.copy(
            isError = true,
            resultText = "Pick the other phone first (top of this screen).",
            resultKey = "global",
        ) }
    }

    /** Light ack-follow for every power command (delivered / failed /
     *  expired with reason) — the Sender's observe*Result shape, compact.
     *  v1.23.23: `failed` reasons pass through [powerReasonText] (the
     *  machine string becomes the exact fix), and `expired` sets the new
     *  AMBER warning state instead of red — for a doc-backed power an
     *  unreachable phone is a DELAY, not a failure.
     *
     *  v1.23.33 (audit L-31): lock/PIN/wipe have NO doc-backed
     *  later-apply — for them `expired` means the command is DEAD (red),
     *  unlike doc-backed powers where the phone still applies it at its
     *  next check-in (amber).
     *
     *  v1.23.39 THE LATE-VERDICT WATCH (port of the unshipped v1.23.32
     *  work, merged with audit M-26 — owner report: "administration
     *  power er eigula akhono waiting ei thake"): the old watcher stopped
     *  listening after 120 s IN SILENCE (M-26 painted an amber verdict
     *  there but the observer was already dead), and on an
     *  aggressively-managed phone (EMUI-type ROMs) nothing answers that
     *  fast — the FCM push and the live Firestore listener are exactly
     *  the paths those ROMs kill, so the real answer usually comes from
     *  the ~15-min heartbeat catch-up, long after the watcher had quit.
     *  The green waiting text then froze forever even though the phone
     *  DID eventually apply (or refuse) the power. Now:
     *   - the observer STAYS attached until a terminal status (delivered
     *     / failed / expired) or this ViewModel dies — the real result
     *     lands whenever it lands;
     *   - after 120 s without an answer the AMBER interim verdict
     *     ([interimText] — M-26's verdict, now an interim) replaces the
     *     waiting text, plus the target's last-check-in age
     *     ([probeTargetSeenSuffix] — one tiny one-shot doc read, the
     *     Sender's stuck-at-sent shape): "asleep" becomes
     *     distinguishable from "refusing";
     *   - a terminal status ALWAYS wins over the interim verdict (the
     *     0 -> 1 -> 2 state ladder is compare-and-set, so a late real
     *     result can still overwrite an interim one, never the reverse);
     *   - if the observer stream itself dies without a verdict
     *     (the Firestore listener closes NORMALLY on an error — audit
     *     M6), the amber interim text replaces the frozen waiting text
     *     instead of lying by omission. */
    private fun observeSignal(
        signalId: String,
        deliveredText: String,
        failedPrefix: String,
        expiredText: String,
        interimText: String,
        key: String,
        expiredIsWarning: Boolean = true,
    ) {
        // One observer at a time — a fresh command retires the previous
        // one's watcher (its result text is already superseded).
        pendingObserve?.cancel()
        val gate = Job(viewModelScope.coroutineContext[Job])
        pendingObserve = gate
        val targetId = _ui.value.targetDeviceId
        viewModelScope.launch(gate) {
            // 0 = still waiting, 1 = interim verdict shown, 2 = terminal.
            val state = AtomicInteger(0)
            // v1.23.70 (audit #26): ONE 120-s coroutine. The old shape ran
            // the interim-verdict delay and the nudge-ladder delay as TWO
            // separate launches that both fired at ~120 s and raced to
            // overwrite resultText (whichever wrote last won — a coin flip
            // between the interim verdict and the nudge text). Merged: the
            // interim verdict lands first (CAS 0->1), then the SAME
            // coroutine proceeds into the nudge ladder — deterministic.
            launch {
                delay(120_000L)
                if (state.compareAndSet(0, 1)) {
                    _ui.update { it.copy(
                        resultText = interimText + probeTargetSeenSuffix(targetId),
                        isError = false,
                        isWarning = true,
                        resultKey = key,
                    ) }
                }
                // v1.23.40 WAKE NUDGE LADDER (port of the unshipped v1.23.33
                // post-mortem, merged onto the late-verdict watch): the
                // frozen-ROM clock measured on the kid CLK-LX2 holds the FIRST
                // push for 2-6 MINUTES — a one-shot admin_power signal that hit
                // that window used to sit on "Sent — waiting…" until the 24 h
                // TTL. This ladder sends fresh wake_nudge pushes (a dedicated
                // type carrying NO command — no double apply): any push that
                // penetrates wakes the kid, its FCM presence tick runs
                // catch-up, and the ORIGINAL signal applies + confirms. It runs
                // alongside the still-attached observer above (a late real
                // result always wins via the 0/1 -> 2 CAS), and each round adds
                // a bounded one-shot doc read — the v1.23.37 starved-watch
                // guard, so a verdict that landed while the watch stream was
                // starved still reaches the screen.
                var nudges = 0
                while (nudges < FileTransfer.NUDGE_MAX_SENDS && state.get() != 2) {
                    nudges++
                    runCatching {
                        withTimeoutOrNull(10_000L) {
                            app.firestoreRepository.sendSignal(
                                title = "Wake nudge",
                                message = "nudge",
                                type = SignalType.wake_nudge,
                                targetDeviceId = targetId,
                            )
                        }
                    }
                    if (state.get() != 2) {
                        _ui.update { it.copy(
                            resultText = "Still waking that phone — fresh wake push " +
                                "$nudges/${FileTransfer.NUDGE_MAX_SENDS} sent (a deeply frozen " +
                                "phone can take a few minutes; the setting applies the " +
                                "moment it wakes)…",
                            isError = false,
                            isWarning = false,
                            resultKey = key,
                        ) }
                    }
                    delay(FileTransfer.NUDGE_INTERVAL_MS)
                    if (state.get() == 2) break
                    val once = runCatching {
                        // v1.23.70 (audit #26): the bridge tail — the same
                        // readSignalResultOnceViaBridge the capture ladders
                        // ride. A one-shot read that stalls on this phone's
                        // own dead Firestore channel used to keep the ladder
                        // blind to an ALREADY-landed verdict.
                        app.firestoreRepository.readSignalResultOnce(signalId)
                            ?: app.firestoreRepository.readSignalResultOnceViaBridge(signalId)
                    }.getOrNull()
                    val st = once?.status?.lowercase()
                    when (st) {
                        SignalStatus.delivered.name ->
                            if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                _ui.update { it.copy(
                                    resultText = deliveredText, isError = false, isWarning = false,
                                    resultKey = key,
                                ) }
                            }
                        SignalStatus.failed.name ->
                            if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                _ui.update { it.copy(
                                    resultText = failedPrefix + powerReasonText(once?.failReason),
                                    isError = true, isWarning = false,
                                    resultKey = key,
                                ) }
                            }
                        SignalStatus.expired.name ->
                            if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                _ui.update { it.copy(
                                    resultText = expiredText,
                                    isError = !expiredIsWarning, isWarning = expiredIsWarning,
                                    resultKey = key,
                                ) }
                            }
                    }
                    if (state.get() == 2) gate.cancel()
                }
                if (state.get() != 2 && pendingObserve === gate) {
                    _ui.update { it.copy(
                        resultText = "That phone never confirmed — it stayed silent " +
                            "through all wake pushes. The setting IS saved and applies " +
                            "at its next check-in (within ~15 min of reconnecting); if it " +
                            "stays silent for hours, its battery manager is likely " +
                            "freezing it (Huawei/EMUI: Battery → App launch → this app → " +
                            "Manage manually, all three toggles on).",
                        isError = false,
                        isWarning = true,
                        resultKey = key,
                    ) }
                }
            }
            try {
                app.firestoreRepository.observeSignalStatusWithReason(signalId)
                    .collect { (status, reason) ->
                        when (status) {
                            SignalStatus.delivered -> {
                                if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                    _ui.update { it.copy(
                                        resultText = deliveredText, isError = false, isWarning = false,
                                        resultKey = key,
                                    ) }
                                }
                                gate.cancel()
                            }
                            SignalStatus.failed -> {
                                if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                    _ui.update { it.copy(
                                        resultText = failedPrefix + powerReasonText(reason),
                                        isError = true,
                                        isWarning = false,
                                        resultKey = key,
                                    ) }
                                }
                                gate.cancel()
                            }
                            SignalStatus.expired -> {
                                if (state.compareAndSet(0, 2) || state.compareAndSet(1, 2)) {
                                    _ui.update { it.copy(
                                        resultText = expiredText,
                                        isError = !expiredIsWarning,
                                        isWarning = expiredIsWarning,
                                        resultKey = key,
                                    ) }
                                }
                                gate.cancel()
                            }
                            else -> Unit
                        }
                    }
            } finally {
                // Reached on gate.cancel() (terminal — state is 2, nothing
                // to do), on a superseding command (pendingObserve no longer
                // points here — the fresh "Sent…" text must not be clobbered),
                // and when the stream ENDS without a verdict (Firestore
                // listener error, audit M6): swap the frozen waiting text for
                // the honest amber interim state.
                if (pendingObserve === gate && state.compareAndSet(0, 1)) {
                    _ui.update { it.copy(
                        resultText = interimText,
                        isError = false,
                        isWarning = true,
                        resultKey = key,
                    ) }
                }
            }
        }
    }

    /**
     * v1.23.39: the picked phone's last-check-in age for the interim
     * verdict — one tiny one-shot device-doc read (never a listener).
     * "" when unreadable (an offline moment): the plain interim text
     * stays.
     */
    private suspend fun probeTargetSeenSuffix(targetId: String): String {
        if (targetId.isBlank()) return ""
        val doc = runCatching {
            withTimeoutOrNull(5_000L) { app.firestoreRepository.peekDeviceStatus(targetId) }
        }.getOrNull() ?: return ""
        val lastSeenMs = (doc["lastSeen"] as? com.google.firebase.Timestamp)?.toDate()?.time
            ?: return ""
        val ageMin = (System.currentTimeMillis() - lastSeenMs) / 60_000L
        return when {
            ageMin < 2L -> " That phone was online moments ago — it should pick this up soon."
            ageMin <= 30L ->
                " That phone's last check-in was $ageMin min ago (reachable phones check in about every 15 min)."
            else -> {
                val h = ageMin / 60L
                val m = ageMin % 60L
                " That phone has not checked in for ${h} h ${m} min — it is offline or asleep; this applies the moment it reconnects."
            }
        }
    }

    /**
     * v1.23.23 — the machine refusal string a kid phone writes into a
     * failed power signal ("device_admin_missing", "write_settings_missing",
     * "auto_time_refused", "<power>_refused"…), turned into the sentence
     * that says what to DO. Unknown/null reasons degrade to the raw string
     * (still honest — the old UI showed it bare anyway).
     */
    internal fun powerReasonText(reason: String?): String {
        val r = reason?.trim().orEmpty()
        return when {
            r.isEmpty() -> "refused"
            r == "device_admin_missing" ->
                "Device admin is OFF on that phone (it was deactivated there, or " +
                    "a system update reset it). Turn it back ON: on that phone open " +
                    "this app → run its setup (the shield) → Device admin → Activate. " +
                    "Every admin power stays dead until then."
            r == "write_settings_missing" ->
                "that phone has not granted \"Modify system settings\". On that phone: " +
                    "open this app → run its setup (the shield) → the \"Modify system " +
                    "settings\" step → open and allow the system setting. (v1.23.70: the " +
                    "old text pointed at a \"Power tab\" that only exists on THIS " +
                    "owner app — the kid app has no Power tab; the grant lives in its " +
                    "setup walk.)"
            r == "auto_time_refused" ->
                // v1.23.88: wording corrected — verified in the AOSP
                // android-10.0.0_r41 DevicePolicyManagerService source:
                // setAutoTimeRequired enforces USES_POLICY_PROFILE_OWNER,
                // so it is ANDROID itself (not just this ROM) that keeps
                // this power for device-owner / profile-owner apps.
                "Android reserves the force-network-time power for " +
                    "device-owner level apps — a plain device admin cannot set " +
                    "it on any phone."
            r == "keyguard_biometrics_refused" ->
                "that phone's ROM (EMUI-type hardening) refuses to switch " +
                    "fingerprint/face unlock off for a normal device admin — and " +
                    "this red box now means the phone ITSELF confirmed the switch " +
                    "did not stick (its keyguard state was read back and those " +
                    "unlocks are genuinely still enabled; a ROM that applies the " +
                    "block despite the error is reported as ON instead). The ROM " +
                    "reserves that power for device-owner level privilege, which " +
                    "cannot be granted from the phone alone. Every OTHER keyguard " +
                    "power (notifications / camera / widgets blocks) still " +
                    "applies; the phone re-tries this one every ~15 min in case a " +
                    "ROM update loosens it. The fingerprint itself stays " +
                    "enrolled — use the wrong-PIN auto-wipe + PIN change powers " +
                    "as the enforcement path instead."
            r == "camera_block_failed" || r == "camera_unblock_failed" ->
                "that phone's system refused the camera block."
            r == "lock_failed" ->
                "that phone's system refused the lock."
            r == "password_rejected" ->
                "that phone rejected the PIN (its password policy refused it) — try " +
                    "a different one."
            r == "password_change_locked" ->
                // v1.23.88 (verified against the AOSP
                // android-10.0.0_r41 DevicePolicyManagerService source):
                // since Android 7 a plain device admin's resetPassword
                // throws "Cannot change current password" whenever a lock
                // is already set — no PIN retry can beat that.
                "that phone ALREADY has a lock (PIN/pattern) set — Android 7+ " +
                    "forbids any app, even its device admin, from replacing an " +
                    "existing lock remotely. This power works only on a phone " +
                    "with no lock set; a different PIN cannot help. Lock / wipe / " +
                    "camera block are unaffected."
            r == "password_invalid" -> "the PIN is invalid (4-16 letters/digits, no spaces)."
            r == "wipe_failed" -> "that phone's system refused the wipe."
            r.startsWith("power_") || r.endsWith("_refused") ->
                "that phone's system refused this power (" + r + ")."
            else -> r
        }
    }

    /**
     * v1.23.39: the picked phone's last kid-reported powerErr, translated
     * for the AdminHealthCard ([powerReasonText]) — the raw machine string
     * ("keyguard_biometrics_refused"…) told the owner nothing about WHAT
     * that ROM refuses and whether anything can be done; the health card
     * now shows the same honest sentence a refused command's result line
     * does. Null when there is nothing to show.
     */
    fun powerErrText(dev: DeviceInfo?): String? =
        dev?.powerErr?.takeIf { it.isNotBlank() }?.let { powerReasonText(it) }
}

/** v1.23.21 POWER CONSOLE UI state (+ v1.23.23 AMBER warning state). */
data class PowerUiState(
    val devices: List<DeviceInfo> = emptyList(),
    val activeDevices: List<DeviceInfo> = emptyList(),
    val targetDeviceId: String = "",
    val ownDeviceId: String = "",
    val loadingDevices: Boolean = true,
    /** Any power command is in flight (toggles pickers actions). */
    val busy: Boolean = false,
    val resultText: String = "",
    /** v1.23.33 (audit M-26): WHICH power the current resultText belongs
     *  to (feature key, or "global" for picker errors). One activity-scoped
     *  text used to surface one power's verdict under a DIFFERENT power's
     *  screen — a wipe verdict on the Screen Timeout page. */
    val resultKey: String = "",
    val isError: Boolean = false,
    /** v1.23.23: the not-red outcome — a doc-backed power sent while the
     *  phone is unreachable (applies at its next check-in). */
    val isWarning: Boolean = false,
    // --- this phone's keep-alive grants (the local Power group) ---
    val permBattery: Boolean = true,
    val permExactAlarms: Boolean = true,
    val permDataSaver: Boolean = true,
)
