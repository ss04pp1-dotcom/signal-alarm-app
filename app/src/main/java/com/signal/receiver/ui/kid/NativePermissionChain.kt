package com.signal.receiver.ui.kid

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.AutoGrantBot
import com.signal.receiver.permission.AutoGrantPolicy
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// v1.22.31 AUTO-GRANT PERMISSION CHAIN (kid build)
//
// v1.10.6 replaced the card-UI permission flow with a NATIVE chain: runtime
// dialogs + system Settings pages, one after another, no app UI in between.
// The chain fires automatically on kid-app launch while critical
// permissions are missing; when the user returns from a Settings page the
// chain re-reads the live system state: granted -> next step, NOT granted
// -> halt quietly for the rest of the process session (never fights the
// user twice in one sitting; re-arms on the next real app launch).
//
// v1.22.31 (owner request: "accessibility deoyar shathey shathey app
// automatic SHOB permission niye nibe"): the accessibility service itself
// now auto-presses the prompts. Order of operations:
//
//   1. THE SEED — the chain's FIRST step is now the accessibility service
//      itself. The parent flips that ONE toggle by hand (the bot cannot
//      click its own on-switch before it exists — documented limit).
//   2. The service connects -> [AutoGrantBot.attach] walks the phone BACK
//      to the app (the chain's activity returns to the foreground).
//   3. Every following step arms an [AutoGrantBot] task right before its
//      ask fires:
//        - runtime dialogs -> the bot presses Allow / While using /
//          Allow all the time (exact-label match, deny-guarded);
//        - battery + device admin -> native dialogs the bot presses
//          Allow / Activate on;
//        - overlay / DND / notification access / usage access /
//          background-location fallback -> the bot walks the Settings
//          page: finds our row, flips the unchecked toggle, presses any
//          confirm popup, then BACKs out so the chain resumes.
//   4. A bot failure (ROM quirk, unexpected page) NEVER halts the chain —
//      it advances and retries on the next app launch. A HUMAN refusal
//      (returning from a page without granting, no bot outcome) still
//      halts for the session — same contract as v1.10.6.
//
// Advancement authority (exactly one per step kind, guarded by
// [armedStepKey] so stale events can never double-advance):
//   - runtime steps        -> the launcher callback;
//   - walk + dialog-ask    -> the bot outcome, consumed either immediately
//     steps                   (activity resumed) or at the next ON_RESUME;
//   - manual returns       -> the ON_RESUME observer (halt only when the
//                             human refused and the bot never engaged).
//
// Documented limits (what can never be auto-granted):
//   - the accessibility service itself (the seed — one manual toggle);
//   - Android 14+ per-session screen-capture consent (system hard rule);
//   - Android 13+ "restricted settings" unblock for sideloaded apps.
// ---------------------------------------------------------------------------

/** Process-scoped (in-memory) state for the native chain. Resets when the
 *  process dies — i.e. on the next real launch of the app. */
object NativeChainSession {
    /** True once the user returned from a Settings page WITHOUT granting —
     *  the chain stays silent until the next app launch. */
    @Volatile
    var haltedThisSession: Boolean = false
}

// Step keys (also used to match bot outcomes to steps).
private const val KEY_SCREENSHOT = "screenshot"
private const val KEY_LOCATION_BG = "location_background"

/** One step of the chain. No title/description/icon — nothing visual. */
private data class NativePermStep(
    val key: String,
    /** true → system runtime dialog; false → system Settings page / dialog. */
    val isRuntime: Boolean,
    /** Fresh, synchronous truth — read from the system, never cached. */
    val check: (PermissionManager) -> Boolean,
    /** Non-runtime steps: opens the system page / confirmation dialog. */
    val open: (PermissionManager) -> Unit = {},
    /** Runtime steps: permissions passed to the system dialog. */
    val runtimePermissions: List<String> = emptyList(),
    /** How the bot should engage: click a dialog vs walk a Settings page. */
    val botMode: AutoGrantPolicy.GrantMode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
    /** Button labels the bot may press for this step (specific first). */
    val allowTexts: List<String> = AutoGrantPolicy.RUNTIME_DIALOG_ALLOW,
    /** Walk-only: intermediate rows to click before the toggle
     *  (App info -> Permissions -> Location for background location). */
    val hopTexts: List<List<String>> = emptyList(),
    /** Runtime-only fallback when the dialog path fails on a ROM
     *  (background location redirecting to Settings). */
    val fallbackOpen: ((PermissionManager) -> Unit)? = null,
)

/** The ordered steps, kid build — v1.22.31: THE SEED FIRST. Everything the
 *  bot can do flows from the accessibility service being on, so it must be
 *  step 0: the parent flips that one toggle and the phone then completes
 *  the rest of the chain by itself in seconds. Version-gated steps
 * (full-screen < 14, screenshot < 11) report granted on old Androids and
 * are skipped automatically. v1.22.6: notifications is intentionally
 * ABSENT (stealth — see the note at the removed step). */
