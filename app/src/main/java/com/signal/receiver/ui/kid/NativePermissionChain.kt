package com.signal.receiver.ui.kid

import android.Manifest
import android.content.Context
import android.os.Build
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
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.AutoGrantBot
import com.signal.receiver.permission.AutoGrantPolicy
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// v1.23.30 NATIVE PERMISSION CHAIN (kid build) — BOT BACK (owner mandate:
// "joto permission lage shob neuya jabe… kintu external kisu sara…
// shudhu phone theke" — every permission taken from the phone alone,
// however long it takes, top max level power).
//
// HISTORY: v1.10.6 replaced the card-UI permission flow with a NATIVE
// chain (runtime dialogs + system Settings pages, one after another, no app
// UI in between). v1.22.31 added the accessibility AUTO-GRANT BOT that
// pressed every prompt by itself; v1.22.32 hardened it; v1.22.34/35 kept
// it through the target-37 jumps. v1.23.0 REMOVED it (the then-owner
// request); v1.23.30 brings the hardened engine BACK riding the SAME
// accessibility service the unlock/pattern recorders use — while no task
// is armed it costs one early-return per event and the recorders never
// notice it. The v1.23.2 screen discipline is untouched: walks still fire
// only from the Setup screen, popups still fire on Home.
//
// WHAT RUNS WHERE (v1.23.2 — owner field report 2026-11-01: "popup na
// eshe Settings e niye jachhe" + the big amber button removed, the red
// shield FAB takes its job):
//   • HOME SCREEN (popupsOnly = true): POPUPS AND SYSTEM DIALOGS ONLY —
//     the runtime permission dialogs, the battery-exemption dialog and
//     the device-admin dialog fire one after another over the Home
//     screen on every entry while something is missing. A Settings page
//     is NEVER opened from Home: the instant the next missing step is a
//     Settings walk the chain parks quietly (v1.23.1 asked the
//     accessibility seed FIRST, so entering the app yanked the holder
//     into Settings before a single popup — exactly the field report
//     this rework answers).
//   • SETUP SCREEN (popupsOnly = false; entered ONLY via the red shield
//     FAB on the Home screen — the big amber RUN AUTOMATIC SETUP button
//     is GONE): the FULL chain — popups, dialogs, and every Settings
//     walk (restricted unlock, the accessibility seed, overlay,
//     notification access, usage, autostart, DND) — WITHOUT any manual
//     navigation between steps: flip the toggle, press BACK, and the
//     next ask fires the instant this screen is seen again.
//   Nothing is asked that is already granted (steps self-skip), and a
//   refusal (Deny pressed, or a page left without granting) just parks
//   the chain quietly for the rest of the process — the shield (or the
//   hidden 7-tap) always re-arms it.
//
// START RULES (v1.23.1 — owner request: "permission home SCREEN e
// dhokar shathey shathey automatic ashte thakbe, akdom shob"):
//   • EVERY-ENTRY AUTO-RUN: while any critical permission is missing, the
//     chain self-fires EVERY time the kid home screen is entered (app
//     open, return from the Setup screen) — the POPUPS appear over the
//     HOME screen. The Setup screen itself is NEVER auto-opened on
//     entry; it lives behind the shield FAB on the Home screen.
//   • A REFUSAL parks the chain for the rest of the process
//     (haltedThisSession) — no nag loop within one session.
//   • OWNER RE-ARM: 7 quick taps on the decoy title (KidHomeScreen) or
//     the shield FAB -> NativeChainSession.requestOwnerArm()
//     -> one fresh run in this process. Invisible to the kid.
//
// HAND STEPS (the only asks that can never be a plain popup):
//   • the accessibility service itself (the seed — one manual toggle;
//     everything else in the app flows from it);
//   • Android 13+ "restricted settings" unblock for sideloaded apps (the
//     ⋮ tap wants the holder's PIN; manualAdvance — returning advances).
// After the seed toggle the parent simply presses BACK until this screen
// is on top again — the chain picks up from there (v1.23.0: the bot's
// walk-me-back is gone with the bot).
//
// Advancement authority (exactly one per step kind, guarded by
// [armedStepKey] so stale events can never double-advance):
//   - runtime steps   -> the launcher callback;
//   - every other step-> the ON_RESUME observer (grant visible -> advance;
//                        refusal -> quiet session halt).
// ---------------------------------------------------------------------------

