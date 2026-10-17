package com.signal.receiver.ui.kid

import android.Manifest
import android.app.Activity
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DataUsage
import androidx.compose.material.icons.filled.DoNotDisturbOn
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import com.signal.receiver.permission.PermissionManager
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// v1.10.3 SEQUENTIAL PERMISSION FLOW (kid build)
//
// The parent asked: whenever the kid app is opened and ANY permission is
// still missing, the app should ask for ALL permissions automatically —
// one after another ("ak er por ak") — instead of waiting for the holder
// to find the hidden status button and tap through every card by hand.
//
// This screen walks an ordered list of steps. Already-granted steps are
// skipped silently. Runtime permissions (location / camera / calls+SMS /
// notifications) are asked via the system dialog; special permissions
// (overlay / battery / accessibility / device admin / notification access /
// usage access / full-screen / DND) auto-open their Settings page, and the
// moment the user returns with the grant in place the flow advances to the
// next step on its own. Every step can be retried or skipped, nothing is
// forced, and the red security FAB + STATUS + ONBOARDING screens remain
// untouched as the manual path.
// ---------------------------------------------------------------------------

/** Session-scoped (in-memory) state for the auto permission flow. It resets
 *  when the process dies — i.e. on the next real launch of the app — so the
 *  flow politely re-appears next time, but never fights the user twice in
 *  one sitting. */
object PermissionFlowSession {
    @Volatile
    var deferredThisSession: Boolean = false
}

/** Per-step machine states. */
private enum class FlowPhase {
    /** Step just entered: check it, then fire its action automatically. */
    ENTER,

    /** Settings page / system dialog was opened; waiting for the user to
     *  come back (detected via ON_PAUSE → ON_RESUME of this screen). */
    AWAIT_RETURN,

    /** The user came back WITHOUT granting. Offer retry / skip. */
    RETURNED_UNGRANTED,

    /** The runtime dialog can never be shown again (permanently denied).
     *  Offer the manual App-Settings path / skip. */
    NEEDS_MANUAL,

    /** All steps walked; show the summary. */
    DONE,
}

private enum class StepKind { RUNTIME, SETTINGS }

private data class PermStep(
    val key: String,
    val title: String,
    val description: String,
    val icon: ImageVector,
    val kind: StepKind,
    /** Fresh, synchronous truth — read from the system, never cached. */
    val check: (PermissionManager) -> Boolean,
    /** SETTINGS steps: opens the system page / confirmation dialog. */
    val open: (PermissionManager) -> Unit = {},
    /** RUNTIME steps: permissions passed to the system dialog. */
    val runtimePermissions: List<String> = emptyList(),
)

/** The ordered steps, kid build. Runtime dialogs first (fast, no context
 *  switch), then the special-access Settings pages. Version-gated steps
 *  (notifications < 13, full-screen < 14, screenshot < 11) report granted
 *  on old Androids and are skipped automatically by the ENTER check. */
