package com.signal.receiver.ui.settings

import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.provider.Settings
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState

import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Constants
import com.signal.receiver.util.CrashGuard
import com.signal.receiver.util.safeStartActivity

private const val RINGTONE_PICKER_REQUEST = 1001

@Composable
fun SettingsScreen(viewModel: SettingsViewModel = viewModel()) {
    val state by viewModel.ui.collectAsState()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val context = LocalContext.current

    val ringtoneLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val dataUri = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        if (dataUri != null) {
            viewModel.setAlarmSound(dataUri.toString())
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineMedium, color = Amber)

        // --- v1.18.0 Account (audit S2) ---------------------------------
        // The shared owner account that authorizes this phone with the
        // locked rules + push backends and derives the media-encryption key.
        AccountSection()

        // --- Alarm sound ---
        SettingsCard("Alarm Sound") {
            Text(
                if (state.alarmSoundUri.isBlank())
                    "Using system default alarm sound"
                else
                    "Custom: ${state.alarmSoundUri.takeLast(30)}",
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                        putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                        putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select Alarm Sound")
                    }
                    ringtoneLauncher.launch(intent)
                },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Select Sound") }
        }

        // --- Volume ---
        SettingsCard("Alarm Volume (${state.alarmVolume}%)") {
            Slider(
                value = state.alarmVolume.toFloat(),
                onValueChange = { viewModel.setVolume(it.toInt()) },
                valueRange = 0f..100f,
            )
            Text(
                "This sets the saved preference. The actual alarm stream volume is the device-level STREAM_ALARM — " +
                    "set it in your device's sound settings.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- Toggles ---
        SettingsCard("Behavior") {
            ToggleRow("Vibration", state.vibrationEnabled) { viewModel.setVibration(it) }
            ToggleRow("Full-Screen Message", state.fullscreenMessageEnabled) { viewModel.setFullscreen(it) }
        }

        // --- Default behavior ---
        SettingsCard("Default Signal Behavior") {
            BehaviorRow("Message Only", SignalType.message, state.defaultBehavior, viewModel::setDefaultBehavior)
            BehaviorRow("Alarm Only", SignalType.alarm, state.defaultBehavior, viewModel::setDefaultBehavior)
            BehaviorRow("Message + Alarm", SignalType.both, state.defaultBehavior, viewModel::setDefaultBehavior)
        }

        // --- Device info ---
        SettingsCard("Device") {
            InfoRow("Device ID", state.deviceId.ifBlank { "—" })
            InfoRow("Device Name", state.deviceName)
            InfoRow("FCM", if (state.fcmRegistered) "Registered" else if (state.fcmError.isNotBlank()) "Failed: ${state.fcmError.replace("Firestore Error: ", "")}" else "Pending")
            InfoRow("Owner UID", state.ownerUid ?: "—")
        }

        // --- v1.23.18 App Health (crash reports) ---
        DiagnosticsSection()

        // --- Backend Configuration (FIXED since v1.10.5 — not editable) ---
        SettingsCard("Push Backend") {
            InfoRow("Primary (Cloudflare)", Constants.PUSH_PRIMARY_URL)
            InfoRow("Backup (Vercel)", Constants.DEFAULT_BACKEND_URL)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                "Every signal fires BOTH backends at the same time — whichever " +
                    "push reaches the other phone first delivers it instantly. " +
                    "These are fixed and cannot be changed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        
        // --- Permissions status ---
        SettingsCard("Permission Status") {
            StatusRow("Notifications", state.permNotifications) {
                viewModel.permissionManager.openAppSettings()
            }
            StatusRow("Full-Screen Intent", state.permFullScreen) {
                viewModel.permissionManager.openFullScreenIntentSettings()
            }
            StatusRow("DND Access", state.permDnd) {
                viewModel.permissionManager.openDndSettings()
            }
            StatusRow("Battery Optimization", state.permBattery) {
                viewModel.permissionManager.requestBatteryOptimizationExemption()
            }
        }

        // --- v1.23.20 POWER & KEEP-ALIVE (owner request: "Power ar kono
        // baranor option nai? Thakle ami shob option chai") — EVERY
        // background-survival grant the platform offers, each with a live
        // status and the exact Settings page that repairs it. ---
        SettingsCard("Power & Keep-Alive") {
            Text(
                "These settings keep this phone's app alive and reachable in " +
                    "the background — battery savers and ROM power managers are " +
                    "what make commands arrive late or not at all. All of them " +
                    "should say Granted / On.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StatusRow("Battery Optimization", state.permBattery) {
                viewModel.permissionManager.requestBatteryOptimizationExemption()
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                StatusRow("Exact Alarms (Alarms & reminders)", state.permExactAlarms) {
                    viewModel.permissionManager.openExactAlarmSettings()
                }
            }
            StatusRow("Background Data (Data Saver off)", state.permDataSaver) {
                viewModel.permissionManager.openDataSaverSettings()
            }
            OutlinedButton(
                onClick = { viewModel.permissionManager.openManufacturerBackgroundSettings() },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    viewModel.permissionManager.oemBackgroundLabel()
                        ?: "Background / auto-start settings"
                )
            }
            Text(
                "The last button opens this phone manufacturer's own background " +
                    "manager (auto-start / protected apps / background power). " +
                    "No app can toggle these for you — allow this app there once " +
                    "and it survives every battery sweep.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // --- Test actions ---
        SettingsCard("Tests") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { viewModel.testNotification() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Test Notification") }
                OutlinedButton(
                    onClick = { viewModel.testAlarm() },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) { Text("Test Alarm") }
            }
        }

        // --- Clear history ---
        Button(
            onClick = { viewModel.clearHistory() },
            colors = ButtonDefaults.buttonColors(containerColor = Error),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) { Text("CLEAR SIGNAL HISTORY", color = androidx.compose.ui.graphics.Color.White, fontWeight = FontWeight.Bold) }

        // v1.23.33 (audit L-48): the status message auto-clears after 6 s —
        // clearMessage() had no call site, so a stale "History cleared."
        // lingered into unrelated settings rows.
        LaunchedEffect(state.message) {
            if (state.message != null) {
                kotlinx.coroutines.delay(6_000L)
                viewModel.clearMessage()
            }
        }
        state.message?.let { msg ->
            Text(msg, color = Success)
        }
    }
}

/**
 * v1.23.18 — App Health: the crash-diagnosis card. [CrashGuard] writes a
 * full report file whenever the process dies from an uncaught exception
 * (or records a SURVIVED background failure without dying); this section
 * shows the last report + the recent history with Copy / Share so the
 * exact cause can travel off the phone in one tap.
 */
@Composable
private fun DiagnosticsSection() {
        val crashScope = rememberCoroutineScope()

    val context = LocalContext.current
    var showDetails by remember { mutableStateOf(false) }

    // Loaded once per composition entry (re-entering the screen re-reads
    // the files); Clear updates it locally.
    var report by remember { mutableStateOf<String?>(null) }
    var history by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(Unit) {
        report = withContext(Dispatchers.IO) { CrashGuard.lastReport(context) }
        history = withContext(Dispatchers.IO) { CrashGuard.history(context) }
    }

    SettingsCard("App Health") {
        if (report == null) {
            Text(
                "No app issues recorded.",
                color = Success,
            )
        } else {
            val survived = report!!.lineSequence()
                .firstOrNull { it.startsWith("survived: ") } == "survived: true"
            val time = report!!.lineSequence()
                .firstOrNull { it.startsWith("time: ") }
                ?.removePrefix("time: ") ?: ""
            val exc = report!!.lineSequence()
                .firstOrNull { it.startsWith("exception: ") }
                ?.removePrefix("exception: ") ?: "unknown"
            Text(
                (if (survived) "Recovered automatically: " else "Last app issue: ") +
                    "${exc.take(90)}",
                color = if (survived) MaterialTheme.colorScheme.onSurface else Error,
            )
            if (time.isNotBlank()) {
                Text(
                    time,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (history.size > 1) {
                Text(
                    "${history.size} events recorded in total.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { showDetails = true },
                enabled = report != null,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Details") }
            OutlinedButton(
                onClick = {
                    context.safeStartActivity(
                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(
                                android.content.Intent.EXTRA_TEXT,
                                report ?: "",
                            )
                            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    )
                },
                enabled = report != null,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Share") }
            OutlinedButton(
                onClick = {
                    // v1.23.33 (audit L-45): disk delete off the click
                    // thread (StrictMode/ANR territory on a big report).
                    crashScope.launch(Dispatchers.IO) {
                        CrashGuard.clear(context)
                    }
                    report = null
                },
                enabled = report != null,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Clear") }
        }
    }

    if (showDetails && report != null) {
        val clipboard = LocalClipboardManager.current
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showDetails = false },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    clipboard.setText(AnnotatedString(report ?: ""))
                }) { Text("Copy") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showDetails = false }) {
                    Text("Close")
                }
            },
            title = { Text("Report", color = Amber) },
            text = {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier
                        .height(320.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        report ?: "",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            },
        )
    }
}

@Composable
private fun SettingsCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = Amber)
            content()
        }
    }
}