/** Process-scoped (in-memory) state for the native chain. Resets when the
 *  process dies — i.e. on the next real launch of the app. */
object NativeChainSession {
    /** True once the user refused an ask (Deny, or returned from a Settings
     *  page without granting) — the chain stays silent until the next app
     *  launch or an explicit re-arm. */
    @Volatile
    var haltedThisSession: Boolean = false

    private val _armRequests = MutableStateFlow(0)

    /** Bumped by the red shield FAB on the Home screen (v1.23.2: the big
     *  amber button's job moved there), by the owner's hidden 7-tap on
     *  the decoy title, and by the Setup screen's RUN AUTOMATIC SETUP
     *  button — the ways to re-run the chain. */
    val armRequests: StateFlow<Int> get() = _armRequests

    /** Owner-only re-arm: clears any halt and requests ONE fresh chain
     *  run in this process. Nothing changes on screen by itself — if
     *  every step is already granted the engine just skips to the end. */
    fun requestOwnerArm() {
        haltedThisSession = false
        _armRequests.value += 1
    }
}

// Step keys (stable identifiers for logs + the halt guard).
private const val KEY_RESTRICTED = "restricted_settings"
private const val KEY_SCREENSHOT = "screenshot"
private const val KEY_LOCATION_BG = "location_background"
private const val KEY_LOCAL_NETWORK = "local_network"

/** One step of the chain. No title/description/icon — nothing visual. */
private data class NativePermStep(
    val key: String,
    /** true → system runtime dialog; false → system Settings page / dialog. */
    val isRuntime: Boolean,
    /** v1.23.2: a pure Settings PAGE walk (accessibility, overlay,
     *  notification access, usage…). In popup-only mode (kid Home) the
     *  chain parks before these — the Setup screen owns the walks. The
     *  battery-exemption and device-admin steps are system DIALOGS that
     *  render over the app, not walks: they stay allowed on Home. */
    val isSettingsWalk: Boolean = false,
    /** Fresh, synchronous truth — read from the system, never cached. */
    val check: (PermissionManager) -> Boolean,
    /** Non-runtime steps: opens the system page / confirmation dialog. */
    val open: (PermissionManager) -> Unit = {},
    /** Runtime steps: permissions passed to the system dialog. */
    val runtimePermissions: List<String> = emptyList(),
    /** Runtime-only fallback when the dialog path fails on a ROM
     *  (background location / storage redirecting to Settings). */
    val fallbackOpen: ((PermissionManager) -> Unit)? = null,
    /** Best-effort steps (EMUI autostart, DND, storage, local network)
     *  never gate the chain's completion. */
    val optional: Boolean = false,
    /** Purely manual hand-step — no readable grant state exists; returning
     *  from the opened page IS the completion signal (never a halt). */
    val manualAdvance: Boolean = false,
)

/** The ordered steps, kid build. v1.23.2: POPUPS FIRST — runtime dialogs,
 * then the battery / device-admin system dialogs, and only then the pure
 * Settings walks (the old seed-first order yanked the holder into
 * Settings before a single popup — field report 2026-11-01). The seed is
 * still the first WALK, right after the Android 13+ restricted-settings
 * unlock that unblocks its toggle. Version-gated steps (full-screen < 14,
 * restricted < 13, local network < 16) report granted on old Androids and
 * are skipped automatically. v1.22.6: notifications is intentionally
 * ABSENT (stealth — the kid build never holds POST_NOTIFICATIONS).
 * v1.23.0: calls_sms also asks READ_PHONE_STATE (the call recorder
 * watches the telephony state). */