private fun kidSteps(context: Context): List<PermStep> {
    if (!AppMode.KID) return emptyList()
    val screenshotLabel = context.getString(R.string.screenshot_service_label)
    return listOf(
        PermStep(
            key = "location_foreground",
            title = "Location — while using",
            description = "Choose \"While using the app\" in the popup. The next step makes it permanent.",
            icon = Icons.Filled.LocationOn,
            kind = StepKind.RUNTIME,
            check = { it.hasForegroundLocation() },
            runtimePermissions = listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        ),
        PermStep(
            key = "location_background",
            title = "Location — all the time",
            description = "In the app's Settings page that just opened: Permissions → Location → " +
                "\"Allow all the time\". Needed so tracking keeps working with the screen off.",
            icon = Icons.Filled.LocationOn,
            kind = StepKind.SETTINGS,
            check = { it.hasLocationPermission() },
            open = { it.launchLocationSettings() },
        ),
        PermStep(
            key = "camera_microphone",
            title = "Camera & Microphone",
            description = "Tap \"Allow\" for both in the popup. If no popup appears, use the manual " +
                "button shown after this step.",
            icon = Icons.Filled.PhotoCamera,
            kind = StepKind.RUNTIME,
            check = { it.hasCameraPermission() && it.hasMicrophonePermission() },
            runtimePermissions = listOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
            ),
        ),
        PermStep(
            key = "calls_sms",
            title = "Calls & SMS",
            description = "Tap \"Allow\" for both in the popup so the phone owner can see the call " +
                "and message report.",
            icon = Icons.Filled.Call,
            kind = StepKind.RUNTIME,
            check = { it.hasCallSmsPermissions() },
            runtimePermissions = listOf(
                Manifest.permission.READ_CALL_LOG,
                Manifest.permission.READ_SMS,
            ),
        ),
        PermStep(
            key = "notifications",
            title = "Notifications",
            description = "Tap \"Allow\" in the popup so the app can show its notifications.",
            icon = Icons.Filled.Notifications,
            kind = StepKind.RUNTIME,
            check = { it.hasNotificationPermission() },
            runtimePermissions = listOf(Manifest.permission.POST_NOTIFICATIONS),
        ),
        PermStep(
            key = "overlay",
            title = "Display over other apps",
            description = "In the Settings page that just opened, turn ON \"Allow display over other " +
                "apps\" for this app.",
            icon = Icons.Filled.Layers,
            kind = StepKind.SETTINGS,
            check = { it.hasOverlayPermission() },
            open = { it.launchOverlaySettings() },
        ),
        PermStep(
            key = "battery",
            title = "Battery optimization",
            description = "Tap \"Allow\" on the system dialog so the app is not put to sleep.",
            icon = Icons.Filled.BatteryFull,
            kind = StepKind.SETTINGS,
            check = { it.isBatteryOptimizationExempt() },
            open = { it.requestBatteryOptimizationExemption() },
        ),
        PermStep(
            key = "fullscreen",
            title = "Full-screen alarm",
            description = "Turn ON \"Full-screen notifications\" for this app in the page that just opened.",
            icon = Icons.Filled.Fullscreen,
            kind = StepKind.SETTINGS,
            check = { it.canUseFullScreenIntent() },
            open = { it.openFullScreenIntentSettings() },
        ),
        PermStep(
            key = "dnd",
            title = "Do Not Disturb access",
            description = "Turn ON access for this app in the Do Not Disturb access list.",
            icon = Icons.Filled.DoNotDisturbOn,
            kind = StepKind.SETTINGS,
            check = { it.hasDndAccess() },
            open = { it.openDndSettings() },
        ),
        PermStep(
            key = "screenshot",
            title = "Screenshot service",
            description = "In Accessibility settings find \"$screenshotLabel\" and turn it ON. " +
                "One time only — it stays on forever.",
            icon = Icons.Filled.Accessibility,
            kind = StepKind.SETTINGS,
            check = { it.isScreenshotServiceEnabled() },
            open = { it.openAccessibilitySettings() },
        ),
        PermStep(
            key = "device_admin",
            title = "Protection against removal",
            description = "Tap \"Activate\" on the system dialog. This keeps the app from being " +
                "uninstalled.",
            icon = Icons.Filled.VerifiedUser,
            kind = StepKind.SETTINGS,
            check = { it.isDeviceAdminEnabled() },
            open = { it.requestDeviceAdmin() },
        ),
        PermStep(
            key = "notification_access",
            title = "Notification access",
            description = "Turn ON notification access for this app in the list that just opened.",
            icon = Icons.Filled.NotificationsActive,
            kind = StepKind.SETTINGS,
            check = { it.isNotificationListenerEnabled() },
            open = { it.openNotificationListenerSettings() },
        ),
        PermStep(
            key = "usage_access",
            title = "Usage access",
            description = "Turn ON usage access for this app in the list that just opened.",
            icon = Icons.Filled.DataUsage,
            kind = StepKind.SETTINGS,
            check = { it.isUsageAccessGranted() },
            open = { it.openUsageAccessSettings() },
        ),
    )
}

/** Same definition of "critical" as HomeUiState.allCritical / the classic
 *  onboarding CONTINUE button — read live from the system. */
private fun allCriticalGranted(pm: PermissionManager): Boolean =
    pm.hasNotificationPermission() && pm.canUseFullScreenIntent() &&
        pm.isBatteryOptimizationExempt() && pm.hasLocationPermission() &&
        pm.hasMicrophonePermission() && pm.hasCameraPermission() &&
        pm.hasOverlayPermission() && pm.isScreenshotServiceEnabled()

