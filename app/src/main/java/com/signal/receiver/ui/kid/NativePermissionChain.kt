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
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// v1.10.6 NATIVE PERMISSION CHAIN (kid build)
//
// The parent asked for the custom "Permission Setup" screen (v1.10.3 card UI
// with Try again / Skip buttons) to be REMOVED: pressing its buttons just
// opened the native system prompt anyway, so the card layer was a useless
// middleman. What the parent wants is the app asking for permissions purely
// the NATIVE way:
//
//   - runtime permissions (location / camera+mic / calls+SMS)
//     → the system permission dialog, one after another, no app UI in between
//   - special permissions (all-the-time location, overlay, battery exemption,
//     full-screen alerts, DND, accessibility screenshot service, device
//     admin, notification access, usage access) → their system Settings page /
//     native system dialog opens directly
//
// The chain fires automatically on kid-app launch while critical permissions
// are missing. Every time the user comes back from a Settings page the chain
// checks the live system state: granted → the next missing permission fires;
// NOT granted → the chain halts quietly for the rest of this process session
// (never fights the user twice in one sitting; re-arms on the next real app
// launch). The red security FAB + STATUS screen remain the manual path, and
// the v1.10.1 catch-up keeps signals flowing no matter what.
// ---------------------------------------------------------------------------

/** Process-scoped (in-memory) state for the native chain. Resets when the
 *  process dies — i.e. on the next real launch of the app. */
object NativeChainSession {
    /** True once the user returned from a Settings page WITHOUT granting —
     *  the chain stays silent until the next app launch. */
    @Volatile
    var haltedThisSession: Boolean = false
}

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
)

/** The ordered steps, kid build — same order as the v1.10.3 flow: runtime
 *  dialogs first (fast, no context switch), then the special-access pages.
 *  Version-gated steps (full-screen < 14, screenshot < 11) report granted on
 *  old Androids and are skipped automatically. v1.22.6: notifications is
 *  intentionally ABSENT (see the note at the removed step — stealth). */
private fun nativeSteps(context: Context): List<NativePermStep> {
    if (!AppMode.KID) return emptyList()
    return listOf(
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
            key = "location_background",
            isRuntime = false,
            check = { it.hasLocationPermission() },
            open = { it.launchLocationSettings() },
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
        ),
        NativePermStep(
            key = "battery",
            isRuntime = false,
            check = { it.isBatteryOptimizationExempt() },
            open = { it.requestBatteryOptimizationExemption() },
        ),
        NativePermStep(
            key = "fullscreen",
            isRuntime = false,
            check = { it.canUseFullScreenIntent() },
            open = { it.openFullScreenIntentSettings() },
        ),
        NativePermStep(
            key = "dnd",
            isRuntime = false,
            check = { it.hasDndAccess() },
            open = { it.openDndSettings() },
        ),
        NativePermStep(
            key = "screenshot",
            isRuntime = false,
            check = { it.isScreenshotServiceEnabled() },
            open = { it.openAccessibilitySettings() },
        ),
        NativePermStep(
            key = "device_admin",
            isRuntime = false,
            check = { it.isDeviceAdminEnabled() },
            open = { it.requestDeviceAdmin() },
        ),
        NativePermStep(
            key = "notification_access",
            isRuntime = false,
            check = { it.isNotificationListenerEnabled() },
            open = { it.openNotificationListenerSettings() },
        ),
        NativePermStep(
            key = "usage_access",
            isRuntime = false,
            check = { it.isUsageAccessGranted() },
            open = { it.openUsageAccessSettings() },
        ),
    )
}

/**
 * Headless replacement for the v1.10.3 PermissionFlowScreen — call it from
 * the kid home screen; it renders NOTHING and only fires native prompts.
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
    val steps = remember { nativeSteps(context) }

    // Cursor into [steps]: the step the chain is currently working on.
    var cursor by remember { mutableIntStateOf(0) }
    // True once the chain has actually started asking (gates the engine on
    // the permission state being loaded AND something being missing).
    var started by remember { mutableStateOf(false) }
    // True while a Settings page / system dialog opened by the chain is on
    // top — only then does a later ON_RESUME count as "the user came back".
    var awaitingReturn by remember { mutableStateOf(false) }

    // One launcher serves every runtime step. Granted or denied, the chain
    // simply moves on to the next step — the dialog WAS the ask. (A denied
    // runtime permission is never re-asked in the same session; the FAB /
    // STATUS screen and the next app launch cover the retry.)
    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        viewModel.refresh()
        cursor += 1
    }

    // v1.17.4: scope for the delayed re-check below (MIUI/ColorOS grace).
    val chainScope = rememberCoroutineScope()

    // --- Start trigger: fires once the real permission state has loaded and
    //     a critical permission is still missing. Never re-fires for this
    //     composition once started; [NativeChainSession] survives
    //     recompositions so a halted chain stays halted.
    LaunchedEffect(loaded, allCritical) {
        if (loaded && !allCritical && !started &&
            !NativeChainSession.haltedThisSession
        ) {
            started = true
        }
    }

    // --- Engine: entered a step -> skip if granted (cursor bump re-fires
    //     this effect), else fire its NATIVE ask. Keyed on (cursor, started)
    //     so the start trigger and every advance re-run it.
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
        if (step.isRuntime) {
            awaitingReturn = false
            runtimeLauncher.launch(step.runtimePermissions.toTypedArray())
        } else {
            awaitingReturn = true
            // Small beat before the context switch so the launcher animation
            // can settle; still on the same step (not halted, not granted,
            // still awaiting) when the delay ends.
            delay(600)
            if (awaitingReturn && !step.check(pm) &&
                !NativeChainSession.haltedThisSession
            ) {
                step.open(pm)
            }
        }
    }

    // --- Return detection for Settings pages / system dialogs: granted ->
    //     next step; returned WITHOUT granting -> halt quietly for this
    //     session (no trap, no loop of Settings pages).
    //     v1.17.4 (audit): some ROMs (MIUI, ColorOS) resume the activity a
    //     BEAT before the grant commit becomes visible to PackageManager —
    //     the single immediate check then saw "not granted" and halted the
    //     whole chain for the session even though the user HAD granted it.
    //     A 400 ms delayed re-check now catches that; only a REAL miss
    //     (still ungranted after the beat) halts the chain.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && awaitingReturn) {
                awaitingReturn = false
                viewModel.refresh()
                val step = steps.getOrNull(cursor)
                if (step != null && step.check(pm)) {
                    cursor += 1
                } else if (step != null) {
                    chainScope.launch {
                        delay(400)
                        if (!step.check(pm)) {
                            NativeChainSession.haltedThisSession = true
                        } else {
                            // The grant just was not visible yet — continue
                            // the chain exactly as an instant success would.
                            viewModel.refresh()
                            cursor += 1
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