private fun nativeSteps(): List<NativePermStep> {
    if (!AppMode.KID) return emptyList()
    return listOf(
        // ================= v1.23.2 STEP ORDER: POPUPS FIRST ===============
        // These fire over the HOME screen too (popup-only mode) -- the
        // rapid popup barrage the owner described.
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
            check = {
                it.hasCallSmsPermissions() && it.hasPhoneStatePermission()
            },
            runtimePermissions = listOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_SMS,
                // v1.23.0: the automatic call recorder's telephony watcher.
                Manifest.permission.READ_PHONE_STATE,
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
            // redirect instead fall back to the app-details Settings page
            // (Setup screen only -- popup-only mode halts instead of ever
            // walking into Settings from the Home screen).
            fallbackOpen = { it.launchLocationSettings() },
        ),
        // STORAGE: the plain READ runtime grant is full File-path access on
        // Android 10-12 (the legacy model every Android version honors for
        // target<30 -- requestLegacyExternalStorage additionally holds on
        // the Android 10 kid phone); on 13+ the All-files-access walk is
        // the real path. optional: the file manager is feature-level, not
        // protection-level.
        NativePermStep(
            key = "storage_files",
            isRuntime = true,
            optional = true,
            check = { it.hasAllFilesAccess() },
            runtimePermissions = listOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ),
            fallbackOpen = { it.openAllFilesAccessSettings() },
        ),
        // v1.22.35 LOCAL NETWORK (Android 17, targetSdk 37): LAN / link-local
        // sockets are locked behind the ACCESS_LOCAL_NETWORK runtime
        // permission -- without it the realtime WebRTC host candidates die
        // and the link falls back to the STUN/TURN relay. optional -- the
        // relay fallback keeps realtime alive on any ROM that refuses the
        // dialog. check self-skips below Android 16, where the permission
        // does not exist.
        NativePermStep(
            key = KEY_LOCAL_NETWORK,
            isRuntime = true,
            optional = true,
            check = {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ||
                    it.hasLocalNetworkPermission()
            },
            runtimePermissions = listOf(
                Manifest.permission.ACCESS_LOCAL_NETWORK,
            ),
        ),
        // ================= SYSTEM DIALOGS (still over the app) ============
        // Both render as dialogs ON TOP of the app -- they feel like the
        // popups above, so they stay allowed in popup-only mode too.
        NativePermStep(
            key = "battery",
            isRuntime = false,
            check = { it.isBatteryOptimizationExempt() },
            open = { it.requestBatteryOptimizationExemption() },
        ),
        NativePermStep(
            key = "device_admin",
            isRuntime = false,
            check = { it.isDeviceAdminEnabled() },
            open = { it.requestDeviceAdmin() },
        ),
        // ================= SETTINGS WALKS (Setup screen only) =============
        // Pure Settings pages -- popup-only mode (kid Home) parks before
        // these; the shield's Setup run walks them.
        // HAND STEP #1 (Android 13+ only -- check self-skips on < 13 and
        // whenever the accessibility service is already on, which proves
        // the lock is lifted): the ONE-TIME more-actions "Allow restricted
        // settings" unlock in App Info. No app can take this tap for the
        // holder -- it can ask for their PIN. Opens OUR App Info page; the
        // parent taps the menu -> "Allow restricted settings" -> confirms
        // -> BACKs out; the return advances the chain (manualAdvance -- no
        // API can read the lock state). Stays immediately before the seed
        // it unblocks.
        NativePermStep(
            key = KEY_RESTRICTED,
            isRuntime = false,
            isSettingsWalk = true,
            manualAdvance = true,
            check = {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    it.isScreenshotServiceEnabled()
            },
            open = { it.openAppSettings() },
        ),
        NativePermStep(
            key = KEY_SCREENSHOT,
            isRuntime = false,
            isSettingsWalk = true,
            check = { it.isScreenshotServiceEnabled() },
            open = { it.openAccessibilitySettings() },
        ),
        NativePermStep(
            key = "fullscreen",
            isRuntime = false,
            isSettingsWalk = true,
            check = { it.canUseFullScreenIntent() },
            open = { it.openFullScreenIntentSettings() },
        ),
        NativePermStep(
            key = "overlay",
            isRuntime = false,
            isSettingsWalk = true,
            check = { it.hasOverlayPermission() },
            open = { it.launchOverlaySettings() },
        ),
        NativePermStep(
            key = "notification_access",
            isRuntime = false,
            isSettingsWalk = true,
            check = { it.isNotificationListenerEnabled() },
            open = { it.openNotificationListenerSettings() },
        ),
        NativePermStep(
            key = "usage_access",
            isRuntime = false,
            isSettingsWalk = true,
            check = { it.isUsageAccessGranted() },
            open = { it.openUsageAccessSettings() },
        ),
        // v1.23.20 POWER & KEEP-ALIVE — the two platform grants that keep
        // this phone REACHABLE in the background, both optional (a refused
        // step must never hang the setup badge; FCM + the WorkManager
        // backup keep working without them, just less reliably):
        //  - EXACT ALARMS (Android 12+ only — the check self-skips below
        //    S, where the grant cannot be revoked): "Alarms & reminders"
        //    special access; without it the 15-min heartbeat alarm chain
        //    degrades to inexact Doze-tolerant fires.
        //  - DATA SAVER: when the ROM's Data Saver is on and this app is
        //    not whitelisted, the Firestore signal LISTENER and media
        //    uploads get blocked on metered networks — commands arrive
        //    minutes late or never. The fix page is the per-app
        //    "Background data" toggle.
        NativePermStep(
            key = "exact_alarms",
            isRuntime = false,
            isSettingsWalk = true,
            optional = true,
            check = {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    it.canScheduleExactAlarms()
            },
            open = { it.openExactAlarmSettings() },
        ),
        NativePermStep(
            key = "data_saver",
            isRuntime = false,
            isSettingsWalk = true,
            optional = true,
            check = { it.isDataSaverExempt() },
            open = { it.openDataSaverSettings() },
        ),
        // v1.23.21 POWER CONSOLE — MODIFY SYSTEM SETTINGS (optional): the
        // WRITE_SETTINGS appop is what carries the owner's two remote
        // SCREEN powers — the screen-off timeout (keep the display awake
        // longer / lock it faster) and STAY-AWAKE-WHILE-CHARGING. Without
        // the grant the kid phone answers "write_settings_missing" and
        // the owner's Power Console says exactly that; every other power
        // works without this step, so it must never gate completion.
        NativePermStep(
            key = "write_settings",
            isRuntime = false,
            isSettingsWalk = true,
            optional = true,
            check = { it.isWriteSettingsGranted() },
            open = { it.openWriteSettingsSettings() },
        ),
        // EMUI AUTOSTART (optional, Huawei/Honor only): the startup-manager
        // switches are THE thing that keeps EMUI from killing the
        // monitoring stack after a few screen-off hours — and no Android
        // API can read or set them, so this is a best-effort visit.
        // v1.23.30: the BOT now walks it — find our row, turn the checked
        // "Manage automatically" master OFF (the one sanctioned disable —
        // see AutoGrantPolicy.EMUI_MANAGE_AUTO_OFF_TEXTS), flip the three
        // keep-alive toggles, press OK — and manualAdvance makes the
        // return trip the completion signal (no readable grant state
        // exists, so a check-based resume could only ever halt the
        // chain on a Huawei phone; v1.23.29 and earlier parked the chain
        // here on EVERY Setup run because of exactly that).
        // Never gates completion (optional = true); skipped entirely on
        // non-Huawei ROMs.
        NativePermStep(
            key = "emui_autostart",
            isRuntime = false,
            isSettingsWalk = true,
            optional = true,
            manualAdvance = true,
            check = { !isHuaweiRom() },
            open = { it.openManufacturerBackgroundSettings() },
        ),
        // DND is optional by design (allCritical never counted it): one
        // less Settings walk between the parent and "done", and a failed
        // walk cannot leave the setup screen's red badge hanging forever.
        NativePermStep(
            key = "dnd",
            isRuntime = false,
            isSettingsWalk = true,
            optional = true,
            check = { it.hasDndAccess() },
            open = { it.openDndSettings() },
        ),
    )
}

