package com.signal.receiver.ui.sender

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import android.media.MediaPlayer
import android.util.Base64
import java.io.File
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Edit
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.viewinterop.AndroidView
import com.signal.receiver.realtime.RealtimeService
import com.signal.receiver.files.FileBrowser
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SenderScreen(viewModel: SenderViewModel = viewModel()) {
    val state by viewModel.ui.collectAsState()

    // "Manage devices" dialog + pending delete confirmation.
    var showManage by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    // v1.19.0 ACCOUNT LINK: the device the owner picked for remote linking +
    // the re-typed account password (verified locally before anything is sent).
    var linkTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    var linkPassword by remember { mutableStateOf("") }
    var linkPasswordVisible by remember { mutableStateOf(false) }
    // v1.9.0 remote LOCK confirmation (destructive-ish command — confirm first).
    var showLockConfirm by remember { mutableStateOf(false) }
    // v1.19.11 DEVICE NAMES + INFO: the device being renamed / inspected.
    // Names are local-only (this phone's DataStore) — the picker shows the
    // name instead of the raw deviceId, and the full id lives in the info
    // dialog where it can be copied if ever needed.
    var renameTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    var renameText by remember { mutableStateOf("") }
    var infoTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    // Custom audio-duration text field (local UI state; the chosen value
    // itself lives in the ViewModel so the record button + sender stay in sync).
    var customDurationText by remember { mutableStateOf("") }

    // v1.10.0: the screen is split into three tabs so the ever-growing
    // feature set stays findable. 0 = ALERT (send signal + connection),
    // 1 = LIVE VIEW (cameras / mic / screen), 2 = MONITOR (lock, phone
    // status, reports, location). rememberSaveable: survives rotation.
    var selectedTab by rememberSaveable { mutableStateOf(0) }

    // v1.9.0: the device row the picker is currently aimed at — its battery /
    // network / breadcrumb data is what the status + history sections show.
    val selectedDevice = state.devices.find { it.deviceId == state.targetDeviceId }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // ------------- pinned header: title + target picker + tabs -------------
        // v1.10.0: the target-device picker + tabs stay visible no matter how
        // far the content below is scrolled — every command on every tab goes
        // to the phone selected here.
        Column(modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp)) {
            Text("Send Signal", style = MaterialTheme.typography.headlineMedium, color = Amber)
            Spacer(modifier = Modifier.height(12.dp))

            var expanded by remember { mutableStateOf(false) }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ExposedDropdownMenuBox(
                    expanded = expanded,
                    onExpandedChange = {
                        expanded = !expanded
                        if (expanded) viewModel.refreshDevices()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    // v1.19.11: readOnly + a DISPLAY NAME, never the raw id.
                    // The field used to be a free-text edit of targetDeviceId
                    // — one changed character and every signal silently went
                    // nowhere (and the id sat in plain sight on the screen).
                    // Now: pick from the list only; the name is the owner's
                    // own label (fallback: the phone's model). The full id is
                    // visible ONLY in the device-info dialog (gear -> Info).
                    val pickedDevice = state.devices.find { it.deviceId == state.targetDeviceId }
                    val pickerText = when {
                        state.loadingDevices -> "Loading devices..."
                        pickedDevice != null -> deviceDisplayName(pickedDevice, state.deviceLabels)
                        else -> "Select a device"
                    }
                    OutlinedTextField(
                        value = pickerText,
                        onValueChange = { /* readOnly — selection happens via the menu only */ },
                        readOnly = true,
                        label = { Text("Target Device") },
                        modifier = Modifier.fillMaxWidth().menuAnchor(),
                        shape = RoundedCornerShape(12.dp),
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
                        },
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                    )
                    ExposedDropdownMenu(
                        expanded = expanded,
                        onDismissRequest = { expanded = false }
                    ) {
                        // Only devices seen in the last 7 days — anything older is
                        // almost certainly uninstalled and lives in "Manage devices".
                        state.activeDevices.forEach { device ->
                            DropdownMenuItem(
                                text = {
                                    DeviceOptionLabel(device, state.deviceLabels, state.ownDeviceId)
                                },
                                onClick = {
                                    viewModel.setTargetDeviceId(device.deviceId)
                                    expanded = false
                                }
                            )
                        }
                        if (state.activeDevices.isEmpty() && !state.loadingDevices) {
                            DropdownMenuItem(
                                text = { Text("No installed devices found", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                                onClick = { },
                                enabled = false,
                            )
                        }
                    }
                }
                // Small gear-ish button → manage (remove) devices.
                IconButton(onClick = {
                    viewModel.refreshDevices()
                    showManage = true
                }) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "Manage devices",
                        tint = Amber,
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            // v1.19.11 REBIND WARNING — OWNER-ONLY, kid phones never see or
            // hear anything about this. The worker stamps devices.rebindAt
            // when a STALE LINKED doc gets taken over by a different install
            // (the self-healing rebind path). If that was not the owner's
            // own reinstall, the account link meant for this phone may have
            // been delivered to someone else's install instead — the fix is
            // to remove the entry and change the account password. Shown in
            // the pinned header so it is visible on EVERY tab until handled.
            selectedDevice?.let { dev ->
                val rebindAt = dev.rebindAt
                if (rebindAt != null && rebindAt > 0L && state.rebindAcks[dev.deviceId] != rebindAt) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0x33FF5252)),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                "⚠ Device re-registered from a different install",
                                fontWeight = FontWeight.Bold,
                                color = Error,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "\"${deviceDisplayName(dev, state.deviceLabels)}\" was taken over " +
                                    "by a new registration ${Extensions.relativeTime(rebindAt)} ago" +
                                    (if (dev.accountLinked == true) ", and it has since been linked." else ".") +
                                    " If that was YOU (reinstall / password change), tap \"It was me\". " +
                                    "If not: Remove it and change the account password immediately.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { viewModel.ackRebind(dev.deviceId, rebindAt) }) {
                                    Text("It was me")
                                }
                                TextButton(onClick = { deleteTarget = dev }) {
                                    Text("Remove", color = Error)
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }

            // The three-tab split the owner asked for: the features had grown
            // into one endless scroll. Tab 0 keeps the original send-signal
            // flow untouched; tab 1 gathers everything that watches/listens;
            // tab 2 gathers the monitoring pack (lock, status, reports, location).
            TabRow(
                selectedTabIndex = selectedTab,
                containerColor = Color.Transparent,
                contentColor = Amber,
            ) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("ALERT", fontWeight = FontWeight.Bold) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("LIVE VIEW", fontWeight = FontWeight.Bold)
                            // Red dot: a live / realtime session is running —
                            // switch here to watch it or stop it.
                            if (state.live.active || state.rt.active) {
                                Text("  ●", color = Error, fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                )
                Tab(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("MONITOR", fontWeight = FontWeight.Bold)
                            // Green dot: live tracking is running on this tab.
                            if (state.trackingActive) {
                                Text("  ●", color = Success, fontWeight = FontWeight.Bold)
                            }
                        }
                    },
                )
            }
        }

        // ------------- scrollable tab content -------------
        Column(
            modifier = Modifier
                .weight(1f)
                // Per-tab scroll state: switching tabs always starts at the top.
                .verticalScroll(remember(selectedTab) { ScrollState(0) })
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (selectedTab) {
                0 -> {
        // --- Connection status card ("network error" diagnostics) ---
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Connection",
                        color = Amber,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButtonCompact(
                        text = if (state.connection.checking) "CHECKING…" else "CHECK CONNECTION",
                        enabled = !state.connection.checking,
                        onClick = { viewModel.checkConnection() },
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                val c = state.connection
                if (c.checking) {
                    Text("Testing internet, Firebase and push shortcut…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (c.internet == null) {
                    Text("Tap CHECK to verify this phone's internet, Firebase and push shortcut before sending.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    StatusLine("Internet", c.internet)
                    StatusLine("Firebase (signal database)", c.firebase)
                    // v1.10.1: the push backend is a SPEED shortcut, not a
                    // hard dependency — the Firestore write + the target's
                    // wake-time catch-up deliver the signal without it. An
                    // unreachable backend is a ⚠️ warning (some ISPs block
                    // *.vercel.app), never a red ❌ "you are broken" state.
                    // v1.10.4: with a custom primary set, BOTH it and the
                    // default Vercel backend are triggered — the line is
                    // green when EITHER answers.
                    StatusLine("Push shortcut (instant push)", c.backend, warn = true)
                    // v1.13.0: the RECEIVER's own freshness — the one link
                    // this check could never see. A phone last seen long ago
                    // is deeply asleep: commands still go through, but the
                    // first one may need the automatic cold-wake retries.
                    val mins = c.receiverLastSeenMin
                    if (mins != null) {
                        when {
                            mins <= 45 -> Text(
                                "Receiver phone: alive (last seen ${if (mins < 1) "just now" else "$mins min ago"})",
                                style = MaterialTheme.typography.bodySmall, color = Success,
                            )
                            else -> Text(
                                "Receiver phone: last seen $mins min ago — it is deeply asleep. " +
                                    "Commands still go through, but the first LIVE/REALTIME start " +
                                    "may take a couple of minutes of automatic wake-up tries.",
                                style = MaterialTheme.typography.bodySmall, color = Amber,
                            )
                        }
                    }
                    if (c.internet == true && c.firebase == true && c.backend == true) {
                        Text("All good — signals will go through.", style = MaterialTheme.typography.bodySmall, color = Success)
                    } else if (c.internet == false) {
                        Text("No internet on THIS phone. Turn on mobile data / Wi-Fi.", style = MaterialTheme.typography.bodySmall, color = Error)
                    } else if (c.firebase == false) {
                        Text("Firebase unreachable — wait a moment and check again.", style = MaterialTheme.typography.bodySmall, color = Error)
                    } else if (c.backend == false) {
                        Text(
                            "Both push backends unreachable on this network (some internet providers block " +
                                "*.vercel.app / *.workers.dev) — signals STILL send. The other phone picks them " +
                                "up on its own (up to ~15 min late). Try Wi-Fi for instant delivery.",
                            style = MaterialTheme.typography.bodySmall, color = Amber,
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = state.title,
            onValueChange = { viewModel.setTitle(it) },
            label = { Text("Title") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        )

        OutlinedTextField(
            value = state.message,
            onValueChange = { viewModel.setMessage(it) },
            label = { Text("Message") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Signal Type", color = Amber, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(8.dp))
                TypeRow("Message Only", SignalType.message, state.type, viewModel::setType)
                TypeRow("Alarm Only", SignalType.alarm, state.type, viewModel::setType)
                TypeRow("Message + Alarm", SignalType.both, state.type, viewModel::setType)
            }
        }

        Button(
            onClick = { viewModel.send() },
            enabled = !state.sending,
            colors = ButtonDefaults.buttonColors(containerColor = Amber),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                if (state.sending) "Sending…" else "SEND SIGNAL",
                color = Color.Black,
                fontWeight = FontWeight.Bold,
            )
        }
        
        Spacer(modifier = Modifier.height(16.dp))
        
        Button(
            onClick = { 
                viewModel.setType(SignalType.stop)
                viewModel.send()
            },
            enabled = !state.sending,
            colors = ButtonDefaults.buttonColors(containerColor = Error),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                "STOP REMOTE ALARM",
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
        }
                } // ---- end of tab 0: ALERT ----

                // ---- tab 1: LIVE VIEW — everything that watches / listens ----
                1 -> {
        Spacer(modifier = Modifier.height(16.dp))
        Text("Anti-theft: Visual Surveillance", style = MaterialTheme.typography.titleMedium, color = Amber)
        
        Button(
            onClick = { viewModel.startCameraSnapshot() },
            enabled = !state.sending && !state.isTakingSnapshot,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) {
            Text(if (state.isTakingSnapshot) "TAKING PHOTOS..." else "TAKE STEALTH SNAPSHOT", color = Color.White, fontWeight = FontWeight.Bold)
        }
        
        if (state.frontImageBase64 != null || state.backImageBase64 != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("📸 Snapshots Received", color = Amber, fontWeight = FontWeight.SemiBold)
                    Text(
                        "💾 Saved on this phone — cloud copy deleted",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (state.backImageBase64 != null) {
                        Text("Back Camera:")
                        // v1.22.3 (audit H11): async decode — see
                        // [decodedStillBitmap].
                        val bitmap = decodedStillBitmap(state.backImageBase64)
                        if (bitmap != null) {
                            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "Back Camera", modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        }
                    }
                    
                    if (state.frontImageBase64 != null) {
                        Text("Front Camera:")
                        val bitmap = decodedStillBitmap(state.frontImageBase64)
                        if (bitmap != null) {
                            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "Front Camera", modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        }
                    }
                }
            }
        }

        Button(
            onClick = { viewModel.startScreenshot() },
            enabled = !state.sending && !state.isTakingScreenshot,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) {
            Text(if (state.isTakingScreenshot) "CAPTURING SCREEN..." else "CAPTURE SCREENSHOT", color = Color.White, fontWeight = FontWeight.Bold)
        }

        if (state.screenshotBase64 != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("🖼️ Screenshot Received", color = Amber, fontWeight = FontWeight.SemiBold)
                    Text(
                        "💾 Saved on this phone — cloud copy deleted",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val bitmap = decodedStillBitmap(state.screenshotBase64)
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Screen Screenshot",
                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        )
                    }
                }
            }
        }

        Text("Anti-theft: Audio Surveillance", style = MaterialTheme.typography.titleMedium, color = Amber)

        // Owner-chosen recording duration: quick presets + any custom value.
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    "Recording duration: ${state.audioDurationSec}s",
                    color = Amber,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    listOf(
                        10 to "10s", 30 to "30s", 60 to "1m",
                        120 to "2m", 300 to "5m",
                    ).forEach { (sec, label) ->
                        val selected =
                            state.audioDurationSec == sec && customDurationText.isBlank()
                        androidx.compose.material3.OutlinedButton(
                            onClick = {
                                customDurationText = ""
                                viewModel.setAudioDurationSec(sec)
                            },
                            enabled = !state.isRecordingAudio && !state.sending,
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                                contentColor = if (selected) Color.White else MaterialTheme.colorScheme.primary,
                            ),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 14.dp, vertical = 8.dp,
                            ),
                        ) {
                            Text(label, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = customDurationText,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(3)
                        customDurationText = digits
                        // The ViewModel clamps to 5..300 — the record button
                        // label always shows what will actually be recorded.
                        digits.toIntOrNull()?.let { viewModel.setAudioDurationSec(it) }
                    },
                    label = { Text("Custom seconds (5-300)") },
                    placeholder = { Text("e.g. 45") },
                    singleLine = true,
                    enabled = !state.isRecordingAudio && !state.sending,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Pick a preset or type any duration from 5 to 300 seconds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Button(
            onClick = { viewModel.startAudioRecording() },
            enabled = !state.sending && !state.isRecordingAudio,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) {
            Text(
                if (state.isRecordingAudio) "RECORDING (WAIT ${state.audioDurationSec}S)..."
                else "RECORD AMBIENT AUDIO (${state.audioDurationSec}S)",
                color = Color.White, fontWeight = FontWeight.Bold,
            )
        }
        
        if (state.audioBase64 != null) {
            val context = androidx.compose.ui.platform.LocalContext.current
            var isPlaying by remember { mutableStateOf(false) }
            val mediaPlayer = remember { MediaPlayer() }
            
            DisposableEffect(Unit) {
                onDispose {
                    if (mediaPlayer.isPlaying) mediaPlayer.stop()
                    mediaPlayer.release()
                }
            }
            
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("🎙️ Recording Received", color = Amber, fontWeight = FontWeight.SemiBold)
                    Text(
                        "💾 Saved on this phone — cloud copy deleted",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = {
                            if (isPlaying) {
                                mediaPlayer.pause()
                                isPlaying = false
                            } else {
                                try {
                                    val bytes = Base64.decode(state.audioBase64, Base64.DEFAULT)
                                    val tempFile = File(context.cacheDir, "temp_playback.3gp")
                                    tempFile.writeBytes(bytes)
                                    
                                    mediaPlayer.reset()
                                    mediaPlayer.setDataSource(tempFile.absolutePath)
                                    mediaPlayer.prepare()
                                    mediaPlayer.start()
                                    isPlaying = true
                                    
                                    mediaPlayer.setOnCompletionListener {
                                        isPlaying = false
                                        // PRIVACY: nothing of the recording may
                                        // stay on this phone — wipe the temp
                                        // playback file as soon as it ends.
                                        tempFile.delete()
                                    }
                                } catch(e: Exception) {
                                    e.printStackTrace()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Success),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isPlaying) "PAUSE" else "PLAY RECORDING", color = Color.Black)
                    }
                }
            }
        }

        // --- LIVE broadcast (near-live audio / video / screen from the target phone) ---
        Text("Anti-theft: Live Broadcast", style = MaterialTheme.typography.titleMedium, color = Amber)

        if (!state.live.active) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { viewModel.startLiveAudio() },
                    enabled = !state.sending,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(56.dp),
                ) {
                    Text("LIVE AUDIO", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = { viewModel.startLiveVideo() },
                    enabled = !state.sending,
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(56.dp),
                ) {
                    Text("LIVE VIDEO", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
            // v1.6.0: live view of whatever is on the target phone's screen.
            // Uses the same one-time Accessibility setup as "SCREENSHOT".
            Button(
                onClick = { viewModel.startLiveScreen() },
                enabled = !state.sending,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Text("LIVE SCREEN", color = Color.White, fontWeight = FontWeight.Bold)
            }
            Text(
                "Near-live listening / front-camera / screen view of the target phone. " +
                    "Audio runs up to 10 min, video ~4.5 min and screen ~5 min, " +
                    "then stops by itself. (Screen needs the Accessibility service " +
                    "enabled on the target phone — the same one-time setup as Screenshot.)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // v1.10.8: live delivery feedback — sent / stalled (phone
                    // frozen, delivery may take ~2 min) / delivered / failed
                    // (exact reason). Without this the owner stared at
                    // "Waiting for the first frame..." forever.
                    if (state.live.statusText.isNotBlank()) {
                        Text(
                            state.live.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = when (state.live.phase) {
                                "stalled" -> Amber
                                "failed" -> Error
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    if (state.live.kind == "video" || state.live.kind == "screen") {
                        val isScreen = state.live.kind == "screen"
                        Text(
                            if (isScreen) "LIVE SCREEN - streaming..." else "LIVE VIDEO - streaming...",
                            color = Amber, fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        // v1.22.3 (audit H10): live frames arrive on their OWN
                        // StateFlow, collected by THIS preview only — the old
                        // per-frame SenderUiState copy recomposed the entire
                        // screen at the stream cadence just to paint one image.
                        val liveFrame by viewModel.liveFrame.collectAsState()
                        if (liveFrame.bytes != null) {
                            // Decode OFF the main thread — at the faster v1.6.0
                            // cadence a main-thread decode could jank the UI.
                            // produceState auto-cancels a stale decode when the
                            // next frame lands while one is still running.
                            val frameBitmap by produceState<android.graphics.Bitmap?>(
                                initialValue = null,
                                liveFrame.seq,
                            ) {
                                value = withContext(Dispatchers.Default) {
                                    val bytes = liveFrame.bytes
                                    if (bytes != null && bytes.isNotEmpty()) {
                                        runCatching {
                                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                        }.getOrNull()
                                    } else null
                                }
                            }
                            if (frameBitmap != null) {
                                Image(
                                    bitmap = frameBitmap!!.asImageBitmap(),
                                    contentDescription = "Live screen frame",
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                )
                            }
                        } else {
                            Text("Waiting for the first frame...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(modifier = Modifier.height(8.dp))
                        }
                        Text(
                            "Frames received: ${liveFrame.seq}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text("LIVE AUDIO - listening...", color = Amber, fontWeight = FontWeight.SemiBold)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            if (state.live.audioChunksPlayed > 0)
                                "Playing live sound (${state.live.audioChunksPlayed} chunks played)"
                            else "Waiting for the first sound chunk...",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        // v1.14.0: SPEAKER / EARPIECE — the sound used to be
                        // earpiece-only; now the loud speaker is the default
                        // and switchable live.
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.setSpeakerMode(true) },
                                enabled = !state.speakerOn,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (state.speakerOn) "SPEAKER ON" else "SPEAKER",
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            OutlinedButton(
                                onClick = { viewModel.setSpeakerMode(false) },
                                enabled = state.speakerOn,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("EARPIECE", fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(
                            if (state.speakerOn)
                                "Playing on the MAIN SPEAKER at full volume."
                            else "Playing on the EARPIECE — private listening.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.stopLiveStream() },
                        colors = ButtonDefaults.buttonColors(containerColor = Error),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("STOP LIVE", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // --- v1.7.0 REALTIME: direct phone-to-phone (WebRTC) — near-instant ---
        Text(
            "Realtime (Direct Connection)",
            style = MaterialTheme.typography.titleMedium,
            color = Amber,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "A DIRECT phone-to-phone link (no server in the middle): " +
                        "screen frames, camera video and microphone sound arrive " +
                        "almost instantly (0.1–0.4 s) instead of 2–4 s. " +
                        "Both phones need v1.7.0+; screen+voice needs v1.8.0+. " +
                        "The LIVE buttons above stay as the fallback.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))

                if (!state.rt.active) {
                    // THE CHECK BUTTON — the user asked for exactly this:
                    // prove FIRST whether a direct connection is possible.
                    Button(
                        onClick = { viewModel.rtCheck() },
                        enabled = !state.rt.checking,
                        colors = ButtonDefaults.buttonColors(containerColor = Success),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text(
                            if (state.rt.checking) "CHECKING…" else "CHECK REALTIME",
                            color = Color.White, fontWeight = FontWeight.Bold,
                        )
                    }
                    if (state.rt.checking) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            "Waking the other phone and testing a direct link " +
                                "(up to 45 s)…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.rt.checkText.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            state.rt.checkText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.rt.checkOk == true) Success else Error,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = { viewModel.rtStart(RealtimeService.KIND_SCREEN) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(56.dp),
                        ) {
                            Text("SCREEN (RT)", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                        }
                        Button(
                            onClick = { viewModel.rtStart(RealtimeService.KIND_CAMERA) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(56.dp),
                        ) {
                            Text("CAMERA (RT)", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    // v1.9.0 BACK CAMERA: the real-world view — what the other
                    // phone is POINTING AT (720p), not the holder's face.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = { viewModel.rtStart(RealtimeService.KIND_BACK_CAMERA) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(56.dp),
                        ) {
                            Text("BACK CAM (RT)", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                        }
                        Button(
                            onClick = { viewModel.rtStart(RealtimeService.KIND_AUDIO) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f).height(56.dp),
                        ) {
                            Text("AUDIO (RT)", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    // v1.7.4 VIDEO-CALL MODE: camera + microphone together.
                    Button(
                        onClick = { viewModel.rtStart(RealtimeService.KIND_CAM_AUDIO) },
                        colors = ButtonDefaults.buttonColors(containerColor = Amber),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    ) {
                        Text(
                            "CAMERA + VOICE (RT) — VIDEO CALL",
                            color = Color.Black, fontWeight = FontWeight.Bold,
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    // v1.8.0 SCREEN-CAST MODE: the other phone's screen + the
                    // room's voice together.
                    Button(
                        onClick = { viewModel.rtStart(RealtimeService.KIND_SCREEN_AUDIO) },
                        colors = ButtonDefaults.buttonColors(containerColor = Amber),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                    ) {
                        Text(
                            "SCREEN + VOICE (RT) — SCREEN CAST",
                            color = Color.Black, fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    // ---- active realtime session ----
                    Text(
                        "REALTIME ${state.rt.kind.uppercase()} — " +
                            (when (state.rt.phase) {
                                "live" -> "LIVE"
                                "negotiating" -> "linking…"   // v1.13.0: phone answered, WebRTC handshake
                                else -> "waking…"             // v1.13.0: honest — cold-wake pushes going out
                            }),
                        color = Amber, fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    when (state.rt.kind) {
                        RealtimeService.KIND_SCREEN, RealtimeService.KIND_SCREEN_AUDIO -> {
                            // v1.22.3 (audit H10): realtime frames arrive on
                            // their OWN StateFlow, collected by THIS preview
                            // only — no more per-frame whole-screen
                            // recompositions (the recomposition storm).
                            val rtFrame by viewModel.rtFrame.collectAsState()
                            if (rtFrame.bytes != null) {
                                val rtFrameBitmap by produceState<android.graphics.Bitmap?>(
                                    initialValue = null,
                                    rtFrame.seq,
                                ) {
                                    val decoded = withContext(Dispatchers.Default) {
                                        val bytes = rtFrame.bytes
                                        if (bytes != null && bytes.isNotEmpty()) {
                                            runCatching {
                                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                            }.getOrNull()
                                        } else null
                                    }
                                    if (decoded != null) value = decoded
                                }
                                if (rtFrameBitmap != null) {
                                    Image(
                                        bitmap = rtFrameBitmap!!.asImageBitmap(),
                                        contentDescription = "Realtime screen frame",
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    )
                                }
                                Text(
                                    "Frames received: ${rtFrame.seq}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (state.rt.kind == RealtimeService.KIND_SCREEN_AUDIO) {
                                    Text(
                                        "You SEE the screen and HEAR the room — " +
                                            "sound plays on this phone in real time.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Success,
                                    )
                                }
                            } else {
                                Text(
                                    state.rt.statusText.ifBlank { "Connecting directly…" },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        RealtimeService.KIND_CAMERA, RealtimeService.KIND_CAM_AUDIO,
                        RealtimeService.KIND_BACK_CAMERA -> {
                            val track = state.rt.videoTrack
                            val eglCtx = viewModel.rtEglContext
                            if (track != null && eglCtx != null) {
                                // v1.17.0 RACE FIX: the old code attached the
                                // sink in a DisposableEffect(track) that read
                                // rendererRef.value at effect time — but the
                                // AndroidView factory may not have run yet at
                                // that instant, so the renderer was null, the
                                // addSink was SKIPPED, and nothing ever retried
                                // → connected session, live audio, BLACK video
                                // (the exact "অনেক সময় ব্লাক হয়ে থাকে" report).
                                // The attach now happens INSIDE the factory
                                // (the renderer exists at that exact moment —
                                // it IS `this`) and the `update` lambda swaps
                                // sinks idempotently if the track object ever
                                // changes mid-session (relay-retry rebuild).
                                val rendererRef = remember { mutableStateOf<SurfaceViewRenderer?>(null) }
                                val sinkTrack = remember { mutableStateOf<VideoTrack?>(null) }
                                DisposableEffect(Unit) {
                                    onDispose {
                                        runCatching {
                                            val r = rendererRef.value
                                            val t = sinkTrack.value
                                            if (r != null && t != null) t.removeSink(r)
                                            r?.release()
                                        }
                                        rendererRef.value = null
                                        sinkTrack.value = null
                                    }
                                }
                                // v1.9.0: the BACK camera is a real-world view —
                                // mirroring it (the selfie default) would flip text
                                // and signage left-right. Front modes keep the mirror.
                                // v1.20.0: the mirror now follows the LIVE lens, not
                                // the kind — a voice+camera session flipped to the
                                // back lens mid-session must un-mirror immediately.
                                val mirror = state.rt.cameraSide.ifBlank {
                                    if (state.rt.kind == RealtimeService.KIND_BACK_CAMERA) "back" else "front"
                                } == "front"
                                AndroidView(
                                    factory = { ctx ->
                                        SurfaceViewRenderer(ctx).apply {
                                            runCatching {
                                                init(eglCtx, null)
                                                setMirror(mirror)
                                                setEnableHardwareScaler(true)
                                                // v1.21.10 "পুরো এড়িয়া": the
                                                // kid streams an EXACT 4:3
                                                // full-sensor frame (v1.20.2
                                                // fullFovCaptureSize). FIT +
                                                // the 4:3 box below guarantee
                                                // the WHOLE frame is visible —
                                                // the old fixed 320 dp height
                                                // with default BALANCED scaling
                                                // center-cropped the edges on
                                                // every screen whose width/
                                                // 320dp was not exactly 4:3.
                                                setScalingType(
                                                    org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT
                                                )
                                            }
                                            runCatching { track.addSink(this) }
                                            sinkTrack.value = track
                                            rendererRef.value = this
                                        }
                                    },
                                    update = { renderer ->
                                        if (sinkTrack.value !== track) {
                                            sinkTrack.value?.let { old ->
                                                runCatching { old.removeSink(renderer) }
                                            }
                                            runCatching { track.addSink(renderer) }
                                            sinkTrack.value = track
                                        }
                                        // v1.20.0: a mid-session FLIP to the back
                                        // lens un-mirrors the live view (real-world
                                        // text stays readable); back to front
                                        // re-mirrors it like a selfie call.
                                        runCatching { renderer.setMirror(mirror) }
                                    },
                                    // v1.21.10 "পুরো এড়িয়া": match the streamed
                                    // 4:3 aspect — zero crop, zero bars; on rare
                                    // 16:9-only kid sensors the FIT scaling above
                                    // letterboxes instead of cropping.
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(4f / 3f),
                                )
                                // v1.22.2: the ACTUAL incoming resolution +
                                // fps (owner's own getStats) — one glance
                                // answers "is the full-sensor view really
                                // flowing?" (big numbers = yes; a cropped
                                // sub-mode would show a small size).
                                if (state.rt.videoInfo.isNotBlank()) {
                                    Text(
                                        state.rt.videoInfo,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                // v1.20.1 THE SILENT-FLIP FIX: the live camera
                                // branch NEVER rendered statusText before — every
                                // flip outcome (switched / failed / timed out /
                                // still switching) is written to statusText, so
                                // on v1.20.0 the button just quietly re-enabled
                                // and the user was told NOTHING. This line makes
                                // each state visible right under the video.
                                if (state.rt.statusText.isNotBlank()) {
                                    Text(
                                        state.rt.statusText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    when (state.rt.kind) {
                                        RealtimeService.KIND_CAM_AUDIO ->
                                            "Live video call — you SEE and HEAR the other phone in real time."
                                        RealtimeService.KIND_BACK_CAMERA ->
                                            "Live BACK camera — the real-world view of what the other phone points at."
                                        else -> "Live video — direct connection."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                // v1.20.0 FLIP CAMERA: front <-> back, live, for the
                                // voice+camera session — rides the session's own
                                // data channel; the kid hot-swaps the capturer and
                                // replies, so the button re-enables on the answer.
                                if (state.rt.kind == RealtimeService.KIND_CAM_AUDIO &&
                                    state.rt.phase == "live"
                                ) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedButton(
                                        onClick = { viewModel.rtFlipCamera() },
                                        enabled = !state.rt.flipPending,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            if (state.rt.flipPending) "SWITCHING CAMERA…"
                                            else "FLIP CAMERA — now " +
                                                (if (state.rt.cameraSide == "back") "BACK" else "FRONT"),
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                    Text(
                                        "Switch the live lens front <-> back any time — " +
                                            "the back lens streams the widest full-area view (1600x1200).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            } else {
                                Text(
                                    state.rt.statusText.ifBlank { "Waiting for the camera track…" },
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        else -> {
                            // audio
                            Text(
                                "LISTENING LIVE — direct mic connection. " +
                                    "Sound plays in real time on this phone.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // v1.14.0: SPEAKER / EARPIECE toggle for REALTIME sessions
                    // that carry sound (audio / video call / screen cast). The
                    // sound used to be earpiece-only; now the loud speaker is
                    // the default and switchable live — both options, as asked.
                    if (state.rt.phase == "live" && (
                        state.rt.kind == RealtimeService.KIND_AUDIO ||
                        state.rt.kind == RealtimeService.KIND_CAM_AUDIO ||
                        state.rt.kind == RealtimeService.KIND_SCREEN_AUDIO
                    )) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.setSpeakerMode(true) },
                                enabled = !state.speakerOn,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (state.speakerOn) "SPEAKER ON" else "SPEAKER",
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            OutlinedButton(
                                onClick = { viewModel.setSpeakerMode(false) },
                                enabled = state.speakerOn,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("EARPIECE", fontWeight = FontWeight.Bold)
                            }
                        }
                        Text(
                            if (state.speakerOn)
                                "MAIN SPEAKER at full volume — switch to earpiece any time."
                            else "EARPIECE — private listening. Switch back to the loud speaker any time.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.rt.phase != "live") {
                        Text(
                            state.rt.statusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.rtStop() },
                        colors = ButtonDefaults.buttonColors(containerColor = Error),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("STOP REALTIME", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
                } // ---- end of tab 1: LIVE VIEW ----

                // ---- tab 2: MONITOR — lock, phone status, reports, location ----
                2 -> {
        // --- v1.9.0 REMOTE CONTROL: instant screen lock + live phone status ---
        Text("Remote Control", style = MaterialTheme.typography.titleMedium, color = Amber)
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                if (selectedDevice != null) {
                    Text(
                        "Status of ${deviceDisplayName(selectedDevice, state.deviceLabels)}",
                        color = Amber, fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    // v1.16.1: version health on the status card too — the
                    // picker row is transient, this card is the reference view.
                    VersionLine(selectedDevice)
                    Spacer(modifier = Modifier.height(4.dp))
                    val batt = selectedDevice.batteryPct
                    val chg = selectedDevice.charging
                    val net = selectedDevice.net
                    val wifi = selectedDevice.wifiSsid
                    if (batt != null || net != null) {
                        Text(
                            buildString {
                                if (batt != null && batt >= 0) {
                                    append("🔋 Battery: $batt%")
                                    if (chg == true) append(" (charging)")
                                    append("  •  ")
                                }
                                when (net) {
                                    "wifi" -> {
                                        append("📶 Wi-Fi")
                                        if (!wifi.isNullOrBlank()) append(" — \"$wifi\"")
                                    }
                                    "mobile" -> append("📶 Mobile data")
                                    "none" -> append("📡 No internet")
                                    else -> append("📡 Network unknown")
                                }
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "${presenceLabel(selectedDevice)} — refreshed every ~15 min " +
                                "by that phone's heartbeat.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isDeviceActive(selectedDevice)) Success
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "Battery / network of the other phone appears here once that " +
                                "phone runs app v1.9.0+ (its heartbeat reports it).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }
                Button(
                    onClick = { showLockConfirm = true },
                    enabled = !state.sending && !state.isSendingLock,
                    colors = ButtonDefaults.buttonColors(containerColor = Error),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Text(
                        if (state.isSendingLock) "LOCKING…" else "🔒 LOCK SCREEN NOW",
                        color = Color.White, fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    "Instantly locks the other phone's screen using its device admin " +
                        "(the \"Protection Against Removal\" you activated on that phone " +
                        "during setup). Nothing is shown there — the screen just goes dark.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // --- v1.7.4 APP USAGE: which apps were used in the last 24 h ---
        Text(
            "Anti-theft: App Usage",
            style = MaterialTheme.typography.titleMedium,
            color = Amber,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Asks the other phone which apps were used in the last 24 h " +
                        "and for how many minutes (top 20). Needs a ONE-TIME grant on " +
                        "that phone: Settings -> Special app access -> Usage access.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (state.usageApps.isEmpty()) {
                    Button(
                        onClick = { viewModel.requestUsageReport() },
                        enabled = !state.sending && !state.isRequestingUsage,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text(
                            if (state.isRequestingUsage) "REQUESTING…" else "APP USAGE (24 H)",
                            color = Color.White, fontWeight = FontWeight.Bold,
                        )
                    }
                } else {
                    val totalMinutes = state.usageApps.sumOf { it.minutes }
                    Text(
                        "Screen time (24 h): ${formatMinutes(totalMinutes)}",
                        color = Amber, fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    state.usageApps.forEach { entry ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                entry.app,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                "${entry.minutes} min",
                                color = Color.White, fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.requestUsageReport() },
                        enabled = !state.sending && !state.isRequestingUsage,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text(
                            if (state.isRequestingUsage) "REQUESTING…" else "REFRESH",
                            color = Color.White, fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        }

        // --- v1.9.0 CALLS + SMS: who called / texted the other phone ---
        Text(
            "Calls + SMS",
            style = MaterialTheme.typography.titleMedium,
            color = Amber,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Asks the other phone for its last 50 calls (who, when, how long, " +
                        "in/out/missed) and last SMS messages (who, text, when). Needs a " +
                        "ONE-TIME grant on that phone: this app's Setup screen -> " +
                        "\"Calls & SMS\" card. The report arrives encrypted and the cloud " +
                        "copy is deleted immediately.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (state.isRequestingCalls) {
                    Text(
                        "Requesting the calls + SMS report…",
                        color = Amber, fontWeight = FontWeight.SemiBold,
                    )
                } else if (state.callEntries.isEmpty() && state.smsEntries.isEmpty()) {
                    Button(
                        onClick = { viewModel.requestCallsSmsReport() },
                        enabled = !state.sending,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text("CALLS + SMS REPORT", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                } else {
                    if (state.callEntries.isNotEmpty()) {
                        Text(
                            "📞 Last calls (${state.callEntries.size})",
                            color = Amber, fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        state.callEntries.take(20).forEach { c ->
                            Column(modifier = Modifier.padding(vertical = 3.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        (if (c.name.isNotBlank()) "${c.name} (${c.number})" else c.number)
                                            .ifBlank { "Unknown number" },
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    Text(
                                        when (c.type) {
                                            "in" -> "📥 incoming"
                                            "out" -> "📤 outgoing"
                                            "missed" -> "❌ missed"
                                            "rejected" -> "🚫 rejected"
                                            else -> c.type
                                        },
                                        color = if (c.type == "missed") Error else Color.White,
                                        fontWeight = FontWeight.SemiBold,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                Text(
                                    "${com.signal.receiver.util.Extensions.fullDateTime(c.ts)}" +
                                        if (c.durSec > 0) "  •  ${c.durSec / 60}m ${c.durSec % 60}s" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (state.smsEntries.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            "💬 SMS messages (${state.smsEntries.size})",
                            color = Amber, fontWeight = FontWeight.Bold,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        state.smsEntries.take(20).forEach { s ->
                            Column(modifier = Modifier.padding(vertical = 3.dp)) {
                                Text(
                                    "${if (s.box == "in") "📥 from" else "📤 to"} " +
                                        s.address.ifBlank { "unknown" },
                                    color = Color.White, fontWeight = FontWeight.SemiBold,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                if (s.body.isNotBlank()) {
                                    Text(
                                        s.body,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    com.signal.receiver.util.Extensions.fullDateTime(s.ts),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.requestCallsSmsReport() },
                        enabled = !state.sending && !state.isRequestingCalls,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("REFRESH", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // --- v1.9.0 NOTIFICATIONS: WhatsApp / Messenger / every app's alerts ---
        Text(
            "Notifications",
            style = MaterialTheme.typography.titleMedium,
            color = Amber,
        )
        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    "Asks the other phone for the notifications it received in the last " +
                        "48 h — WhatsApp and Messenger messages, and every other app's " +
                        "alerts, with their text. Needs a ONE-TIME grant on that phone: " +
                        "Settings -> Notification access -> this app. Nothing is uploaded " +
                        "live; the report arrives encrypted and the cloud copy is deleted " +
                        "immediately.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))
                if (state.isRequestingNotif) {
                    Text(
                        "Requesting the notification report…",
                        color = Amber, fontWeight = FontWeight.SemiBold,
                    )
                } else if (state.notifEntries.isEmpty()) {
                    Button(
                        onClick = { viewModel.requestNotifReport() },
                        enabled = !state.sending,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text("NOTIFICATION REPORT (48 H)", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Text(
                        "🔔 ${state.notifEntries.size} notifications (newest first)",
                        color = Amber, fontWeight = FontWeight.Bold,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    state.notifEntries.take(30).forEach { n ->
                        Column(modifier = Modifier.padding(vertical = 3.dp)) {
                            Text(
                                if (n.title.isNotBlank()) "${n.app}: ${n.title}" else n.app,
                                color = Color.White, fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            if (n.text.isNotBlank()) {
                                Text(
                                    n.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                com.signal.receiver.util.Extensions.fullDateTime(n.ts),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.requestNotifReport() },
                        enabled = !state.sending && !state.isRequestingNotif,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Text("REFRESH", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // --- v1.12.0 FILE MANAGER: browse + download the other phone's files ---
        Spacer(modifier = Modifier.height(16.dp))
        Text("Anti-theft: File Manager", style = MaterialTheme.typography.titleMedium, color = Amber)

        if (!state.files.active) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Browse the other phone's files like a file manager — photos, downloads, " +
                            "WhatsApp media, documents, everything on its storage. Every folder " +
                            "opens a REAL-TIME listing from that phone (nothing is stored in any " +
                            "database — the listing is read fresh each time). Tap a photo to VIEW " +
                            "it instantly in-app (the other phone sends a compressed preview — no " +
                            "download needed), or tap any file to download it straight to this " +
                            "phone's Downloads (up to 20 MB). " +
                            "Needs a ONE-TIME grant on that phone: this app -> Setup -> " +
                            "\"10. All Files Access\".",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { viewModel.openFileManager() },
                        enabled = !state.files.requesting,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text(
                            if (state.files.requesting) "OPENING…" else "OPEN FILES",
                            color = Color.White, fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
        } else {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    // --- Path bar: UP / path / REFRESH / CLOSE ---
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { viewModel.browseUp() },
                            enabled = state.files.path != state.files.root,
                        ) { Text("UP", color = Amber, fontWeight = FontWeight.Bold) }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Folder:",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                state.files.path.removePrefix(state.files.root).ifBlank { "/ (storage root)" },
                                color = Amber, fontWeight = FontWeight.SemiBold,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        TextButton(
                            onClick = { viewModel.refreshFiles() },
                            enabled = !state.files.requesting,
                        ) { Text(if (state.files.requesting) "…" else "REFRESH", color = Amber) }
                        TextButton(onClick = { viewModel.closeFileManager() }) {
                            Text("CLOSE", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }

                    // --- Status line (requesting / error / counts) ---
                    if (state.files.requesting) {
                        Text(state.files.statusText, color = Amber, style = MaterialTheme.typography.bodySmall)
                    } else if (state.files.isError) {
                        Text(state.files.statusText, color = Error, style = MaterialTheme.typography.bodySmall)
                    } else if (state.files.truncated) {
                        Text(
                            "Showing the first ${state.files.entries.size} of ${state.files.total} " +
                                "entries (folders first) — open a subfolder to see more.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else if (state.files.total > 0) {
                        Text(
                            "${state.files.total} items",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    // --- Entries (dirs first — same order the kid sent) ---
                    if (!state.files.requesting || state.files.entries.isNotEmpty()) {
                        var showAll by remember(state.files.path) { mutableStateOf(false) }
                        val shown = if (showAll) state.files.entries
                        else state.files.entries.take(100)
                        shown.forEach { e ->
                            // v1.17.0: VIEW covers all three peekable media
                            // kinds — a photo shows itself, a video shows a
                            // seekable frame thumbnail, an audio shows its
                            // duration + album art. Everything else downloads.
                            val isPhoto = !e.isDir && FileBrowser.isImageFileName(e.name)
                            val isVideo = !e.isDir && FileBrowser.isVideoFileName(e.name)
                            val isAudio = !e.isDir && FileBrowser.isAudioFileName(e.name)
                            val isPeekable = isPhoto || isVideo || isAudio
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !state.files.requesting) {
                                        if (e.isDir) viewModel.browseFiles(e.path)
                                        else if (isPeekable) viewModel.peekFile(e)
                                        else viewModel.downloadFile(e)
                                    }
                                    .padding(vertical = 6.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (e.isDir) "${e.name}/" else e.name,
                                    color = if (e.isDir) Amber else Color.White,
                                    fontWeight = if (e.isDir) FontWeight.SemiBold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (!e.isDir) {
                                    if (isPeekable) {
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            when {
                                                isVideo -> "FRAMES"
                                                isAudio -> "INFO"
                                                else -> "VIEW"
                                            },
                                            color = Success,
                                            fontWeight = FontWeight.Bold,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        formatFileSize(e.size),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                        if (!showAll && state.files.entries.size > 100) {
                            TextButton(
                                onClick = { showAll = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("SHOW ALL ${state.files.entries.size} ENTRIES", color = Amber) }
                        }
                        if (state.files.entries.isEmpty() && !state.files.requesting && !state.files.isError) {
                            Text(
                                "Empty folder.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }

        // --- v1.12.0 download banner (progress / saved / failed) ---
        val dl = state.fileDownload
        if (dl.name.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Download: ${dl.name}",
                        color = Amber, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (dl.active) {
                        if (dl.totalBytes > 0) {
                            LinearProgressIndicator(
                                progress = { (dl.bytesReceived.toFloat() / dl.totalBytes).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Text(
                            "${formatFileSize(dl.bytesReceived)}" +
                                (if (dl.totalBytes > 0) " / ${formatFileSize(dl.totalBytes)}" else "") +
                                " — ${dl.statusText}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { viewModel.cancelFileDownload() }) {
                            Text("CANCEL", color = Error)
                        }
                    } else {
                        Text(
                            dl.statusText,
                            color = if (dl.isError) Error else Success,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { viewModel.clearFileDownloadBanner() }) {
                            Text("DISMISS", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }

        // --- v1.16.0/v1.17.0 media peek viewer (inline preview, no download) ---
        val pk = state.filePeek
        if (pk.name.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        when (pk.kind) {
                            "video" -> "Video: ${pk.name}"
                            "audio" -> "Audio: ${pk.name}"
                            else -> "Photo: ${pk.name}"
                        },
                        color = Amber, fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (pk.active) {
                        Text(
                            pk.statusText,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        TextButton(onClick = { viewModel.cancelFilePeek() }) {
                            Text("CANCEL", color = Error)
                        }
                    } else if (pk.isError) {
                        Text(pk.statusText, color = Error, style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { viewModel.clearFilePeekViewer() }) {
                            Text("DISMISS", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        // ---- the arrived preview: photo / video frame / audio art ----
                        if (pk.photoBase64 != null) {
                            val peekBitmap = decodedStillBitmap(pk.photoBase64)
                            if (peekBitmap != null) {
                                Image(
                                    bitmap = peekBitmap.asImageBitmap(),
                                    contentDescription = when (pk.kind) {
                                        "video" -> "Video frame preview"
                                        "audio" -> "Album art preview"
                                        else -> "Photo preview"
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 8.dp),
                                )
                            }
                        } else if (pk.kind == "video") {
                            Text(
                                "No thumbnail for this video (codec not supported on that " +
                                    "phone) — the facts below still identify it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (pk.kind == "audio") {
                            Text(
                                "🎵 No album art in this file — the facts below still identify it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        // ---- per-kind facts line ----
                        val durLabel = pk.durationMs.let { d ->
                            if (d > 0) {
                                val s = d / 1000
                                "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
                            } else null
                        }
                        Text(
                            buildString {
                                when (pk.kind) {
                                    "video" -> {
                                        if (pk.width > 0 && pk.height > 0) append("${pk.width}×${pk.height}")
                                        durLabel?.let { append(if (isNotBlank()) " • " else "").append(it) }
                                        if (pk.fullSizeBytes > 0) append(" • full file ${formatFileSize(pk.fullSizeBytes)}")
                                    }
                                    "audio" -> {
                                        durLabel?.let { append(it) }
                                        if (pk.fullSizeBytes > 0) append(if (isNotBlank()) " • " else "").append("full file ${formatFileSize(pk.fullSizeBytes)}")
                                    }
                                    else -> append("Preview ${formatFileSize(pk.previewBytes)} — original ${formatFileSize(pk.fullSizeBytes)}")
                                }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        // ---- v1.17.0 VIDEO SCRUB: drag, release, the frame at
                        //      that position arrives from the other phone ----
                        if (pk.kind == "video" && pk.durationMs > 0) {
                            var sliderPos by remember(pk.name, pk.durationMs) { mutableStateOf(0f) }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                if (pk.posMs >= 0)
                                    "Showing the frame at ${(pk.posMs / 1000 / 60)}:${((pk.posMs / 1000) % 60).toString().padStart(2, '0')} — drag the slider to jump."
                                else
                                    "Drag to any moment — release, and that exact frame arrives from the other phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Success,
                            )
                            Slider(
                                value = sliderPos,
                                onValueChange = { sliderPos = it },
                                onValueChangeFinished = {
                                    viewModel.scrubVideoPeek((sliderPos * pk.durationMs).toLong())
                                },
                                valueRange = 0f..pk.durationMs.toFloat(),
                            )
                            Text(
                                "The full video never leaves the other phone — only the one " +
                                    "frame you asked for.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (pk.kind == "audio") {
                            Text(
                                "Peek shows the track's facts + art. DOWNLOAD brings the " +
                                    "full file over to play it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text(
                                "Preview sent by the other phone — ${formatFileSize(pk.previewBytes)}. " +
                                    "SAVE brings the original over at full quality.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row {
                            TextButton(onClick = { viewModel.downloadPeekedFile() }) {
                                Text("SAVE FULL COPY", color = Success, fontWeight = FontWeight.Bold)
                            }
                            TextButton(onClick = { viewModel.clearFilePeekViewer() }) {
                                Text("CLOSE", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        Text("Anti-theft: Live Tracking", style = MaterialTheme.typography.titleMedium, color = Amber)
        
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = { viewModel.startTracking() },
                enabled = !state.sending && !state.trackingActive,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).height(56.dp),
            ) {
                Text("START TRACKING", color = Color.White, fontWeight = FontWeight.Bold)
            }
            
            Button(
                onClick = { viewModel.stopTracking() },
                enabled = !state.sending && state.trackingActive,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1f).height(56.dp),
            ) {
                Text("STOP TRACKING", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }

        // --- v1.9.0 LOCATION BREADCRUMBS: periodic history, no start needed ---
        if (selectedDevice != null && !selectedDevice.crumbs.isNullOrEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // orEmpty(): no smart-cast dependency across the lambda.
                    val crumbs = selectedDevice.crumbs.orEmpty().sortedByDescending { it.ts }
                    Text(
                        "🧭 Location History (last ${crumbs.size} points)",
                        color = Amber, fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "One point saved automatically every ~15 min by that phone's " +
                            "heartbeat — no tracking command needed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    crumbs.take(10).forEach { c ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                com.signal.receiver.util.Extensions.fullDateTime(c.ts),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                "%.5f, %.5f".format(c.lat, c.lng),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White, fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    // Tap-to-map the newest point.
                    val newest = crumbs.first()
                    Spacer(modifier = Modifier.height(6.dp))
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    TextButton(onClick = {
                        val uri = android.net.Uri.parse("https://maps.google.com/?q=${newest.lat},${newest.lng}")
                        runCatching {
                            ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri))
                        }
                    }) {
                        Text("OPEN LATEST POINT IN MAPS", color = Success)
                    }
                }
            }
        } else if (selectedDevice != null) {
            Text(
                "Location history: no points yet from ${deviceDisplayName(selectedDevice, state.deviceLabels)} — its " +
                    "heartbeat saves one point every ~15 min once it runs app v1.9.0+ " +
                    "with Location permission granted.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        
        if (state.trackingActive) {
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("📍 Live Location Updates", color = Amber, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (state.targetLat == null || state.targetLng == null) {
                        Text("Tracking started. Waiting for receiver's GPS signal...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.height(8.dp))
                    } else {
                        Text("Latitude: ${state.targetLat}")
                        Text("Longitude: ${state.targetLng}")
                        Text("Last Updated: ${com.signal.receiver.util.Extensions.fullDateTime(state.targetLocationUpdatedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    
                    // Always show the map, use default coordinates if null (Dhaka, Bangladesh)
                    val mapLat = state.targetLat ?: 23.8103
                    val mapLng = state.targetLng ?: 90.4125
                    
                    LiveSatelliteMap(
                        lat = mapLat,
                        lng = mapLng,
                        modifier = Modifier.fillMaxWidth().height(250.dp)
                    )
                    
                    if (state.targetLat != null && state.targetLng != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        val context = androidx.compose.ui.platform.LocalContext.current
                        Button(
                            onClick = {
                                val uri = android.net.Uri.parse("https://maps.google.com/?q=${state.targetLat},${state.targetLng}")
                                val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                                context.startActivity(intent)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Success),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("OPEN IN GOOGLE MAPS APP", color = Color.Black)
                        }
                    }
                }
            }
        }
                } // ---- end of tab 2: MONITOR ----
            } // ---- end of when (selectedTab) ----
        } // ---- end of scrollable tab content ----

        // --- LOCK confirmation dialog (global: can be triggered only from the
        //     MONITOR tab, but lives outside the branches so it stays put) ---
        if (showLockConfirm) {
            AlertDialog(
                onDismissRequest = { showLockConfirm = false },
                title = { Text("Lock the other phone now?") },
                text = {
                    Text(
                        "The selected phone's screen locks immediately. It can be unlocked " +
                            "normally with its PIN / pattern / fingerprint — this is a lock, " +
                            "not a block."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showLockConfirm = false
                        viewModel.lockNow()
                    }) { Text("LOCK NOW", color = Error) }
                },
                dismissButton = {
                    TextButton(onClick = { showLockConfirm = false }) { Text("Cancel") }
                },
            )
        }

        // --- v1.10.0 PINNED STATUS BAR: what the last command is doing RIGHT NOW ---
        // The old result text lived in a small card at the very top of one
        // giant scroll — after tapping a button far below it the owner could
        // not tell what was happening ("signal sent, waiting..."). This bar
        // is pinned above the bottom edge, visible on EVERY tab, and shows a
        // colored state + a live elapsed timer while the other phone works.
        if (state.resultText.isNotBlank()) {
            LastCommandBar(state)
        }
        // --- Manage devices dialog (remove old / uninstalled phones) ---
        if (showManage) {
            AlertDialog(
                onDismissRequest = { showManage = false },
                title = { Text("Manage Devices") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Phones with the app installed stay listed automatically. " +
                                "Remove an entry only if that phone no longer has the app — " +
                                "removed phones with the app still installed come back by " +
                                "themselves within ~15 minutes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.devices.isEmpty() && !state.loadingDevices) {
                            Text("No devices registered yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        state.devices.forEach { device ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    val tag = if (device.appType == "kid") " [protected]" else ""
                                    // v1.19.11: the owner's own label first, the
                                    // phone's model as fallback — never the raw id.
                                    Text(
                                        deviceDisplayName(device, state.deviceLabels) + tag,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    // v1.19.12: this row is THIS phone itself — the
                                    // anchor that identifies every OTHER row too.
                                    if (state.ownDeviceId.isNotBlank() &&
                                        device.deviceId == state.ownDeviceId
                                    ) {
                                        Text(
                                            "📱 This phone — the one in your hand",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Amber,
                                        )
                                    }
                                    Text(
                                        presenceLabel(device),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isDeviceActive(device)) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    // v1.19.12: when this entry first appeared — a
                                    // recently-added row here is the freshly-linked /
                                    // reinstalled phone (its predecessor goes stale).
                                    if (device.createdAt > 0L) {
                                        Text(
                                            "Added ${Extensions.relativeTime(device.createdAt)} ago",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    // v1.19.11: un-acknowledged rebind marker — the
                                    // same warning the pinned card shows for the
                                    // selected device, visible here for ANY device.
                                    if (device.rebindAt != null && device.rebindAt > 0L &&
                                        state.rebindAcks[device.deviceId] != device.rebindAt
                                    ) {
                                        Text(
                                            "⚠ Re-registered from a different install " +
                                                "${Extensions.relativeTime(device.rebindAt)} ago",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Error,
                                        )
                                    }
                                    // v1.19.0: remote account-link state per device.
                                    accountLinkLine(device)?.let { line ->
                                        Text(
                                            line,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (device.accountLinked == true) Success
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    permHealthLabel(device)?.let {
                                        Text(
                                            it,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (it.startsWith("✓")) Success else Error,
                                        )
                                    }
                                }
                                // v1.19.11: give this device a name of your own
                                // (local, this phone only) — shown in the picker.
                                // v1.19.14 (audit L4): prefill falls back to the
                                // CLOUD copy (v1.19.13) when no local label exists
                                // — e.g. after a reinstall — so a named device
                                // never looks unnamed here; saving fixes both.
                                IconButton(onClick = {
                                    renameText = state.deviceLabels[device.deviceId]?.takeIf { it.isNotBlank() }
                                        ?: device.ownerLabel?.takeIf { it.isNotBlank() }
                                        ?: ""
                                    renameTarget = device
                                }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = "Rename device",
                                        tint = Amber,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                // v1.19.11: full details — model, version, status,
                                // and the complete device id (copyable), which no
                                // longer appears anywhere else in the UI.
                                IconButton(onClick = { infoTarget = device }, modifier = Modifier.size(36.dp)) {
                                    Icon(
                                        Icons.Default.Info,
                                        contentDescription = "Device information",
                                        tint = Amber,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                // v1.19.0: remotely + invisibly deliver the shared
                                // account to this phone (kid phones have NO
                                // account UI — this is the ONLY way they join).
                                if (device.accountLinked != true && !device.linkPublicKey.isNullOrBlank()) {
                                    TextButton(onClick = {
                                        linkPassword = ""
                                        linkTarget = device
                                    }) {
                                        Text("Link", color = MaterialTheme.colorScheme.primary)
                                    }
                                }
                                TextButton(onClick = { deleteTarget = device }) {
                                    Text("Remove", color = Error)
                                }
                            }
                        }
                        if (state.staleDevices.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            TextButton(onClick = { viewModel.deleteStaleDevices() }) {
                                Text("REMOVE ALL NOT SEEN 7+ DAYS", color = Error)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showManage = false }) { Text("Done") }
                },
            )
        }

        // --- Delete confirmation ---
        deleteTarget?.let { device ->
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("Remove device?") },
                text = {
                    Text(
                        "Remove '${deviceDisplayName(device, state.deviceLabels)}' from the list? If the app is still " +
                            "installed on that phone it will reappear automatically " +
                            "within ~15 minutes."
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.deleteDevice(device.deviceId)
                        deleteTarget = null
                    }) { Text("Remove", color = Error) }
                },
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
                },
            )
        }

        // --- v1.19.11 RENAME dialog: owner-chosen display name, local-only ---
        renameTarget?.let { device ->
            AlertDialog(
                onDismissRequest = { renameTarget = null },
                title = { Text("Name this device") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "A name of your choice (e.g. \"Tam\", \"My phone\"). " +
                                "It replaces the device id in your picker AND appears " +
                                "on that phone's own app as its device name — that is " +
                                "how you both tell which entry is which phone. Keep the " +
                                "name neutral; whoever holds that phone will see it.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedTextField(
                            value = renameText,
                            onValueChange = { renameText = it.take(40) },
                            label = { Text("Device name") },
                            singleLine = true,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        viewModel.setDeviceLabel(device.deviceId, renameText)
                        renameTarget = null
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
                },
            )
        }

        // --- v1.19.11 DEVICE INFO dialog: everything about the phone in one
        // place — the ONLY place the full device id is shown (with COPY) ---
        infoTarget?.let { device ->
            val clipboard = LocalClipboardManager.current
            AlertDialog(
                onDismissRequest = { infoTarget = null },
                title = { Text(deviceDisplayName(device, state.deviceLabels)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        // v1.19.12: the direct answer to "which phone is this
                        // entry?" — either the phone in your hand, or another
                        // one (which the 🔔 Ring button below will identify
                        // physically in seconds).
                        InfoLine(
                            "Which phone is this?",
                            if (state.ownDeviceId.isNotBlank() && device.deviceId == state.ownDeviceId)
                                "📱 This phone — the one in your hand"
                            else "Another phone (not this one)",
                        )
                        InfoLine("Model / registered name", device.deviceName)
                        InfoLine(
                            "Type",
                            if (device.appType == "kid") "Protected (kid app)" else "Full app"
                        )
                        InfoLine("App version", device.appVersion ?: "unknown (old build)")
                        InfoLine("Presence", presenceLabel(device))
                        InfoLine(
                            "Added",
                            if (device.createdAt > 0L)
                                "${Extensions.relativeTime(device.createdAt)} ago"
                            else "unknown (old entry)",
                        )
                        accountLinkLine(device)?.let { InfoLine("Account", it) }
                        device.batteryPct?.let {
                            InfoLine(
                                "Battery",
                                "$it%" + (if (device.charging == true) " (charging)" else "")
                            )
                        }
                        device.net?.let { net ->
                            InfoLine(
                                "Network",
                                net + (device.wifiSsid?.let { s -> " — $s" } ?: "")
                            )
                        }
                        if (device.rebindAt != null && device.rebindAt > 0L) {
                            InfoLine(
                                "Re-registered",
                                "${Extensions.relativeTime(device.rebindAt)} ago" +
                                    (if (state.rebindAcks[device.deviceId] == device.rebindAt)
                                        " (acknowledged by you)" else "")
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            "Tap 🔔 RING to make this entry's phone ring loudly for 6 " +
                                "seconds — whichever phone makes noise IS this entry. " +
                                "Works even on old app builds.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            "Device ID (for support — tap to copy):",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            device.deviceId,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    clipboard.setText(AnnotatedString(device.deviceId))
                                }
                                .padding(vertical = 4.dp),
                            color = Amber,
                        )
                    }
                },
                confirmButton = {
                    Row {
                        // v1.19.12 IDENTIFY RING: 6 s loud ring + auto-stop on
                        // the entry's phone — the physical, cannot-mistake-it
                        // way to tell which entry is which phone.
                        TextButton(
                            onClick = { viewModel.identifyDevice(device.deviceId) },
                            enabled = state.identifyBusyFor == null,
                        ) {
                            Text(
                                if (state.identifyBusyFor == device.deviceId) "Ringing…"
                                else "🔔 Ring",
                                color = Amber,
                            )
                        }
                        TextButton(onClick = {
                            // v1.19.14 (audit L4): same cloud-name fallback as the
                            // picker's pencil — local label, else the v1.19.13 cloud
                            // copy, else empty.
                            renameText = state.deviceLabels[device.deviceId]?.takeIf { it.isNotBlank() }
                                ?: device.ownerLabel?.takeIf { it.isNotBlank() }
                                ?: ""
                            infoTarget = null
                            renameTarget = device
                        }) { Text("Rename", color = Amber) }
                        TextButton(onClick = { infoTarget = null }) { Text("Close") }
                    }
                },
            )
        }

        // --- v1.19.0: remote ACCOUNT LINK confirmation ---
        linkTarget?.let { device ->
            AlertDialog(
                onDismissRequest = {
                    linkTarget = null
                    linkPassword = ""
                    viewModel.dismissLinkMessage()
                },
                title = { Text("Link '${device.deviceName}'?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Sends this phone's account to that phone, encrypted " +
                                "so ONLY that phone can read it. It signs in by " +
                                "itself — nothing appears on its screen, ever.\n\n" +
                                "Only link phones YOU own.\n\n" +
                                "Re-enter the account password to confirm:"
                        )
                        // v1.19.5: guard against linking a STALE duplicate row
                        // (a reinstall creates a fresh row with the same name —
                        // linking the dead old one waits forever). If this entry
                        // has not been heard from within the active window, say
                        // so BEFORE the owner burns a send on it.
                        if (!isDeviceActive(device)) {
                            Text(
                                "Heads-up: this entry was last heard from " +
                                    "${Extensions.relativeTime(device.lastSeen)} ago. If that " +
                                    "phone was recently reinstalled, Remove this entry — " +
                                    "the phone re-adds itself (open its app once) and you " +
                                    "can link the fresh entry instead.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Amber,
                            )
                        }
                        OutlinedTextField(
                            value = linkPassword,
                            onValueChange = { linkPassword = it },
                            label = { Text("Account password") },
                            singleLine = true,
                            visualTransformation = if (linkPasswordVisible)
                                androidx.compose.ui.text.input.VisualTransformation.None
                            else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        state.linkMessage?.let { msg ->
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.linkError) Error else Success,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { viewModel.linkAccount(device, linkPassword) },
                        enabled = !state.linkBusy && linkPassword.length >= 6,
                    ) {
                        Text(if (state.linkBusy) "Sending…" else "Send")
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        linkTarget = null
                        linkPassword = ""
                        viewModel.dismissLinkMessage()
                    }) { Text("Close") }
                },
            )
        }
    }
}

/** Honest presence: "Active now" inside one heartbeat window (with slack),
 *  "Seen X ago" beyond it. `lastSeen` is refreshed every ~15 min by the
 *  HeartbeatWorker, so this no longer rots into a permanent "Offline". */
private fun isDeviceActive(device: DeviceInfo): Boolean =
    System.currentTimeMillis() - device.lastSeen < Constants.DEVICE_ACTIVE_MS

private fun presenceLabel(device: DeviceInfo): String =
    if (isDeviceActive(device)) "Active now"
    else "Seen ${Extensions.relativeTime(device.lastSeen)} ago"

/**
 * v1.19.0: one honest line about the remote account-link state of a device,
 * shown in Manage devices. Null = nothing to say (owner's own full phone,
 * or an old doc that reports nothing).
 * v1.19.5: for an UNLINKED kid phone the line now also says whether the
 * phone is actually ASKING for the account (the worker stamps
 * devices.lastPollAt on every authenticated poll) — "asking" = the phone
 * is alive, its binding is current and the owner just needs to send the
 * link; "has not asked" = its app is not running, too old, or this row is
 * a stale duplicate from a previous install.
 */
private fun accountLinkLine(device: DeviceInfo): String? {
    if (device.appType != "kid") return null
    return when {
        device.accountLinked == true -> "Account: linked"
        device.linkPublicKey != null -> {
            val lp = device.lastPollAt
            val asking = when {
                lp == null -> " — phone has not asked yet (open its app once)"
                System.currentTimeMillis() - lp < 5 * 60_000L ->
                    " — phone is asking for the account NOW"
                else -> " — phone last asked ${Extensions.relativeTime(lp)} ago"
            }
            "Account: NOT linked$asking"
        }
        else -> "Account: NOT linked (that phone needs app v1.19.0+ first)"
    }
}

/**
 * v1.16.1: the OTHER phone's app version vs THIS phone's — equal = green
 * "up to date", older = amber "update that phone", newer = amber "update
 * YOUR phone" (the owner being the stale one), not reported = neutral note
 * (old build or heartbeat has not run yet — never a scare, always true).
 */
@Composable
private fun VersionLine(device: DeviceInfo) {
    val theirs = versionSemver(device.appVersion)
    val mine = versionSemver(Constants.APP_VERSION)
    val (text, color) = when {
        theirs == null ->
            "App version not reported yet (old build or first heartbeat pending) — update that phone" to
                MaterialTheme.colorScheme.onSurfaceVariant
        mine == null ->
            "App v${device.appVersion}" to MaterialTheme.colorScheme.onSurfaceVariant
        theirs == mine ->
            "App v${device.appVersion} — up to date ✓" to Success
        semverLess(theirs, mine) ->
            "App v${device.appVersion} — older than yours (v${Constants.APP_VERSION}); update that phone" to Amber
        else ->
            "App v${device.appVersion} — newer than yours (v${Constants.APP_VERSION}); update YOUR phone" to Amber
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

/** "1.16.0" -> (1,16,0); null when absent or unparseable. */
private fun versionSemver(v: String?): Triple<Int, Int, Int>? {
    val m = Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(v ?: return null) ?: return null
    val (a, b, c) = m.destructured
    return runCatching { Triple(a.toInt(), b.toInt(), c.toInt()) }.getOrNull()
}

/** Lexicographic (a<b) for version triples — Triple is NOT Comparable in
 *  Kotlin, so `a < b` does not compile; the explicit walk is the fix. */
private fun semverLess(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Boolean =
    a.first < b.first ||
        (a.first == b.first && (a.second < b.second ||
            (a.second == b.second && a.third < b.third)))

/**
 * v1.8.0 permission-health line for a device row. Reports ONLY what is off
 * (a fully-healthy phone gets a single quiet ✓). Null = the phone runs an
 * older app version that does not report yet — show nothing instead of a
 * scary warning the user cannot act on.
 */
private fun permHealthLabel(device: DeviceInfo): String? {
    val p = device.perm ?: return null
    val missing = buildList {
        if (p["notifications"] != true) add("Notifications")
        if (p["overlay"] != true) add("Display-over-apps")
        if (p["battery"] != true) add("Battery exemption")
        if (p["accessibility"] != true) add("Accessibility")
        if (p["usage"] != true) add("Usage access")
        if (p["exactAlarms"] != true) add("Exact alarms")
        if (p["deviceAdmin"] != true && device.appType == "kid") add("Device admin")
        // v1.9.0 monitoring grants — only meaningful on the protected phone,
        // and only flagged when that phone REPORTS them as off. A v1.8.0 phone
        // does not report these keys at all (null) — that must NOT read as
        // "revoked", it just does not have the feature yet.
        if (p["notifListener"] == false && device.appType == "kid") add("Notification access")
        if (p["callsSms"] == false && device.appType == "kid") add("Calls & SMS")
    }
    return when {
        missing.isEmpty() -> "✓ All permissions ON"
        else -> "⚠ Needs on that phone: ${missing.joinToString(", ")}"
    }
}

@Composable
private fun DeviceOptionLabel(
    device: DeviceInfo,
    labels: Map<String, String>,
    ownDeviceId: String = "",
) {
    val active = isDeviceActive(device)
    val marker = if (active) "🟢" else "🟡"
    val status = presenceLabel(device)
    // kid devices (sold phones) get a [protected] tag so the owner can tell
    // them apart from their own phone.
    val tag = if (device.appType == "kid") " [protected]" else ""
    Column {
        // v1.19.11: the owner's own label (fallback: the phone's model) —
        // the raw device id no longer appears anywhere in the picker.
        Text("$marker ${deviceDisplayName(device, labels)}$tag — $status")
        // v1.19.12: THE anchor for telling entries apart — the row carrying
        // this phone's own id says so outright; every other row is by
        // elimination another phone. No raw id needed, ever.
        if (ownDeviceId.isNotBlank() && device.deviceId == ownDeviceId) {
            Text(
                "📱 This phone — the one in your hand",
                style = MaterialTheme.typography.bodySmall,
                color = Amber,
            )
        }
        // v1.19.12: fresh entries (a just-linked or just-reinstalled phone
        // registers a NEW doc) get an instantly recognizable badge + their
        // first-seen age, so "which one is the new phone?" answers itself.
        if (device.createdAt > 0L &&
            System.currentTimeMillis() - device.createdAt < Constants.DEVICE_NEW_MS
        ) {
            Text(
                "🆕 New — added ${Extensions.relativeTime(device.createdAt)} ago",
                style = MaterialTheme.typography.bodySmall,
                color = Amber,
            )
        }
        // v1.16.1: app-version line — a stale build on the OTHER phone is
        // visible right in the picker (the 2026-10-19 WiFi relay=0 case was
        // exactly a stale kid app; nothing on screen could say so).
        VersionLine(device)
        permHealthLabel(device)?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (it.startsWith("✓")) Success else Error,
            )
        }
    }
}

/**
 * v1.19.11: what the UI calls a device everywhere (picker field, dropdown
 * rows, manage list, dialogs): the owner's own LOCAL label if set, then
 * the CLOUD owner-label (v1.19.13), otherwise the registered device name
 * (the phone's model). NEVER the raw deviceId — the full id lives only in
 * the device-info dialog where it can be copied.
 */
private fun deviceDisplayName(device: DeviceInfo, labels: Map<String, String>): String {
    // 1. The owner's LOCAL label — instant, and untouchable from the
    //    cloud: nothing anyone writes to Firestore can change what this
    //    screen shows once a local name exists.
    labels[device.deviceId]?.takeIf { it.isNotBlank() }?.let { return it }
    // 2. v1.19.13: the cloud copy of the owner's own name (set by the
    //    same Rename button, pushed to the device doc). Used when this
    //    phone has no local label — e.g. after the owner reinstalled the
    //    app. The owner set this value themselves, so it is trusted for
    //    display; local always outranks it above.
    device.ownerLabel?.takeIf { it.isNotBlank() }?.let { return it }
    // 3. The phone's registered model name (Build.MODEL at registration).
    return device.deviceName.takeIf { it.isNotBlank() } ?: "Device"
}

/** v1.19.11: one label/value row inside the device-info dialog. */
@Composable
private fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            "$label:  ",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun StatusLine(label: String, ok: Boolean?, warn: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            when {
                ok == true -> "✅"
                warn -> "⚠️" // v1.10.1: degraded shortcut — signals still work
                else -> "❌"
            },
            modifier = Modifier.width(24.dp),
        )
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun OutlinedButtonCompact(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * v1.22.3 (audit H11): async still-image decode. The snapshot / screenshot
 * / peek photos used remember{} decodes ON THE MAIN THREAD — 100-300 ms of
 * jank per photo (the live frame paths had already moved to
 * produceState + Dispatchers.Default in v1.6.0). Same pattern here,
 * shared by every still-image site: decode off the main thread, keep the
 * last bitmap until the new one is ready (no flash of empty card), and
 * auto-cancel a stale decode when the payload changes.
 */
@Composable
private fun decodedStillBitmap(base64: String?): android.graphics.Bitmap? {
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, base64) {
        if (base64 != null) {
            value = withContext(Dispatchers.Default) { decodeBase64Bitmap(base64) }
        }
    }
    return bitmap
}

private fun decodeBase64Bitmap(base64: String?): android.graphics.Bitmap? {
    if (base64 == null) return null
    return runCatching {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

/** "134 min" -> "2 h 14 min" for the APP USAGE total. */
private fun formatMinutes(totalMinutes: Long): String =
    if (totalMinutes >= 60) "${totalMinutes / 60} h ${totalMinutes % 60} min"
    else "$totalMinutes min"


/** v1.12.0 FILE MANAGER: human-readable byte size. */
private fun formatFileSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
    bytes >= 1L shl 20 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1e6)
    bytes >= 1L shl 10 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1e3)
    bytes >= 1 -> "$bytes B"
    else -> "—"
}


@Composable
private fun TypeRow(
    label: String,
    type: SignalType,
    selected: SignalType,
    onSelect: (SignalType) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected == type, onClick = { onSelect(type) })
        Text(label, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * v1.10.0 — pinned "last command" status bar (the answer to "signal pathale
 * bojha jay na ki hosse"). Always visible at the bottom of the Sender screen
 * on EVERY tab, colored by state:
 *
 *   ⏳ amber + live elapsed timer — the command is travelling / the other
 *      phone is working on it. After 60 s an honest "may be offline" hint
 *      appears so a dead phone does not look like an endless wait.
 *   ✅ green — done (delivered / received / stopped / locked ...).
 *   ❌ red  — failed / expired.
 *
 * The waiting/done classification is derived from the existing state flags
 * plus the result text's own words ("waiting…", "starting…", "asking…") —
 * zero new ViewModel logic, so nothing on the signal path could break. A
 * mis-classified edge case at worst shows the wrong color for one message.
 */
@Composable
private fun LastCommandBar(state: SenderUiState) {
    val t = state.resultText
    val waitingWords = listOf(
        "waiting", "requesting", "streaming", "waking", "asking",
        "starting", "connecting", "on its way", "delivered...",
    )
    val isWaiting = !state.isError && (
        state.sending || state.isRecordingAudio || state.isTakingSnapshot ||
            state.isTakingScreenshot || state.isRequestingUsage ||
            state.isRequestingCalls || state.isRequestingNotif || state.isSendingLock ||
            waitingWords.any { t.contains(it, ignoreCase = true) }
    )

    // Elapsed-seconds ticker: restarts whenever the text moves to a new
    // phase (sent -> delivered -> received), ticks only while waiting.
    var elapsed by remember(t) { mutableStateOf(0) }
    LaunchedEffect(t, isWaiting) {
        if (isWaiting) {
            while (true) {
                delay(1_000L)
                elapsed += 1
            }
        }
    }

    val bg = when {
        state.isError -> Error.copy(alpha = 0.18f)
        isWaiting -> Amber.copy(alpha = 0.18f)
        else -> Success.copy(alpha = 0.18f)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = bg),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 14.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        state.isError -> "❌"
                        isWaiting -> "⏳"
                        else -> "✅"
                    },
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    t,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            if (isWaiting) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    buildString {
                        append("⏱ ${elapsed}s")
                        if (elapsed >= 60) {
                            append(" — the other phone may be offline or out of network; if so it still picks this up on its own (within ~15 min)")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Amber,
                )
            }
        }
    }
}
