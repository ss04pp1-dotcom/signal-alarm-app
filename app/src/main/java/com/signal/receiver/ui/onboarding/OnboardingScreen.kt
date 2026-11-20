package com.signal.receiver.ui.onboarding

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.ui.kid.NativeChainSession
import com.signal.receiver.ui.kid.NativePermissionChain
import com.signal.receiver.util.AppMode
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Onboarding screen — explains each permission and links to the OS settings
 * page that grants it. Marked done once all critical permissions are granted.
 *
 * v1.23.1 (kid build): this screen is NEVER auto-opened on app entry — the
 * kid app always opens on the decoy Home, where the missing permissions pop
 * up by themselves (POPUPS ONLY since v1.23.2 — Home never opens a Settings
 * page). The ONLY way in is the red SHIELD FAB on the Home screen (the big
 * amber RUN AUTOMATIC SETUP button is removed — the shield inherited its
 * job), and it disappears for good once every permission is granted. The
 * full (owner) flavor keeps its own entry points unchanged.
 *
 * Note: this screen is intentionally simple. We don't block app launch on
 * it because the user might need to receive an alarm during onboarding.
 */
@Composable
fun OnboardingScreen(
    onCompleted: () -> Unit,
    homeViewModel: HomeViewModel = viewModel(),
) {
    val state by homeViewModel.ui.collectAsState()
    val context = LocalContext.current
    val permissionManager = remember { SignalApp.get(context).permissionManager }
    val coroutineScope = rememberCoroutineScope()

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) homeViewModel.refresh() }

    // One-tap runtime grant for camera + microphone (falls back to the manual
    // Settings button if the user previously chose "Don't ask again").
    val cameraMicPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { homeViewModel.refresh() }

    // One-tap runtime grant for location (fine + coarse). The background
    // "Allow all the time" toggle can NOT be granted from a dialog on
    // Android 11+ — that needs the manual Settings button on the same card.
    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { homeViewModel.refresh() }

    // v1.9.0 One-tap runtime grant for the CALLS + SMS report (kid phone).
    // Falls back to the manual Settings button if permanently denied.
    val callsSmsPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { homeViewModel.refresh() }

    // v1.12.0 One-tap runtime grant for the FILE MANAGER on Android 10 and
    // below (on Android 11+ the All-files-access Settings toggle is used —
    // it cannot be granted from a dialog).
    val storagePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { homeViewModel.refresh() }

    // v1.22.35 (targetSdk 37) LOCAL NETWORK: Android 17 locks LAN sockets
    // behind ACCESS_LOCAL_NETWORK for apps targeting API 37+. Both phones
    // in a realtime session need it when they share one Wi-Fi. The card
    // self-hides below Android 17 (the permission exists from 16 but is
    // only enforced at 17).
    val localNetworkPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { homeViewModel.refresh() }

    // v1.23.10 LIVE STATUS (field report 2026-11-05: "setup theke
    // permission deuyar poro kid app er setup screen e OK ashe na — kono
    // Grant e abar chaple tokhon OK hoy, tai bujhte oshubidha hoy je konta
    // dilam ar konta baki thaklo"). The OK/Pending rows used to move ONLY
    // when something explicitly called refresh() — a runtime-dialog
    // callback (the Grant buttons) or an ARMED chain ask. A parent who
    // opened a Settings page straight from one of the cards (Open
    // Accessibility Settings, Open Settings…), flipped the toggle and
    // pressed BACK landed on STALE "Pending" rows, with no way to tell
    // what was already granted and what was still missing short of
    // tapping Grant again. This screen now re-reads the live state by
    // itself, two ways:
    //   • ON_RESUME — the instant this screen is on top again after ANY
    //     Settings walk (the exact moment the parent comes back; the same
    //     pattern the owner Settings screen has used since v1.18.0);
    //   • every second while the screen is composed — covers ROMs whose
    //     grant commits only become visible a beat after the return (the
    //     chain carries 400–500 ms grace delays for exactly that reason),
    //     system dialogs that render over the app without a full pause,
    //     and pre-flips the rows while the user is still inside Settings,
    //     so the answer is already on screen the moment they return.
    // refreshPermissions() is LOCAL-ONLY (checkSelfPermission /
    // Settings-can-read calls — milliseconds, zero network): the poll can
    // run for the lifetime of the screen without ever stacking the
    // 15 s-bounded FCM/Firestore housekeeping refresh() also performs.
    // The native chain's own ON_RESUME logic is untouched — its
    // advancement guards (armedStepKey / awaitingReturn) are orthogonal
    // to this refresh; both may fire on the same resume safely.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                homeViewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(Unit) {
        // Correct the rows immediately on entry (a fresh navigation here
        // does NOT re-fire ON_RESUME), then keep them live.
        homeViewModel.refreshPermissions()
        while (isActive) {
            delay(1_000)
            homeViewModel.refreshPermissions()
        }
    }

    // v1.22.36: the native auto-grant chain (kid build) now ALSO runs while
    // the parent sits on this Setup screen — previously it only lived on the
    // kid home, so a parent who landed here saw nothing happen automatically.
    // Only one instance is composed at a time (navigating here disposes the
    // home screen's), and the chain self-returns on the full flavor.
    // v1.23.2: FULL mode here — popups, system dialogs AND the Settings
    // walks (the shield brought the holder here precisely to run them).
    NativePermissionChain(
        loaded = state.loaded,
        allCritical = state.allCritical,
        viewModel = homeViewModel,
        popupsOnly = false,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Setup", style = MaterialTheme.typography.headlineMedium, color = Amber)
        Text(
            "This app needs a few permissions to ensure alarms fire even when the screen is off or the app is closed. " +
                "Tap each item to grant it.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // v1.23.10 LIVE SETUP PROGRESS (same field report: "bujhte
        // oshubidha hoy je konta dilam ar konta baki thaklo"). One line,
        // at the top, that answers exactly that question — which items are
        // done and which are still left — without scrolling the cards.
        // Mirrors the status cards below ONE-TO-ONE (same gates, same
        // booleans), so the count always agrees with the OK/Pending
        // badges on screen: "ROM background" mirrors its always-OK card
        // (no Android API can read those switches), and the Android 13+
        // restricted-settings entry appears only while the accessibility
        // service is still off — exactly like its card — and vanishes with
        // it once the service is on.
        val trackedPermissions = buildList {
            add("Location" to state.permLocation)
            add("Camera & Mic" to (state.permCamera && state.permMicrophone))
            add("Overlay" to state.permOverlay)
            // v1.23.33 (audit L-43): "Restricted settings" is a HINT step
            // for the same grant as "Screenshot" (the TIRAMISU walk that
            // leads to enabling the accessibility service) — it used to
            // count the SAME missing permission twice in the progress line.
            add("Screenshot" to state.permScreenshot)
            if (!AppMode.KID) add("Notifications" to state.permNotifications)
            add("Full-Screen Intent" to state.permFullScreen)
            add("Do Not Disturb" to state.permDnd)
            add("Battery" to state.permBattery)
            add("ROM background" to true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
                add("Local Network" to state.permLocalNetwork)
            }
            if (AppMode.KID) {
                add("Removal protection" to state.permDeviceAdmin)
                add("Usage access" to state.permUsage)
                add("Notification access" to state.permNotifListener)
                add("Calls & SMS" to state.permCallsSms)
                add("All files" to state.permFiles)
            }
        }
        val grantedCount = trackedPermissions.count { it.second }
        val pendingNames = trackedPermissions.filter { !it.second }.map { it.first }
        Text(
            if (pendingNames.isEmpty()) {
                "All permissions granted."
            } else {
                "Granted $grantedCount of ${trackedPermissions.size} — still pending: " +
                    pendingNames.joinToString() + "."
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (pendingNames.isEmpty()) Success else MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // v1.22.36 KID AUTO-SETUP (field report 2026-10-31: "ask every
        // permission automatically, one after another, as popups — don't
        // walk me through Settings"). One tap re-runs the native chain
        // right here: it skips everything already granted, then asks each
        // MISSING permission in order — system runtime popups appear over
        // this screen one after another (tap Allow on each), and where the
        // OS only allows a Settings page (accessibility, battery, device
        // admin, overlay, notification access, usage, all files…) the
        // chain opens that exact page — flip the toggle, press BACK, and
        // the next ask fires the moment this screen is on top again.
        // v1.23.0: the auto-press BOT is REMOVED (owner request) — the
        // holder taps Allow / toggles the switches themselves; the
        // "automatic" part is that the app chains every ask by itself,
        // with zero navigation between steps.
        // v1.23.2: this screen is reached ONLY via the red shield FAB on
        // the Home screen (the big amber Home button is gone); this
        // in-screen button stays as the re-run after a refusal.
        if (AppMode.KID) {
            Button(
                onClick = { NativeChainSession.requestOwnerArm() },
                colors = ButtonDefaults.buttonColors(containerColor = Amber),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text("RUN AUTOMATIC SETUP", color = Color.Black, fontWeight = FontWeight.Bold)
            }
            Text(
                "One tap: this phone asks for every missing permission by itself, one " +
                    "after another — keep it in your hand and tap Allow on each popup. " +
                    "For the few permissions Android only allows in Settings (accessibility, " +
                    "battery, admin, notification access…), the exact page opens: flip the " +
                    "switch, press BACK, and the next ask fires automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        OnboardingCard(
            title = "0. Location",
            description = "Required for anti-theft live tracking. 1) Tap Grant and choose 'While using the app'. 2) Then open Settings and switch Location to 'Allow all the time' (required for remote tracking while the screen is off).",
            status = state.permLocation,
            buttonLabel = "Grant",
            settingsLabel = "Open Settings for 'Allow all the time'",
            onOpenSettings = { permissionManager.launchLocationSettings() },
        ) {
            locationPermission.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                )
            )
        }
        
        OnboardingCard(
            title = "0.1 Camera & Microphone",
            description = "Required for stealth photos and ambient audio recording. Tap Grant and Allow both. If the popup doesn't appear (permanently denied), use the manual Settings button below.",
            status = state.permCamera && state.permMicrophone,
            buttonLabel = "Grant",
            settingsLabel = "Open Settings manually",
            onOpen = {
                cameraMicPermission.launch(
                    arrayOf(
                        Manifest.permission.CAMERA,
                        Manifest.permission.RECORD_AUDIO,
                    )
                )
            },
            onOpenSettings = { permissionManager.launchCameraSettings() },
        )

        
        OnboardingCard(
            title = "0.2 Display Over Other Apps",
            description = "CRITICAL: Allows camera and audio recording to start even when the app is closed/swiped away from recents.",
            status = state.permOverlay,
            buttonLabel = "Grant in Settings",
        ) {
            permissionManager.launchOverlaySettings()
        }

        // v1.22.34 HAND STEP #1 for Android 13+ sideloaded installs: the
        // ⋮ "Allow restricted settings" unlock. Without it the NEXT card's
        // accessibility toggle stays hard-blocked by the OS ("Restricted
        // setting" notice) — and no app can take this tap for the holder:
        // it can ask for their PIN, and the auto-grant bot does not exist
        // before its own accessibility seed. Shown ONLY while the
        // accessibility service is still off (once it is on, the lock is
        // provably lifted — that is the status proxy; there is no API to
        // read the lock state directly).
        if (com.signal.receiver.util.AppMode.KID &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !state.permScreenshot
        ) {
            OnboardingCard(
                title = "0.25 Allow Restricted Settings (Android 13+)",
                description = "Android blocks sensitive permissions (Accessibility, Notification access, " +
                    "Device admin) for apps installed outside the Play Store. ONE time only: " +
                    "open App Info (button below), tap the ⋮ menu (top-right) → \"Allow restricted settings\" " +
                    "→ confirm with your PIN/pattern, then come back. " +
                    "If the ⋮ item is missing, first tap our accessibility toggle in the next card once " +
                    "(a \"Restricted setting\" notice appears — that makes the ⋮ item show up), then do this step.",
                status = state.permScreenshot,
                buttonLabel = "Open App Info",
            ) {
                permissionManager.openAppSettings()
            }
        }

        OnboardingCard(
            title = "0.3 Screenshot Capture (Accessibility)",
            description = "Required for remote SCREENSHOT capture (Android 11+). Open Accessibility settings, find \"${stringResource(R.string.screenshot_service_label)}\" and turn it ON. ONE time only — it stays on forever, even after reboot, and never asks again.",
            status = state.permScreenshot,
            buttonLabel = "Open Accessibility Settings",
        ) {
            permissionManager.openAccessibilitySettings()
        }

        // v1.22.36: KID hides this card. The kid flavor's manifest strips
        // POST_NOTIFICATIONS on purpose (the "no notification of ANY kind"
        // stealth contract — every foreground service still runs, the OS
        // just does not display their notifications, and the siren still
        // plays at full volume through the alarm stream). Requesting an
        // UNDECLARED permission on Android 13+ shows NO dialog at all — the
        // system auto-denies instantly — so the Grant button looked
        // completely dead (field report 2026-10-31). The chain (v1.22.6)
        // and the kid status rows already omit this step; this card was
        // the last place it surfaced. FULL keeps it: the owner's own app
        // does declare and request POST_NOTIFICATIONS.
        if (!AppMode.KID) {
            OnboardingCard(
                title = "1. Notifications",
                description = "Required to show the alarm foreground notification on Android 13+.",
                status = state.permNotifications,
                buttonLabel = "Grant",
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    permissionManager.openAppSettings()
                }
            }
        }

        OnboardingCard(
            title = "2. Full-Screen Intent",
            description = "Allows the alarm to overlay the lock screen with the alarm UI. On Android 14+ this opens the system page where you must toggle the permission on.",
            status = state.permFullScreen,
            buttonLabel = "Open Settings",
        ) {
            permissionManager.openFullScreenIntentSettings()
        }

        OnboardingCard(
            title = "3. Do Not Disturb Access",
            description = "Lets the alarm stream bypass DND. (Recommended, not strictly required.)",
            status = state.permDnd,
            buttonLabel = "Open Settings",
        ) {
            permissionManager.openDndSettings()
        }

        OnboardingCard(
            title = "4. Battery Optimization",
            description = "Exempt this app from battery optimization so the system doesn't kill it during Doze.",
            status = state.permBattery,
            buttonLabel = "Exempt",
        ) {
            permissionManager.requestBatteryOptimizationExemption()
        }

        OnboardingCard(
            title = "5. Manufacturer Background Settings",
            description = "On some ROMs (Xiaomi, Huawei, Oppo, Vivo, Samsung) you also need to enable autostart in their system settings. We'll try to open the right page.",
            status = true, // no API to reliably detect; can't be auto-checked
            buttonLabel = "Open ROM Settings",
        ) {
            permissionManager.openManufacturerBackgroundSettings()
        }

        // v1.22.35 (targetSdk 37) LOCAL NETWORK — shared card (parent phone
        // AND kid phone: a realtime session needs BOTH peers to hold the
        // permission for LAN-direct media). Android 17 enforces it for
        // target-37 apps; without the grant the link still works through
        // the STUN/TURN relay (needs internet, a bit slower) — hence
        // optional, never counted in allCritical. Shown only on Android
        // 17+, where the permission is both requestable and enforced.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            OnboardingCard(
                title = "5.5 Local Network (Android 17+)",
                description = "Needed for direct phone-to-phone live streaming when both phones are on the same Wi-Fi (Android 17 security rule for apps built for the newest Android). Tap Grant and Allow. Optional — without it live streaming still works over the internet relay.",
                status = state.permLocalNetwork,
                buttonLabel = "Grant",
            ) {
                localNetworkPermission.launch(
                    arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK)
                )
            }
        }

        // Uninstall protection (protected/kid build only). While this is
        // enabled, Android refuses to uninstall the app until the device
        // admin is deactivated in Settings — the practical "can't be
        // removed by the holder" barrier the owner asked for.
        if (com.signal.receiver.util.AppMode.KID) {
            // v1.23.87 (the "admin feature phone refuse kore disse" round):
            // the manual second path. Several ROMs refuse the direct
            // activation DIALOG for sideloaded apps while accepting the very
            // same admin through the system's device-admin LIST — when the
            // Enable button keeps failing, this opens that list so the
            // toggle flips by hand. The card body stays as-is (the direct
            // dialog is still the first, cleanest path).
            if (!state.permDeviceAdmin) {
                Text(
                    "The Activate dialog refused by this phone? Open the device admin list and flip the toggle there instead:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { permissionManager.openDeviceAdminSettings() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Open Device Admin List")
                }
            }
            OnboardingCard(
                title = "6. Protection Against Removal",
                description = "Activates device admin so this app cannot be uninstalled from the launcher. " +
                    "To remove it later you would first have to deactivate the admin in Settings → Security → Device admin apps. " +
                    "If the Activate dialog refuses, use the \"Open Device Admin List\" button above and flip the toggle there.",
                status = state.permDeviceAdmin,
                buttonLabel = if (state.permDeviceAdmin) "Active" else "Enable Protection",
            ) {
                if (!state.permDeviceAdmin) permissionManager.requestDeviceAdmin()
            }

            // v1.7.4 APP USAGE — lets the owner's phone ask this phone which
            // apps were used in the last 24 h. Granted once by hand here.
            OnboardingCard(
                title = "7. App Usage Access (optional)",
                description = "Lets the owner's phone request a report of which apps were used " +
                    "in the last 24 h and for how long — the same data as the system's Screen time. " +
                    "Open the list, tap this app and allow usage access. ONE time only.",
                status = state.permUsage,
                buttonLabel = "Open Usage Access Settings",
            ) {
                permissionManager.openUsageAccessSettings()
            }

            // v1.9.0 NOTIFICATION ACCESS — WhatsApp / Messenger alerts the
            // owner can read on demand (the most powerful monitoring signal).
            OnboardingCard(
                title = "8. Notification Access (optional)",
                description = "Lets the owner's phone request a report of the notifications this " +
                    "device received (WhatsApp, Messenger and every other app) from the last 48 h. " +
                    "Open the list, tap this app and allow notification access. ONE time only — " +
                    "it survives reboots and never asks again.",
                status = state.permNotifListener,
                buttonLabel = "Open Notification Access Settings",
            ) {
                permissionManager.openNotificationListenerSettings()
            }

            // v1.9.0 CALLS + SMS — who called / texted, readable on demand.
            // v1.23.0: the group now also carries READ_PHONE_STATE (the
            // automatic call recorder's telephony watcher) — same one
            // dialog, three permissions.
            OnboardingCard(
                title = "9. Calls & SMS (optional)",
                description = "Lets the owner's phone request a report of the last calls and SMS " +
                    "messages (who, when, how long / message text) on this device, and — when " +
                    "call recording is turned on from the owner's phone — record this phone's " +
                    "calls. Tap Grant and Allow all three permissions. If the popup doesn't " +
                    "appear, use the manual Settings button below.",
                status = state.permCallsSms,
                buttonLabel = "Grant",
                settingsLabel = "Open Settings manually",
                onOpenSettings = { permissionManager.openAppSettings() },
            ) {
                callsSmsPermission.launch(
                    arrayOf(
                        Manifest.permission.READ_CALL_LOG,
                        Manifest.permission.READ_SMS,
                        Manifest.permission.READ_PHONE_STATE,
                    )
                )
            }

            // v1.12.0 FILE MANAGER — browse + download this phone's files from
            // the owner's phone, exactly like a file manager. ONE time only:
            // on Android 11+ it is the "All files access" toggle; on Android
            // 10 and below a normal permission popup.
            OnboardingCard(
                title = "10. All Files Access (optional)",
                description = "Lets the owner's phone browse and download this device's files " +
                    "(photos, downloads, WhatsApp media, documents) like a file manager. " +
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                        "Open the toggle page and allow 'Allow access to manage all files'. ONE time only — it survives reboots."
                    else
                        "Tap Grant and Allow. ONE time only.",
                status = state.permFiles,
                buttonLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    "Open All Files Access Settings" else "Grant",
                settingsLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) null
                    else "Open Settings manually",
                onOpenSettings = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) null
                    else ({ permissionManager.openAppSettings() }),
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    permissionManager.openAllFilesAccessSettings()
                } else {
                    storagePermission.launch(
                        arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Button(
            onClick = {
                // v1.23.57 (full audit U-6): the DataStore write rides the APP
                // scope — the composition-scoped launch was raced by
                // onCompleted()'s navigation (popUpTo inclusive disposes this
                // screen and cancels its scope), so onboardingDone could stay
                // false: the permission watchdog stayed suppressed and the
                // kid chain re-armed on every open.
                SignalApp.get(context).appScope.launch {
                    runCatching {
                        SignalApp.get(context).settingsStore.setOnboardingDone(true)
                    }
                }
                onCompleted()
            },
            enabled = state.allCritical,
            colors = ButtonDefaults.buttonColors(containerColor = Amber),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text("CONTINUE", color = Color.Black, fontWeight = FontWeight.Bold)
        }
        if (!state.allCritical) {
            // v1.23.33 (audit M-35): the hint names what is ACTUALLY still
            // missing. The old fixed list named 3 of the 8 critical grants —
            // following it to the letter left CONTINUE disabled with zero
            // explanation why.
            val pending = buildList {
                if (!com.signal.receiver.util.AppMode.KID && !state.permNotifications) add("Notifications")
                if (!state.permFullScreen) add("Full-Screen")
                if (!state.permBattery) add("Battery")
                if (!state.permLocation) add("Location")
                if (!state.permMicrophone) add("Microphone")
                if (!state.permCamera) add("Camera")
                if (!state.permOverlay) add("Overlay")
                if (!state.permScreenshot) add("Screenshot")
            }
            Text(
                "Still needed to continue: " +
                    (if (pending.isEmpty()) "all critical permissions" else pending.joinToString(", ")) +
                    ".",
                color = Error,
            )
        }
    }
}

@Composable
private fun OnboardingCard(
    title: String,
    description: String,
    status: Boolean,
    buttonLabel: String,
    settingsLabel: String? = null,
    onOpenSettings: (() -> Unit)? = null,
    onOpen: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, fontWeight = FontWeight.SemiBold, color = Amber)
                Text(
                    if (status) "OK" else "Pending",
                    color = if (status) Success else Error,
                )
            }
            Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (settingsLabel != null && onOpenSettings != null) {
                OutlinedButton(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(settingsLabel) }
            }
            Button(
                onClick = onOpen,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text(buttonLabel) }
        }
    }
}