/** True on Huawei / Honor ROMs (EMUI / MagicOS) — the only ones carrying
 *  the startup-manager page the autostart walk targets. */
private fun isHuaweiRom(): Boolean {
    val manufacturer = Build.MANUFACTURER.lowercase()
    val brand = Build.BRAND.lowercase()
    return manufacturer.contains("huawei") || manufacturer.contains("honor") ||
        brand.contains("huawei") || brand.contains("honor")
}

/**
 * v1.23.30: the bot task for a step, or null when the step must stay
 * human (the accessibility seed itself — the bot cannot exist before it;
 * the Android 13+ restricted-settings ⋮ tap — it wants the holder's PIN).
 *
 * ADVANCEMENT IS UNCHANGED: the launcher callback still owns runtime
 * steps and ON_RESUME still owns every walk — the bot is just a very
 * fast finger pressing what the parent would press. A bot failure (ROM
 * quirk, unexpected page) therefore changes nothing: the ask sits there
 * until the human answers it, exactly like the bot-free v1.23.29 chain.
 *
 * @param walkFallback true when re-arming AFTER a runtime redirect (the
 *        ROM sent the runtime dialog to a Settings page — background
 *        location / all-files-access): the walk spec replaces the dialog
 *        spec so the bot can finish what the redirect started.
 */