@Composable
private fun ToggleRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurface)
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@Composable
private fun BehaviorRow(
    label: String,
    type: SignalType,
    selected: SignalType,
    onSelect: (SignalType) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(selected = selected == type, onClick = { onSelect(type) })
        Text(label, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun InfoRow(k: String, v: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(v, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun StatusRow(label: String, granted: Boolean, onOpen: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("$label: ", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (granted) "Granted" else "Missing", color = if (granted) Success else Error)
        }
        OutlinedButton(
            onClick = onOpen,
            shape = RoundedCornerShape(8.dp),
        ) { Text("Open") }
    }
}

/**
 * v1.18.0 (audit S2): the shared ACCOUNT section. Shows which account this
 * phone is signed in with (the one that authorizes it against the locked
 * rules and derives the media-encryption key) and offers sign-out. After
 * sign-out the app-level auth gate in AppNavHost shows the Account screen
 * again on the next open.
 */
@Composable
private fun AccountSection() {
    val context = LocalContext.current
    val app = remember(context) { com.signal.receiver.SignalApp.get(context) }
    val scope = rememberCoroutineScope()
    val settings by app.settingsStore.data
        .collectAsState(
            initial = com.signal.receiver.storage.AppSettings(
                deviceId = "", deviceName = "", fcmToken = "", fcmRegistered = false,
                fcmError = "", ownerUid = null, alarmSoundUri = "", alarmVolume = 70,
                vibrationEnabled = true, fullscreenMessageEnabled = true,
                defaultBehavior = SignalType.both, onboardingDone = false,
            )
        )

    SettingsCard("Account") {
        // v1.19.2: display fallback — the live session's email when the
        // local DataStore copy is somehow blank (interrupted first sign-in;
        // the nav gate forces a clean re-setup, this keeps the text honest
        // in every remaining corner case).
        val shownEmail = settings.accountEmail
            .ifBlank { app.authGate.accountUser()?.email ?: "" }
        Text(
            if (shownEmail.isBlank()) "Not signed in"
            else shownEmail,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "One shared account signs in on BOTH phones. It authorizes this " +
                "phone with the database rules and derives the media-encryption key.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                scope.launch { app.authGate.signOut() }
            },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) { Text("Sign out (requires sign-in on next open)") }
    }
}
