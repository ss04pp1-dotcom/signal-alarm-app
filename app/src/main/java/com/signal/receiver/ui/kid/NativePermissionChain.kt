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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// v1.23.31 NATIVE PERMISSION CHAIN (kid build) — BOT-FREE BY OWNER DECREE.
//
// v1.23.30 resurrected the v1.22.35 auto-grant bot; the owner removed it
// again the same day ("আমি অটো পারমিশনের কথা আগেই চালু করেছিলাম পরে আমি
// বন্ধ করে দিয়েছিলাম… ওটা পারমিশনের দরকার নাই"): every permission is
// granted BY HAND by the parent — the chain must merely ASK, one after
// another, and make every power reachable from the phone's own screens.
// Everything else from v1.23.30 stays (connectivity sweep, location seed,
// keyguard split, honest failures); the one bot-free carry-over is
// emui_autostart's manualAdvance (returning from the page = done — a
// Huawei phone no longer halts the chain on a step no API can read).
//
// HISTORY: v1.10.6 replaced the card-UI permission flow with a NATIVE
// chain (runtime dialogs + system Settings pages, one after another, no app
// UI in between). v1.22.31 added the accessibility AUTO-GRANT BOT that
// pressed every prompt by itself; v1.22.32 hardened it; v1.22.34/35 kept
// it through the target-37 jumps. v1.23.0 REMOVED it (the same owner
// decision); v1.23.30 briefly resurrected it; v1.23.31 removed it again —
// permanently, by explicit direction.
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

    /** v1.23.47 (full-project audit F-35): when the LAST owner arm fired
     *  (elapsedRealtime clock — monotonic, immune to the wall clock moving).
     *  The Home-entry auto-fire of the chain is bounded to a 10-minute
     *  window around an arm; the first user of a kid phone is usually the
     *  KID, and an unbounded barrage + a Don't-ask-again press wedged
     *  the camera/calls-sms steps FOREVER (no dialog can ever show again)
     *  with the red shield stuck on screen. */
    @Volatile
    var lastOwnerArmAtMs: Long = 0L
        private set

    /**
     * v1.23.87 (the "admin feature phone refuse kore disse" round): how
     * many times the device-admin ACTIVATION DIALOG has been fired this
     * process. Some ROMs refuse the ACTION_ADD_DEVICE_ADMIN dialog for
     * sideloaded apps outright (or it opens and its Activate tap is
     * ignored); re-firing the very same refused dialog forever can never
     * succeed. The 2nd+ attempt opens the system's device-admin LIST
     * instead, where the very same admin flips on manually — the classic
     * OEM-proof path. Resets with the process like everything here.
     */
    @Volatile
    var deviceAdminDialogAttempts: Int = 0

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
        lastOwnerArmAtMs = android.os.SystemClock.elapsedRealtime()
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
    /** v1.23.44 (kid-chain K-1/K-3): true on steps the SYSTEM can silently
     *  deny without ever showing a dialog (Android 11+ background location,
     *  Android 13+ READ_EXTERNAL_STORAGE). A denial there is the system
     *  speaking, not the holder — in popup-only mode the step is SKIPPED
     *  (the Setup screen's run takes it through the fallback walk), never
     *  a session halt. */
    val silentDenyPossible: Boolean = false,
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
            // (Setup screen only -- popup-only mode SKIPS the step now
            // instead of ever halting: v1.23.44 K-1).
            fallbackOpen = { it.launchLocationSettings() },
            // v1.23.44 (K-1): Android 11+ is where the platform started
            // blocking this runtime dialog outright on some ROMs (the
            // request returns denied with no dialog ever shown) — that
            // silent deny used to park the whole chain on the HOME screen
            // for the rest of the process.
            silentDenyPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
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
            // v1.23.87 (the "admin feature phone refuse kore disse"
            // round): the FIRST attempt fires the direct activation
            // dialog; if that dialog refused to even LAUNCH (several ROMs
            // refuse it for sideloaded apps) the settings list opens right
            // away, and on any SECOND attempt the settings list is the
            // default — a ROM that refuses the dialog once will refuse it
            // every time, but the very same admin flips on fine from the
            // system's own list page.
            open = { pm ->
                val firstTry =
                    NativeChainSession.deviceAdminDialogAttempts == 0
                NativeChainSession.deviceAdminDialogAttempts++
                val launched = if (firstTry) pm.requestDeviceAdmin() else false
                if (!launched) {
                    android.util.Log.w(
                        "NativePermissionChain",
                        "device-admin dialog refused/failed (attempt " +
                            "${NativeChainSession.deviceAdminDialogAttempts}) — " +
                            "opening the device-admin settings list instead"
                    )
                    pm.openDeviceAdminSettings()
                }
            },
        ),
        // v1.23.44 (kid-chain K-2): the OPTIONAL storage / local-network
        // runtime steps moved here, AFTER the critical battery / device-admin
        // system dialogs. They used to sit BEFORE them, so on a ROM where the
        // optional ask was refused (or silently denied -> the old halt) the
        // CRITICAL battery / admin dialogs became unreachable — the exact
        // "chain stuck forever" field shape. Critical first, optional after.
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
            // v1.23.44 (K-3): on Android 13+ this runtime request is
            // auto-denied by the system with NO dialog (the permission is
            // deprecated at that API); the old code read that as the human
            // refusing and halted the chain for the session.
            silentDenyPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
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
        // monitoring stack after a few screen-off hours -- and no Android
        // API can read or set them, so this is a best-effort HAND visit:
        // the parent opens the page, turns "Manage automatically" OFF for
        // this app and enables the three keep-alive toggles (Auto-launch /
        // Secondary launch / Run in background), then BACKs out.
        // v1.23.30's bot walked this automatically; v1.23.31 removed the
        // bot by owner decree, and manualAdvance keeps the chain moving
        // (returning from the page = done) so a Huawei phone never halts
        // on a step no API can read.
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

    // v1.23.47 (full-project audit F-36): every chain cursor field is
    // rememberSaveable now — the M-28 regression the audit caught BACK:
    // a rotation reset started/consumedArmSeq to their defaults while the
    // armRequests StateFlow re-delivered the CURRENT seq, so a CONSUMED
    // owner-arm looked fresh again and the chain re-ran its popup barrage
    // mid-rotation; worse, a Settings-walk mid-flight lost cursor/
    // awaitingReturn and the ON_RESUME observer never matched the step it
    // was waiting for (the chain wedged silently). Saved state rides the
    // Bundle; the arm-seq compare below stays the source of truth for
    // which ARM the saved run belongs to.
    // Cursor into [steps]: the step the chain is currently working on.
    var cursor by rememberSaveable { mutableIntStateOf(0) }
    // True once the chain has actually started asking.
    var started by rememberSaveable { mutableStateOf(false) }
    // True while a Settings page / system dialog opened by the chain is on
    // top — only then does a later ON_RESUME count as "the user came back".
    var awaitingReturn by rememberSaveable { mutableStateOf(false) }
    // Key of the step whose ask is currently in flight (guards the resume
    // observer against stale events).
    var armedStepKey by rememberSaveable { mutableStateOf<String?>(null) }

    // Scope for delayed re-checks (slow grant commits on some ROMs).
    val chainScope = rememberCoroutineScope()

    fun advancePast(step: NativePermStep) {
        armedStepKey = null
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
                //
                // v1.23.32 (audit H-09): awaitingReturn is armed only WHEN
                // the Settings page actually opens. It used to be armed the
                // instant the denial callback ran — but the permission
                // dialog's OWN close-resume can land AFTER that callback,
                // and the ON_RESUME observer then saw awaitingReturn=true +
                // a still-denied permission and HALTED the chain before the
                // Settings page ever opened — the denied->Settings fallback
                // was dead on those ROM orderings. Arming late makes the
                // dialog-close resume a no-op (awaitingReturn still false)
                // under every ordering.
                !popupsOnly && step.fallbackOpen != null -> {
                    delay(600)
                    when {
                        // The grant committed late after all — advance.
                        step.check(pm) -> advancePast(step)
                        !NativeChainSession.haltedThisSession -> {
                            awaitingReturn = true
                            armedStepKey = step.key
                            step.fallbackOpen?.invoke(pm)
                        }
                    }
                }

                // v1.23.44 (kid-chain K-1/K-3): a denial on a step the SYSTEM
                // can silently deny (Android 11+ background location dialog
                // blocked by the platform; Android 13+ storage READ
                // auto-denied with no dialog at all) is NOT a human refusal —
                // but the old code read it as one and HALTED the whole chain
                // for the session on the HOME screen. Skip it here; the Setup
                // screen's run takes it through the fallbackOpen walk.
                popupsOnly && step.silentDenyPossible -> advancePast(step)

                // v1.23.73 (audit APP-02): an OPTIONAL step's denial is a
                // declined convenience (storage / local network / DND /
                // EMUI autostart), never a session halt — the halt used to
                // wedge the chain here with the critical Settings walks
                // still ahead, permanently ("storage deny → setup stuck
                // forever"). The completion gate already excludes optional
                // steps (the !it.optional all-check below); the denial path
                // now agrees with it.
                step.optional -> advancePast(step)

                // Still denied with no fallback = the human refused.
                else -> {
                    armedStepKey = null
                    // v1.23.47 (full-project audit F-35): the
                    // Don't-ask-again WEDGE EXIT. If the system says it
                    // will never show this step's dialog again, a re-arm
                    // can only ever replay an instant denied — the step
                    // would be wedged forever and the red shield with it.
                    // Send the holder (usually the owner, mid-setup) to
                    // THIS APP's App-Info page, where the permission can
                    // be granted by hand. Rationale==false is only trusted
                    // HERE, after an actual denial result — before a first
                    // ask it also reads false and would misfire.
                    // v1.23.70 (audit #14): the rationale is now read for
                    // a permission that is actually DENIED. The old code
                    // read step.runtimePermissions.first() — when that
                    // FIRST permission was ALREADY GRANTED (multi-perm
                    // steps like camera+mic, camera+sms),
                    // shouldShowRequestPermissionRationale(granted) is
                    // always false, so the SIBLING's very first ordinary
                    // deny looked like a Don't-ask-again wedge and popped
                    // App-Info even in popupsOnly mode — the misfire.
                    val deniedPerm = step.runtimePermissions.firstOrNull {
                        androidx.core.content.ContextCompat.checkSelfPermission(
                            context, it,
                        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                    val activity = context as? android.app.Activity
                    if (deniedPerm != null && activity != null &&
                        !activity.shouldShowRequestPermissionRationale(deniedPerm)
                    ) {
                        android.util.Log.w(
                            "NativePermissionChain",
                            "step ${step.key} permanently denied (Don't-ask-again) — " +
                                "opening App-Info so it can be granted by hand"
                        )
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    android.net.Uri.fromParts("package", context.packageName, null)
                                )
                            )
                        }
                    }
                    NativeChainSession.haltedThisSession = true
                }
            }
        }
    }

    // --- OWNER RE-ARM: the hidden 7-tap on the decoy title and the Setup
    //     screen's RUN AUTOMATIC SETUP button bump armRequests. One fresh
    //     chain run in THIS process — even after a halt, even when the
    //     one-shot install gate is long consumed.
    var ownerArmSeq by rememberSaveable { mutableIntStateOf(0) }
    // v1.23.33 (audit M-28): the arm CONSUMED by a completed run. The old
    // gate keyed on `ownerArmSeq == 0` — after ONE owner-arm the counter
    // never returned to 0, so every later entry skipped the "everything
    // critical granted -> stay silent" gate and optional popups
    // (storage/local-network) fired on every entry for the process's life,
    // breaking the documented stay-silent-forever rule.
    var consumedArmSeq by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        NativeChainSession.armRequests.collect { seq ->
            // v1.23.57 (full audit I-1): only a GENUINELY NEW arm resets the
            // run. armRequests is a StateFlow — it re-emits its CURRENT
            // value to every new collector, and this LaunchedEffect re-runs
            // on every re-entry into composition (Home<->Setup navigation,
            // activity recreation). With the old `seq > 0` check, the
            // re-collector wiped cursor/started/awaitingReturn/armedStepKey
            // right after rememberSaveable restored them — the F-36
            // mid-flight-recovery fix was dead code in every real recovery
            // path, and the popup barrage re-fired after any rotation.
            if (seq > 0 && seq != ownerArmSeq) {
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
    // self-fires on fresh entries into the kid home screen while a critical
    // permission is still missing — the dialogs pop over the HOME screen,
    // exactly like the owner's screenshot. Within one process a single
    // refusal (Deny, or a Settings page left without granting) parks the
    // chain quietly, so the holder is never nagged in a loop; the shield
    // FAB / the hidden 7-tap re-arm.
    //
    // v1.23.47 (full-project audit F-35): the every-entry auto-fire is now
    // bounded to the OWNER-ARM WINDOW — a FRESH unconsumed arm cuts
    // through exactly once (unchanged), and every other entry fires only
    // within 10 minutes of the last owner arm. The first user of a kid
    // phone is usually the KID: an unbounded every-entry barrage invited
    // a Don't-ask-again press that wedged the step forever (see the
    // App-Info exit in the launcher's refusal branch). Outside the window
    // the chain stays silent; the shield (long-press, v1.23.47 F-38), the
    // hidden 7-tap and the Setup screen's RUN AUTOMATIC SETUP all arm
    // fresh and open the window again.
    LaunchedEffect(loaded, allCritical, ownerArmSeq) {
        if (!loaded || started || NativeChainSession.haltedThisSession) {
            return@LaunchedEffect
        }
        val freshArm = ownerArmSeq != 0 && ownerArmSeq != consumedArmSeq
        val withinArmWindow =
            NativeChainSession.lastOwnerArmAtMs > 0L &&
                android.os.SystemClock.elapsedRealtime() - NativeChainSession.lastOwnerArmAtMs <
                10 * 60_000L
        if (!freshArm && !withinArmWindow) {
            // No arm in the last 10 minutes — never a surprise barrage.
            return@LaunchedEffect
        }
        if (!freshArm && allCritical) {
            // Inside the window but nothing to ask — stay silent (a fresh
            // arm still cuts through once, consuming itself, so a completed
            // setup's re-arm verifies and goes quiet as before).
            return@LaunchedEffect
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
            // v1.23.33 (audit M-28): and the arm that started this run is
            // consumed — a later entry obeys the stay-silent gate again.
            if (ownerArmSeq != 0 && ownerArmSeq != consumedArmSeq) {
                consumedArmSeq = ownerArmSeq
            }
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
            runtimeLauncher.launch(step.runtimePermissions.toTypedArray())
        } else {
            awaitingReturn = true
            armedStepKey = step.key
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
                        } else if (step.optional) {
                            // v1.23.73 (audit APP-02): an optional walk that
                            // came back ungranted SKIPS — see the denial
                            // branch; never a halt, never a wedge.
                            armedStepKey = null
                            advancePast(step)
                        } else {
                            armedStepKey = null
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