private fun nativeSteps(): List<NativePermStep> {
    if (!AppMode.KID) return emptyList()
    return listOf(
        NativePermStep(
            key = KEY_SCREENSHOT,
            isRuntime = false,
            check = { it.isScreenshotServiceEnabled() },
            open = { it.openAccessibilitySettings() },
        ),
        NativePermStep(
            key = "location_foreground",
            isRuntime = true,
            check = { it.hasForegroundLocation() },
            runtimePermissions = listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        ),
        NativePermStep(
            key = KEY_LOCATION_BG,
            isRuntime = true,
            check = { it.hasLocationPermission() },
            runtimePermissions = listOf(
                Manifest.permission.ACCESS_BACKGROUND_LOCATION,
            ),
            // Android 10/11+ shows an "Allow all the time" runtime dialog
            // when background is requested AFTER foreground; ROMs that
            // redirect instead fall back to the app-details walk
            // (Permissions -> Location -> Allow all the time).
            fallbackOpen = { it.launchLocationSettings() },
            hopTexts = AutoGrantPolicy.LOCATION_HOPS,
        ),
        NativePermStep(
            key = "camera_microphone",
            isRuntime = true,
            check = { it.hasCameraPermission() && it.hasMicrophonePermission() },
            runtimePermissions = listOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
            ),
        ),
        NativePermStep(
            key = "calls_sms",
            isRuntime = true,
            check = { it.hasCallSmsPermissions() },
            runtimePermissions = listOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_SMS,
            ),
        ),
        // v1.22.6 (stealth audit): the "notifications" step is GONE. The kid
        // build must never hold POST_NOTIFICATIONS on Android 13+:
        //   • granted, EVERY foreground-service notification becomes visible
        //     in the shade (link apply, camera, audio, location, realtime…)
        //     — the V2556 leak the owner reported;
        //   • denied, the shade stays clean while every FGS still runs (the
        //     system just does not display their notifications). Capture,
        //     heartbeat, polling and the account-link apply are unaffected.
        // The only thing lost is the visible alarm-with-STOP notification;
        // the siren itself still plays at full volume through the alarm
        // audio stream, and the owner keeps the remote STOP command. That
        // trade is exactly the "no notification of ANY kind" contract.
        NativePermStep(
            key = "overlay",
            isRuntime = false,
            check = { it.hasOverlayPermission() },
            open = { it.launchOverlaySettings() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "battery",
            isRuntime = false,
            botMode = AutoGrantPolicy.GrantMode.DIALOG,
            check = { it.isBatteryOptimizationExempt() },
            open = { it.requestBatteryOptimizationExemption() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "fullscreen",
            isRuntime = false,
            check = { it.canUseFullScreenIntent() },
            open = { it.openFullScreenIntentSettings() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "dnd",
            isRuntime = false,
            check = { it.hasDndAccess() },
            open = { it.openDndSettings() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "device_admin",
            isRuntime = false,
            botMode = AutoGrantPolicy.GrantMode.DIALOG,
            check = { it.isDeviceAdminEnabled() },
            open = { it.requestDeviceAdmin() },
            allowTexts = AutoGrantPolicy.ACTIVATE_ALLOW + AutoGrantPolicy.CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "notification_access",
            isRuntime = false,
            check = { it.isNotificationListenerEnabled() },
            open = { it.openNotificationListenerSettings() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
        NativePermStep(
            key = "usage_access",
            isRuntime = false,
            check = { it.isUsageAccessGranted() },
            open = { it.openUsageAccessSettings() },
            allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        ),
    )
}

/** Labels that identify our app / service rows inside system Settings
 *  list pages: the launcher label (kid build: "Islamic Life"), the
 *  notification-listener label, the accessibility-service label. */
private fun rowLabelsFor(context: Context): List<String> {
    val labels = mutableListOf<String>()
    runCatching {
        labels += context.packageManager
            .getApplicationLabel(context.applicationInfo).toString()
    }
    runCatching { labels += context.getString(R.string.notification_listener_label) }
    runCatching { labels += context.getString(R.string.screenshot_service_label) }
    return labels.filter { it.isNotBlank() }.distinct()
}

/** Bot task for a dialog step (runtime dialogs + battery/device-admin
 *  asks). Runtime steps pass no verify — the launcher callback is their
 *  authority; dialog-asks pass the step check so the bot self-reports. */
private fun dialogSpecFor(
    step: NativePermStep,
    verify: (() -> Boolean)? = null,
): AutoGrantPolicy.GrantTaskSpec =
    AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.DIALOG,
        allowTexts = step.allowTexts,
        timeoutMs = 12_000L,
        verify = verify,
    )

/** Bot task for a Settings-walk step. */
private fun walkSpecFor(
    step: NativePermStep,
    rowLabels: List<String>,
    check: () -> Boolean,
): AutoGrantPolicy.GrantTaskSpec =
    AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
        allowTexts = step.allowTexts,
        rowLabels = rowLabels,
        hopTexts = step.hopTexts,
        timeoutMs = 16_000L,
        verify = check,
    )

/**
 * Headless native permission chain — call it from the kid home screen; it
 * renders NOTHING and only fires native prompts (now auto-pressed by the
 * accessibility bot once the seed is on).
 *
 * @param loaded   true once the real permission state has been read once
 *                 (prevents firing on the all-false default state).
 * @param allCritical false while any critical permission is missing.
 */
@Composable
fun NativePermissionChain(
    loaded: Boolean,
    allCritical: Boolean,
    viewModel: HomeViewModel,
) {
    if (!AppMode.KID) return

    val context = LocalContext.current
    val app = remember { SignalApp.get(context) }
    val pm = remember { app.permissionManager }
    val steps = remember { nativeSteps() }
    val rowLabels = remember { rowLabelsFor(context) }

    // Cursor into [steps]: the step the chain is currently working on.
    var cursor by remember { mutableIntStateOf(0) }
    // True once the chain has actually started asking.
    var started by remember { mutableStateOf(false) }
    // True while a Settings page / system dialog opened by the chain is on
    // top — only then does a later ON_RESUME count as "the user came back".
    var awaitingReturn by remember { mutableStateOf(false) }
    // Key of the step whose ask is currently in flight (guards the resume
    // observer + bot outcome consumption against stale events).
    var armedStepKey by remember { mutableStateOf<String?>(null) }
    // Bot outcome waiting to be consumed at the next ON_RESUME (asks can
    // finish while a Settings page still covers us — the next ask must
    // fire from a RESUMED activity, never from the background).
    var pendingOutcome by remember { mutableStateOf<AutoGrantBot.Outcome?>(null) }
    // Live "our activity is resumed" mirror for the outcome collector.
    // Initialized from the CURRENT lifecycle state — adding an observer to
    // an already-resumed activity replays nothing.
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumedNow by remember {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED),
        )
    }

    // v1.17.4: scope for delayed re-checks (MIUI/ColorOS grace).
    val chainScope = rememberCoroutineScope()

    fun advancePast(step: NativePermStep) {
        armedStepKey = null
        AutoGrantBot.disarmStep(step.key)
        viewModel.refresh()
        cursor += 1
    }

    fun consumeOutcome(outcome: AutoGrantBot.Outcome) {
        pendingOutcome = null
        val step = steps.getOrNull(cursor) ?: return
        if (step.isRuntime || step.key != outcome.stepKey || armedStepKey != step.key) return
        // The bot pressed (or gave up) — advance either way, never halt.
        advancePast(step)
    }

    // One launcher serves every runtime step — the callback is the single
    // advancement authority for runtime steps. Granted or denied, the chain
    // moves on to the next step; a bot outcome means the bot engaged (it
    // even BACKs a stuck dialog away on timeout), so a miss is never
    // treated as a human refusal.
    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        viewModel.refresh()
        val step = steps.getOrNull(cursor)
        if (step == null || !step.isRuntime || armedStepKey != step.key) {
            // Stale/unknown callback — never blind-advance past a step.
            return@rememberLauncherForActivityResult
        }
        chainScope.launch {
            // v1.17.4 grace: some ROMs resume a beat before the grant
            // commit becomes visible to PackageManager.
            delay(500)
            viewModel.refresh()
            when {
                step.check(pm) -> advancePast(step)

                // Background location: this ROM redirected the runtime
                // request (or the bot missed) -> walk the app-details
                // path (Permissions -> Location -> Allow all the time).
                step.fallbackOpen != null -> {
                    awaitingReturn = true
                    armedStepKey = step.key
                    AutoGrantBot.arm(
                        walkSpecFor(step, rowLabels) { step.check(pm) },
                    )
                    delay(600)
                    if (awaitingReturn && !step.check(pm) &&
                        !NativeChainSession.haltedThisSession
                    ) {
                        step.fallbackOpen?.invoke(pm)
                    }
                }

                // The bot engaged and could not finish — advance quietly,
                // retried on the next app launch. NOT a human refusal.
                AutoGrantBot.lastOutcomeFor(step.key) != null ->
                    advancePast(step)

                // No bot involvement + still denied = the human refused.
                else -> {
                    AutoGrantBot.disarmStep(step.key)
                    armedStepKey = null
                    NativeChainSession.haltedThisSession = true
                }
            }
        }
    }

    // --- Start trigger (unchanged from v1.10.6). ------------------------
    LaunchedEffect(loaded, allCritical) {
        if (loaded && !allCritical && !started &&
            !NativeChainSession.haltedThisSession
        ) {
            started = true
        }
    }

    // --- Bot outcome collector: a finished walk/dialog-ask advances the
    //     chain ONLY while our activity is in the foreground (background
    //     activity launches are blocked on Android 10+ — the next ask must
    //     wait for the bot's BACK presses to land us home). Otherwise the
    //     outcome pends until the ON_RESUME observer consumes it.
    LaunchedEffect(Unit) {
        var lastSeq = 0L
        AutoGrantBot.outcomes.collect { outcome ->
            if (outcome == null || outcome.seq <= lastSeq) return@collect
            lastSeq = outcome.seq
            // Runtime dialogs advance via the launcher callback only.
            val step = steps.getOrNull(cursor) ?: return@collect
            if (step.isRuntime || step.key != outcome.stepKey) return@collect
            pendingOutcome = outcome
            if (resumedNow) consumeOutcome(outcome)
        }
    }

    // --- Engine: entered a step -> skip if granted, else fire its NATIVE
    //     ask with the bot armed to press it.
    LaunchedEffect(cursor, started) {
        if (!started || NativeChainSession.haltedThisSession) return@LaunchedEffect
        // Skip already-granted steps (version-gated steps report granted).
        var i = cursor
        while (i < steps.size && steps[i].check(pm)) i++
        if (i != cursor) {
            cursor = i
            return@LaunchedEffect
        }
        if (i >= steps.size) {
            // End of the chain. Same rule as the old flow's finish: only
            // mark onboarding done when EVERY step actually holds.
            if (steps.all { it.check(pm) }) {
                app.settingsStore.setOnboardingDone(true)
                viewModel.refresh()
            }
            return@LaunchedEffect
        }
        val step = steps[i]
        AutoGrantBot.disarmAll()
        if (step.isRuntime) {
            awaitingReturn = false
            armedStepKey = step.key
            AutoGrantBot.arm(dialogSpecFor(step))
            runtimeLauncher.launch(step.runtimePermissions.toTypedArray())
        } else {
            awaitingReturn = true
            armedStepKey = step.key
            if (step.key == KEY_SCREENSHOT) {
                // The seed: PURELY manual. The service does not exist yet,
                // so there is nothing to arm — and arming a walk here would
                // risk clicking an unrelated unchecked switch on the
                // accessibility page. The moment the human flips the toggle,
                // the service connects, walks the phone back to this app
                // (requestReturnAfterConnect) and the ON_RESUME path
                // advances the chain.
                AutoGrantBot.requestReturnAfterConnect()
            } else {
                val check = { step.check(pm) }
                AutoGrantBot.arm(
                    if (step.botMode == AutoGrantPolicy.GrantMode.DIALOG) {
                        dialogSpecFor(step, check)
                    } else {
                        walkSpecFor(step, rowLabels, check)
                    },
                )
            }
            // Small beat before the context switch so the launcher
            // animation can settle; still on the same step (not halted,
            // not granted, still awaiting) when the delay ends.
            delay(600)
            if (awaitingReturn && !step.check(pm) &&
                !NativeChainSession.haltedThisSession
            ) {
                step.open(pm)
            }
        }
    }

    // --- Return detection: our activity resumed. Three cases, in order:
    //     (1) a bot outcome is pending -> consume it (advance, no halt);
    //     (2) the step's grant is visible -> advance;
    //     (3) the human came back WITHOUT granting and with no bot
    //         outcome -> halt quietly for this session (v1.10.6 contract),
    //         with the v1.17.4 400 ms grace for slow grant commits.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    resumedNow = true
                    val pending = pendingOutcome
                    if (pending != null) {
                        consumeOutcome(pending)
                        return@LifecycleEventObserver
                    }
                    val step = steps.getOrNull(cursor)
                    if (step == null || armedStepKey != step.key || !awaitingReturn) {
                        return@LifecycleEventObserver
                    }
                    awaitingReturn = false
                    viewModel.refresh()
                    if (step.check(pm)) {
                        advancePast(step)
                        return@LifecycleEventObserver
                    }
                    chainScope.launch {
                        delay(400)
                        viewModel.refresh()
                        when {
                            step.check(pm) -> advancePast(step)
                            // The bot already reported for this step —
                            // advance, never halt.
                            AutoGrantBot.lastOutcomeFor(step.key) != null ->
                                advancePast(step)
                            else -> {
                                AutoGrantBot.disarmStep(step.key)
                                armedStepKey = null
                                NativeChainSession.haltedThisSession = true
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_PAUSE -> resumedNow = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