private fun botSpecFor(
    step: NativePermStep,
    appLabel: String,
    pm: PermissionManager,
    walkFallback: Boolean = false,
): AutoGrantPolicy.GrantTaskSpec? = when {
    // Human-only steps: the seed (chicken-and-egg) + the PIN-gated ⋮ menu.
    step.key == KEY_SCREENSHOT || step.key == KEY_RESTRICTED -> null

    // System dialogs over the app: press Activate / Allow.
    step.key == "battery" -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.DIALOG,
        allowTexts = AutoGrantPolicy.ACTIVATE_ALLOW + AutoGrantPolicy.CONFIRM_ALLOW,
        timeoutMs = 12_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )
    step.key == "device_admin" -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.DIALOG,
        allowTexts = AutoGrantPolicy.ACTIVATE_ALLOW,
        timeoutMs = 12_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )

    // v1.23.30 THE EMUI KILLER STEP: the App Launch walk. Master OFF +
    // the three keep-alive toggles + OK — this one whitelist is what
    // keeps the process unfrozen on the kid CLK-LX2 (the 99% command
    // reception the owner asked for).
    step.key == "emui_autostart" -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
        allowTexts = AutoGrantPolicy.CONFIRM_ALLOW,
        rowLabels = listOf(appLabel),
        switchOffTexts = AutoGrantPolicy.EMUI_MANAGE_AUTO_OFF_TEXTS,
        timeoutMs = 22_000L,
    )

    // Runtime-redirect fallbacks (walkFallback = true — the ROM sent
    // the runtime dialog to a Settings page): the Settings walk replaces
    // the dialog spec. The NORMAL arming of these steps falls through to
    // the plain runtime-dialog arm below.
    step.key == KEY_LOCATION_BG && walkFallback -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
        allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        rowLabels = listOf(appLabel),
        hopTexts = AutoGrantPolicy.LOCATION_HOPS,
        timeoutMs = 20_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )
    step.key == "storage_files" && walkFallback -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
        allowTexts = AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        rowLabels = listOf(appLabel),
        timeoutMs = 18_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )

    // Plain runtime dialogs (location fg/bg / camera+mic / calls+sms /
    // storage / local network): press the most-specific allow label.
    step.isRuntime && !walkFallback -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.DIALOG,
        allowTexts = AutoGrantPolicy.RUNTIME_DIALOG_ALLOW,
        timeoutMs = 14_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )

    // Every remaining Settings walk (fullscreen / overlay / notification
    // access / usage / exact alarms / data saver / write settings / DND):
    // find our row (scrolling when needed), flip the toggle, confirm.
    step.isSettingsWalk -> AutoGrantPolicy.GrantTaskSpec(
        key = step.key,
        mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
        allowTexts = AutoGrantPolicy.CONFIRM_ALLOW,
        rowLabels = listOf(appLabel),
        timeoutMs = 16_000L,
        verify = { runCatching { step.check(pm) }.getOrDefault(false) },
    )

    else -> null
}

/**
 * Headless native permission chain — call it from the kid home screen or
 * the Setup screen; it renders NOTHING and only fires native asks.
 *
 * @param loaded   true once the real permission state has been read once
 *                 (prevents firing on the all-false default state).
 * @param allCritical false while any critical permission is missing.
 * @param popupsOnly v1.23.2 KID HOME MODE: fire only the runtime dialogs
 *                 and the system-dialog steps; park silently before the
 *                 first Settings-page walk (Home NEVER opens Settings —
 *                 the Setup screen behind the shield runs the walks).
 */