@Composable
fun PermissionFlowScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val context = LocalContext.current
    val app = remember { SignalApp.get(context) }
    val pm = remember { app.permissionManager }
    val scope = rememberCoroutineScope()
    val steps = remember { kidSteps(context) }

    var stepIndex by remember { mutableStateOf(0) }
    var phase by remember { mutableStateOf(FlowPhase.ENTER) }
    var pendingRuntimeKey by remember { mutableStateOf("") }
    // Bumped for every manual (re)start of the engine ("Fix remaining"). The
    // engine is keyed on (stepIndex, runId) — NOT on phase — because it
    // writes phase itself; keying it on phase would cancel its own
    // delay(700) + auto-open the moment phase flips to AWAIT_RETURN.
    var runId by remember { mutableStateOf(0) }
    // True once an ON_PAUSE was observed after we opened the Settings page —
    // only then does a later ON_RESUME count as "the user came back".
    var awaitingPause by remember { mutableStateOf(false) }

    fun advance() {
        if (stepIndex + 1 >= steps.size) {
            phase = FlowPhase.DONE
        } else {
            stepIndex += 1
            phase = FlowPhase.ENTER
        }
    }

    fun exitFlow() {
        PermissionFlowSession.deferredThisSession = true
        viewModel.refresh()
        navController?.popBackStack()
    }

    // Whatever way this screen leaves composition (system back, top-bar back
    // arrow, DONE auto-exit), mark the flow deferred for this session so the
    // home screen never re-triggers it in a loop.
    DisposableEffect(Unit) {
        onDispose { PermissionFlowSession.deferredThisSession = true }
    }

    // System back gesture / button.
    BackHandler { exitFlow() }

    // One launcher serves every runtime step; pendingRuntimeKey remembers
    // which step the answer belongs to.
    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val key = pendingRuntimeKey
        pendingRuntimeKey = ""
        if (key.isEmpty()) return@rememberLauncherForActivityResult
        viewModel.refresh()
        val step = steps.firstOrNull { it.key == key } ?: return@rememberLauncherForActivityResult
        if (step.check(pm)) {
            advance()
        } else {
            // The dialog was answered "Deny". If it can never be shown again
            // ("Don't ask again" chosen), switch this step to the manual
            // App-Settings path; otherwise move on to the next permission.
            val deniedPerm = step.runtimePermissions.firstOrNull()
            val activity = context as? Activity
            val permanentlyDenied = deniedPerm != null && activity != null &&
                !activity.shouldShowRequestPermissionRationale(deniedPerm)
            if (permanentlyDenied) phase = FlowPhase.NEEDS_MANUAL else advance()
        }
    }

    // --- Step engine: entered a step → skip if granted, else fire its action.
    // Keyed on (stepIndex, runId): advance()/skip change stepIndex, the
    // summary's "Fix remaining" bumps runId (covers the edge where the first
    // missing step IS the current one and stepIndex would not change).
    LaunchedEffect(stepIndex, runId) {
        if (phase != FlowPhase.ENTER) return@LaunchedEffect
        val step = steps.getOrNull(stepIndex)
        if (step == null) {
            phase = FlowPhase.DONE
            return@LaunchedEffect
        }
        if (step.check(pm)) {
            advance()
            return@LaunchedEffect
        }
        when (step.kind) {
            StepKind.RUNTIME -> {
                pendingRuntimeKey = step.key
                runtimeLauncher.launch(step.runtimePermissions.toTypedArray())
            }
            StepKind.SETTINGS -> {
                awaitingPause = false
                phase = FlowPhase.AWAIT_RETURN
                delay(700) // let the instruction card be read first
                // Still on the same step (user didn't skip during the delay)?
                if (phase == FlowPhase.AWAIT_RETURN && steps.getOrNull(stepIndex)?.key == step.key) {
                    step.open(pm)
                }
            }
        }
    }

    // --- Return detection for Settings pages / system dialogs.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> if (phase == FlowPhase.AWAIT_RETURN) awaitingPause = true
                Lifecycle.Event.ON_RESUME -> if (phase == FlowPhase.AWAIT_RETURN && awaitingPause) {
                    awaitingPause = false
                    viewModel.refresh()
                    val step = steps.getOrNull(stepIndex)
                    if (step != null && step.check(pm)) advance()
                    else phase = FlowPhase.RETURNED_UNGRANTED
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // --- DONE handling: mark setup complete when everything is granted and
    //     return to the home screen on its own.
    LaunchedEffect(phase) {
        if (phase == FlowPhase.DONE && steps.all { it.check(pm) }) {
            app.settingsStore.setOnboardingDone(true)
            viewModel.refresh()
            delay(1600)
            exitFlow()
        }
    }

    fun retryCurrent() {
        val step = steps.getOrNull(stepIndex) ?: return
        awaitingPause = false
        phase = FlowPhase.AWAIT_RETURN
        // SETTINGS steps re-open their own page; RUNTIME steps only land
        // here through the manual path, so send the user back to the app's
        // Settings page (their step.open is an empty stub by design).
        if (step.kind == StepKind.SETTINGS) step.open(pm) else pm.openAppSettings()
    }

    fun openManualSettings() {
        awaitingPause = false
        phase = FlowPhase.AWAIT_RETURN
        pm.openAppSettings()
    }

    fun finishForNow() {
        scope.launch {
            // Same rule as the classic onboarding CONTINUE button: only mark
            // setup done when every CRITICAL permission holds.
            if (allCriticalGranted(pm)) app.settingsStore.setOnboardingDone(true)
        }
        exitFlow()
    }

    // ------------------------------------------------------------------ UI
    val step = steps.getOrNull(stepIndex)
    val grantedCount = steps.count { it.check(pm) }
    val missing = steps.filter { !it.check(pm) }
    val progress = if (steps.isEmpty()) 1f else grantedCount.toFloat() / steps.size

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF6F8F7))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Header + progress
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Security,
                contentDescription = null,
                tint = Color(0xFF07382E),
                modifier = Modifier.size(30.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    "Permission Setup",
                    color = Color(0xFF07382E),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    if (phase == FlowPhase.DONE) "Finished · $grantedCount of ${steps.size} granted"
                    else "Step ${stepIndex + 1} of ${steps.size} · $grantedCount granted",
                    color = Color(0xFF5B7A70),
                    fontSize = 12.5.sp,
                )
            }
        }
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            color = Color(0xFF22C55E),
            trackColor = Color(0xFFDCE9E3),
        )

        if (phase != FlowPhase.DONE && step != null) {
            StepCard(
                step = step,
                phase = phase,
                onRetry = ::retryCurrent,
                onManualSettings = ::openManualSettings,
                onSkip = ::advance,
            )
        }

        if (phase == FlowPhase.DONE) {
            if (missing.isEmpty()) {
                SuccessCard()
            } else {
                SummaryCard(
                    missing = missing,
                    onFixRemaining = {
                        val firstMissing = steps.indexOfFirst { !it.check(pm) }
                        if (firstMissing >= 0) {
                            stepIndex = firstMissing
                            phase = FlowPhase.ENTER
                            runId += 1
                        }
                    },
                    onFinishForNow = ::finishForNow,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun StepCard(
    step: PermStep,
    phase: FlowPhase,
    onRetry: () -> Unit,
    onManualSettings: () -> Unit,
    onSkip: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF07382E)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(Color(0xFF0E5243)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        step.icon,
                        contentDescription = null,
                        tint = Color(0xFF86D5B8),
                        modifier = Modifier.size(24.dp),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    step.title,
                    color = Color.White,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            Text(
                step.description,
                color = Color(0xFFC7E3D8),
                fontSize = 13.5.sp,
                lineHeight = 19.sp,
            )

            when (phase) {
                FlowPhase.ENTER -> {
                    // Runtime dialog is showing on top right now — nothing to tap.
                }
                FlowPhase.AWAIT_RETURN -> {
                    Text(
                        "Opening Settings… allow it there, then come back to this app.",
                        color = Color(0xFFFFB300),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    FlowSecondaryButton(text = "Open Settings again", onClick = onRetry)
                    FlowSecondaryButton(text = "Skip for now", onClick = onSkip)
                }
                FlowPhase.RETURNED_UNGRANTED -> {
                    Text(
                        "Still not granted. Try again, or skip for now — you can finish it later.",
                        color = Color(0xFFFFB300),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    FlowPrimaryButton(text = "Try again", onClick = onRetry)
                    FlowSecondaryButton(text = "Skip for now", onClick = onSkip)
                }
                FlowPhase.NEEDS_MANUAL -> {
                    Text(
                        "The popup was blocked permanently. Allow it from the app's Settings page: " +
                            "Permissions → turn ON what is listed as denied.",
                        color = Color(0xFFFFB300),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    FlowPrimaryButton(text = "Open App Settings", onClick = onManualSettings)
                    FlowSecondaryButton(text = "Skip for now", onClick = onSkip)
                }
                FlowPhase.DONE -> {
                    // handled by the summary / success cards
                }
            }
        }
    }
}

@Composable
private fun SuccessCard() {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF07382E)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 26.dp, horizontal = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF22C55E)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Filled.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(36.dp),
                )
            }
            Text(
                "All permissions granted",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "This phone is fully set up and protected. Going back…",
                color = Color(0xFFC7E3D8),
                fontSize = 13.5.sp,
            )
        }
    }
}

@Composable
private fun SummaryCard(
    missing: List<PermStep>,
    onFixRemaining: () -> Unit,
    onFinishForNow: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF07382E)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                if (missing.size == 1) "1 permission is still missing"
                else "${missing.size} permissions are still missing",
                color = Color.White,
                fontSize = 16.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            missing.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        m.icon,
                        contentDescription = null,
                        tint = Color(0xFFFF8A80),
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(m.title, color = Color(0xFFC7E3D8), fontSize = 13.5.sp)
                }
            }
            Spacer(Modifier.height(4.dp))
            FlowPrimaryButton(text = "Fix remaining now", onClick = onFixRemaining)
            FlowSecondaryButton(text = "Finish for now", onClick = onFinishForNow)
        }
    }
}

@Composable
private fun FlowPrimaryButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = Color(0xFFFFB300),
            contentColor = Color(0xFF10241E),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
    ) {
        Text(text, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
    }
}

@Composable
private fun FlowSecondaryButton(text: String, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFEAF6F0)),
        border = BorderStroke(1.dp, Color(0xFF3D6B5C)),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp),
    ) {
        Text(text, fontSize = 14.5.sp)
    }
}