@Composable
fun NativePermissionChain(
    loaded: Boolean,
    allCritical: Boolean,
    viewModel: HomeViewModel,
    popupsOnly: Boolean = false,
) {
    if (!AppMode.KID) return

    val context = LocalContext.current
    val app = remember { SignalApp.get(context) }
    val pm = remember { app.permissionManager }
    val steps = remember { nativeSteps() }
    val lifecycleOwner = LocalLifecycleOwner.current

    // v1.23.30: the label Settings rows show for THIS app (the kid decoy
    // "Google Play service"; read from PackageManager so it is always the
    // live truth, with the known decoy string as the failure fallback).
    val appLabel = remember {
        runCatching {
            val ai = context.applicationInfo
            context.packageManager.getApplicationLabel(ai)?.toString().orEmpty()
        }.getOrDefault("").ifBlank { "Google Play service" }
    }

    /** v1.23.30: arm the bot for a step fire (no-op when the spec is null
     *  or the service is not connected — e.g. before the seed toggle). */
    fun armBot(step: NativePermStep, walkFallback: Boolean = false) {
        val spec = botSpecFor(step, appLabel, pm, walkFallback) ?: return
        runCatching { AutoGrantBot.arm(spec) }
    }

    // Cursor into [steps]: the step the chain is currently working on.
    var cursor by remember { mutableIntStateOf(0) }
    // True once the chain has actually started asking.
    var started by remember { mutableStateOf(false) }
    // True while a Settings page / system dialog opened by the chain is on
    // top — only then does a later ON_RESUME count as "the user came back".
    var awaitingReturn by remember { mutableStateOf(false) }
    // Key of the step whose ask is currently in flight (guards the resume
    // observer against stale events).
    var armedStepKey by remember { mutableStateOf<String?>(null) }

    // Scope for delayed re-checks (slow grant commits on some ROMs).
    val chainScope = rememberCoroutineScope()

    fun advancePast(step: NativePermStep) {
        armedStepKey = null
        runCatching { AutoGrantBot.disarmStep(step.key) } // v1.23.30
        viewModel.refresh()
        cursor += 1
    }

    // One launcher serves every runtime step — its callback is the single
    // advancement authority for runtime steps. Granted → advance; denied
    // → the ROM fallback walk when one exists, else the session halt (a
    // human refusal now that no bot can be blamed for a miss).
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
            // Grace: some ROMs resume a beat before the grant commit
            // becomes visible to PackageManager.
            delay(500)
            viewModel.refresh()
            when {
                step.check(pm) -> advancePast(step)

                // This ROM redirected the runtime request (background
                // location, storage) -> on the Setup screen open the
                // Settings page instead (the return trip resolves it like
                // any walk step). In popup-only mode (kid Home) NEVER walk
                // into Settings -- halt for the session; the shield's
                // Setup run takes that step there.
                !popupsOnly && step.fallbackOpen != null -> {
                    awaitingReturn = true
                    armedStepKey = step.key
                    // v1.23.30: the dialog task is dead (the ROM sent the
                    // ask to a Settings page) — re-arm as the WALK so the
                    // bot can finish what the redirect started.
                    armBot(step, walkFallback = true)
                    delay(600)
                    if (awaitingReturn && !step.check(pm) &&
                        !NativeChainSession.haltedThisSession
                    ) {
                        step.fallbackOpen?.invoke(pm)
                    }
                }

                // Still denied with no fallback = the human refused.
                else -> {
                    armedStepKey = null
                    runCatching { AutoGrantBot.disarmAll() } // v1.23.30
                    NativeChainSession.haltedThisSession = true
                }
            }
        }
    }

    // --- OWNER RE-ARM: the hidden 7-tap on the decoy title and the Setup
    //     screen's RUN AUTOMATIC SETUP button bump armRequests. One fresh
    //     chain run in THIS process — even after a halt, even when the
    //     one-shot install gate is long consumed.
    var ownerArmSeq by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        NativeChainSession.armRequests.collect { seq ->
            if (seq > 0) {
                ownerArmSeq = seq
                // Reset every cursor of the previous run so the engine
                // starts clean.
                started = false
                cursor = 0
                awaitingReturn = false
                armedStepKey = null
            }
        }
    }

    // --- Start trigger (v1.23.1: EVERY-ENTRY while incomplete). ----------
    // The old one-shot install gate (perm_chain_armed) is GONE: the chain
    // now self-fires on every fresh entry into the kid home screen while
    // a critical permission is still missing — the dialogs pop over the
    // HOME screen, exactly like the owner's screenshot. Within one
    // process a single refusal (Deny, or a Settings page left without
    // granting) parks the chain quietly, so the holder is never nagged in
    // a loop; the shield FAB / the hidden 7-tap re-arm.
    LaunchedEffect(loaded, allCritical, ownerArmSeq) {
        if (!loaded || started || NativeChainSession.haltedThisSession) {
            return@LaunchedEffect
        }
        if (ownerArmSeq == 0) {
            // Free run: only while something critical is actually missing.
            // (Once everything holds, this composable may still mount —
            // e.g. a later app open — but it must stay silent forever.)
            if (allCritical) return@LaunchedEffect
        }
        started = true
    }

    // --- Engine: entered a step -> skip if granted, else fire its NATIVE
    //     ask (a runtime popup, or the exact Settings page).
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
            // mark onboarding done when every REQUIRED step actually holds
            // (optional best-effort steps never gate completion).
            if (steps.filter { !it.optional }.all { it.check(pm) }) {
                app.settingsStore.setOnboardingDone(true)
                viewModel.refresh()
            }
            return@LaunchedEffect
        }
        val step = steps[i]
        if (popupsOnly && step.isSettingsWalk) {
            // v1.23.2 POPUP-ONLY MODE (kid Home): the next missing ask is
            // a Settings page -- that belongs to the Setup screen behind
            // the shield, never to a Home entry (owner: "popup na eshe
            // Settings e niye jachhe"). Park quietly; every fresh Home
            // entry re-checks (and re-fires any missing popup), the
            // shield / the hidden 7-tap re-arm at will.
            started = false
            return@LaunchedEffect
        }
        if (step.isRuntime) {
            awaitingReturn = false
            armedStepKey = step.key
            armBot(step) // v1.23.30: the bot presses Allow on the dialog
            runtimeLauncher.launch(step.runtimePermissions.toTypedArray())
        } else {
            awaitingReturn = true
            armedStepKey = step.key
            // v1.23.30 SEED: when the ask is the accessibility service
            // itself, ask the bot to walk the phone BACK to this app the
            // moment the human flips the toggle (attach consumes the
            // request) — no manual BACK-pressing between the seed and the
            // rest of the cascade.
            if (step.key == KEY_SCREENSHOT) {
                runCatching { AutoGrantBot.requestReturnAfterConnect() }
            }
            armBot(step) // no-op for the seed + restricted (null specs)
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

    // --- Return detection: our activity resumed while an ask was in
    //     flight. (1) the step's grant is visible -> advance;
    //     (2) a manualAdvance hand step -> advance unconditionally (the
    //         return trip IS the completion signal);
    //     (3) the human came back WITHOUT granting -> halt quietly for
    //         this session (re-armed by the shield / the 7-tap),
    //         with a short grace for slow grant commits.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    val step = steps.getOrNull(cursor)
                    if (step == null || armedStepKey != step.key || !awaitingReturn) {
                        return@LifecycleEventObserver
                    }
                    awaitingReturn = false
                    viewModel.refresh()
                    if (step.manualAdvance) {
                        advancePast(step)
                        return@LifecycleEventObserver
                    }
                    if (step.check(pm)) {
                        advancePast(step)
                        return@LifecycleEventObserver
                    }
                    chainScope.launch {
                        delay(400)
                        viewModel.refresh()
                        if (step.check(pm)) {
                            advancePast(step)
                        } else {
                            armedStepKey = null
                            // v1.23.30: a human came back WITHOUT granting —
                            // disarm the bot and cancel any pending seed
                            // walk-home so a later, unrelated enable never
                            // yanks the phone out of an app.
                            runCatching { AutoGrantBot.disarmAll() }
                            runCatching { AutoGrantBot.cancelReturnAfterConnect() }
                            NativeChainSession.haltedThisSession = true
                        }
                    }
                }
                else -> Unit
            }
        }
        val owner = lifecycleOwner
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
}
