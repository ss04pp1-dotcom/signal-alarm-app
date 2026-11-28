package com.signal.receiver.ui.sender

import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import com.signal.receiver.util.AmbientAudio
import com.signal.receiver.util.safeStartActivity

// =============================================================================
// v1.22.20 SMOOTH VIDEO / WHOSE NETWORK — the "kar network kharap"
// helpers. Two 5-second reports meet here: the KID's uplink capacity
// (RtUiState.netKidLevel, from its netinfo texts — CAPACITY-based: its
// own bandwidth estimate + RTT) and THIS phone's arrival quality
// (netOwnLevel — EXPERIENCE-based: inbound loss / freezes / decode
// fps). The honest attribution rule mirrors how the halves are
// classified on the wire:
//   * loss/freeze ON ARRIVAL  -> evidence against THIS phone (packets
//     die before they get here);
//   * clean arrival + a weak kid uplink -> the CAMERA phone (its link
//     is the throttle — the picture goes soft but stays in motion,
//     which is exactly the v1.22.20 encoder contract);
//   * a kid that never reports (pre-v1.22.20 app) is never guessed at.
// =============================================================================

/** "up=310|bw=350|rtt=210|fps=15|816x612" ->
 *  "up 310 kbps · bw 350 kbps · rtt 210 ms · 15 fps · 816x612". */
private fun netPretty(detail: String): String =
    detail.split('|').mapNotNull { part ->
        when {
            part.isBlank() -> null
            !part.contains('=') -> part
            else -> {
                val k = part.substringBefore('=')
                val v = part.substringAfter('=')
                when (k) {
                    "up", "in", "bw" -> "$k $v kbps"
                    "rtt" -> "rtt $v ms"
                    "loss", "drop" -> "$k $v%"
                    "fps" -> "$v fps"
                    "frz" -> "$v freezes"
                    "via" -> if (v == "relay") "via TURN relay" else "direct P2P"
                    else -> "$k $v"
                }
            }
        }
    }.joinToString(" · ")

/** The on-video badge when either side is weak/bad; null = all clear
 *  (no badge for a GOOD link — the video itself is the good news). */
private data class NetBadge(val text: String, val severe: Boolean)

private fun netBadgeFor(kid: String, own: String): NetBadge? {
    val ownHit = own == "weak" || own == "bad"
    val kidHit = kid == "weak" || kid == "bad"
    if (!ownHit && !kidHit) return null
    val severe = own == "bad" || kid == "bad"
    val who = when {
        ownHit && kidHit -> "BOTH PHONES"
        ownHit -> "THIS PHONE"
        else -> "CAMERA PHONE"
    }
    return NetBadge(
        (if (severe) "⚠ VERY WEAK NET — " else "⚠ WEAK NET — ") + who,
        severe,
    )
}

/** Theme color for a net level (unknown / no report = neutral gray). */
private fun netLevelColor(level: String): Color = when (level) {
    "good" -> Success
    "weak" -> Amber
    "bad" -> Error
    else -> Color(0xFF9E9E9E)
}

// v1.22.21 PATH VERDICT colors — the DIRECT / TURN RELAY story is INFO
// (blue = the cloud is carrying the bytes), not an error: a relayed
// session is still a working session, it just spends the TURN quota.
/** Blue for the relay state (cloud in the path), green for direct. */
private val ViaRelayColor = Color(0xFF1565C0)
private val ViaDirectColor = Color(0xFF2E7D32)

/** v1.22.21: the connection-path line under the video — the user's
 *  "am I spending cloud quota right now?" answered in plain words.
 *  DIRECT: the two phones talk phone-to-phone, no cloud server, no
 *  TURN quota. RELAY: a cloud TURN server carries every video byte, so
 *  its quota / data is being spent for as long as the session runs
 *  (and a v1.22.21+ camera phone caps itself at 2 Mbps to spare it). */
private fun netViaLine(relay: Boolean): String = if (relay) {
    "Connection: TURN RELAY (cloud) — a cloud server is carrying the " +
        "video, so its quota/data is being spent while you watch"
} else {
    "Connection: DIRECT (phone-to-phone) — no cloud server, no TURN " +
        "quota used"
}

/** The camera phone's uplink line (kid side of the verdict). */
private fun netKidLine(level: String, detail: String): String =
    if (level.isBlank()) {
        "Camera phone's net: no report (old app?)"
    } else {
        "Camera phone's net: " + level.uppercase() +
            (if (detail.isBlank()) "" else " — ${netPretty(detail)}")
    }

/** This phone's arrival line (owner side of the verdict). */
private fun netOwnLine(level: String, detail: String): String =
    "Your net (receiving): " + level.uppercase() +
        (if (detail.isBlank()) "" else " — ${netPretty(detail)}")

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
    // v1.23.19 SECURITY POWERS: the SET PIN dialog fields, the WIPE dialog's
    // typed arming word, and both dialogs' visibility. The PIN fields live
    // here (not inside the dialog) so they survive recomposition while the
    // user types; they are cleared the moment a command leaves.
    var showSetPin by remember { mutableStateOf(false) }
    var setPinText by remember { mutableStateOf("") }
    var setPinRepeat by remember { mutableStateOf("") }
    var showWipe by remember { mutableStateOf(false) }
    var wipeWord by remember { mutableStateOf("") }
    // v1.19.11 DEVICE NAMES + INFO: the device being renamed / inspected.
    // Names are local-only (this phone's DataStore) — the picker shows the
    // name instead of the raw deviceId, and the full id lives in the info
    // dialog where it can be copied if ever needed.
    var renameTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    var renameText by remember { mutableStateOf("") }
    var infoTarget by remember { mutableStateOf<DeviceInfo?>(null) }
    // Custom audio-duration text field (local UI state; the chosen value
    // itself lives in the ViewModel so the record button + sender stay in sync).
    // Round 2 fix (senderui#3): rememberSaveable — plain remember wiped the
    // typed value on rotation while the ViewModel kept the parsed duration,
    // so the field and the record button could disagree after a turn.
    var customDurationText by rememberSaveable { mutableStateOf("") }

    // v1.10.0: the screen is split into three tabs so the ever-growing
    // feature set stays findable. 0 = ALERT (send signal + connection),
    // 1 = LIVE VIEW (cameras / mic / screen), 2 = MONITOR (lock, phone
    // status, reports, location). rememberSaveable: survives rotation.
    var selectedTab by rememberSaveable { mutableStateOf(0) }

    // v1.9.0: the device row the picker is currently aimed at — its battery /
    // network / breadcrumb data is what the status + history sections show.
    val selectedDevice = state.devices.find { it.deviceId == state.targetDeviceId }

    // v1.22.18 BIG VIEW (the "oto soto box" report): the live video card
    // fills only ~35-40% of a portrait screen (a 4:3 landscape stream in a
    // padded card). This overlay covers the WHOLE screen WhatsApp-call
    // style: tap the video to open, tap anywhere to close, diagnostics on a
    // dim strip at the bottom. The manifest has no orientation lock, so
    // rotating the phone while in BIG VIEW re-lays it out landscape — the
    // largest picture the phone can show of the same stream.
    // Round 2 fix (senderui#2): rememberSaveable — the comment above
    // PROMISES rotate-while-watching, but plain remember dropped the
    // overlay on every rotation and kicked the owner back to the small
    // card. The session's own auto-close effect still handles a track
    // that goes away.
    var bigView by rememberSaveable { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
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
                // Round 2 fix (senderui#1): rememberSaveable + ScrollState.Saver
                // — plain remember lost the scroll offset on rotation, so a
                // rotated file-list / monitor scroll jumped back to the top.
                // The selectedTab input keeps the per-tab reset behavior.
                .verticalScroll(
                    // Round 2 fix (compile): `stateSaver` expects the block to
                    // return a MutableState; ScrollState.Saver saves a plain
                    // ScrollState — the correct parameter is `saver`.
                    rememberSaveable(selectedTab, saver = ScrollState.Saver) {
                        ScrollState(0)
                    }
                )
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (selectedTab) {
                0 -> AlertTab(
                    viewModel = viewModel,
                    state = state,
                )
                1 -> LiveViewTab(
                    viewModel = viewModel,
                    state = state,
                    customDurationText = customDurationText,
                    onCustomDurationText = { customDurationText = it },
                    onOpenBigView = { bigView = true },
                )
                2 -> MonitorTab(
                    viewModel = viewModel,
                    state = state,
                    selectedDevice = selectedDevice,
                    onRequestLockConfirm = { showLockConfirm = true },
                    onRequestSetPin = {
                        setPinText = ""
                        setPinRepeat = ""
                        showSetPin = true
                    },
                    onRequestWipe = {
                        wipeWord = ""
                        showWipe = true
                    },
                )
            } // ---- end of when (selectedTab) ----
        } // ---- end of scrollable tab content ----

        // v1.22.5 (audit H10 part 2): shared prefill for BOTH rename entry
        // points (the manage-list pencil + the device-info Rename button).
        // v1.19.14 (audit L4): local label first, else the cloud copy
        // (v1.19.13), else empty — a named device never looks unnamed.
        fun requestRename(device: DeviceInfo) {
            renameText = state.deviceLabels[device.deviceId]?.takeIf { it.isNotBlank() }
                ?: device.ownerLabel?.takeIf { it.isNotBlank() }
                ?: ""
            renameTarget = device
        }

        // --- LOCK confirmation dialog (global: can be triggered only from the
        //     MONITOR tab, but lives outside the branches so it stays put).
        //     v1.22.5: the six device/command dialogs moved to
        //     SenderDialogs.kt (audit H10 god-file split); THIS screen keeps
        //     owning the state and threads change-callbacks down. ---
        LockConfirmDialog(
            visible = showLockConfirm,
            onConfirm = {
                showLockConfirm = false
                viewModel.lockNow()
            },
            onDismiss = { showLockConfirm = false },
        )

        // --- v1.23.19 SECURITY POWERS dialogs (same global pattern as the
        //     LOCK one: state lives here, the dialogs are pure). ---
        SetPinDialog(
            visible = showSetPin,
            pin = setPinText,
            pinRepeat = setPinRepeat,
            busy = state.isSendingPin,
            onPinChange = { setPinText = it },
            onPinRepeatChange = { setPinRepeat = it },
            onSend = {
                val pinToSend = setPinText
                setPinText = ""
                setPinRepeat = ""
                showSetPin = false
                viewModel.setUnlockPin(pinToSend)
            },
            onDismiss = { showSetPin = false },
        )
        WipeConfirmDialog(
            visible = showWipe,
            deviceLabel = selectedDevice
                ?.let { deviceDisplayName(it, state.deviceLabels) } ?: "that phone",
            wipeWord = wipeWord,
            busy = state.isWiping,
            onWipeWordChange = { wipeWord = it },
            onSend = {
                wipeWord = ""
                showWipe = false
                viewModel.wipeNow()
            },
            onDismiss = { showWipe = false },
        )

        // --- v1.10.0 PINNED STATUS BAR: what the last command is doing RIGHT NOW ---
        // The old result text lived in a small card at the very top of one
        // giant scroll — after tapping a button far below it the owner could
        // not tell what was happening ("signal sent, waiting..."). This bar
        // is pinned above the bottom edge, visible on EVERY tab, and shows a
        // colored state + a live elapsed timer while the other phone works.
        if (state.resultText.isNotBlank()) {
            LastCommandBar(state, onDismiss = { viewModel.clearResultText() })
        }
        // --- Manage devices dialog (remove old / uninstalled phones) ---
        if (showManage) {
            ManageDevicesDialog(
                state = state,
                onDismiss = { showManage = false },
                onRenameRequest = { requestRename(it) },
                onInfoRequest = { infoTarget = it },
                onLinkRequest = {
                    linkPassword = ""
                    linkTarget = it
                },
                onRemoveRequest = { deleteTarget = it },
                onRemoveStale = { viewModel.deleteStaleDevices() },
            )
        }

        // --- Delete confirmation ---
        deleteTarget?.let { device ->
            DeleteDeviceDialog(
                device = device,
                labels = state.deviceLabels,
                onConfirm = {
                    viewModel.deleteDevice(device.deviceId)
                    deleteTarget = null
                },
                onDismiss = { deleteTarget = null },
            )
        }

        // --- v1.19.11 RENAME dialog: owner-chosen display name, local-only ---
        renameTarget?.let { device ->
            RenameDeviceDialog(
                device = device,
                name = renameText,
                onNameChange = { renameText = it },
                onSave = {
                    viewModel.setDeviceLabel(device.deviceId, renameText)
                    renameTarget = null
                },
                onDismiss = { renameTarget = null },
            )
        }

        // --- v1.19.11 DEVICE INFO dialog: everything about the phone in one
        // place — the ONLY place the full device id is shown (with COPY) ---
        infoTarget?.let { device ->
            DeviceInfoDialog(
                device = device,
                state = state,
                onIdentify = { viewModel.identifyDevice(it) },
                onRenameRequest = { requestRename(it) },
                onDismiss = { infoTarget = null },
            )
        }

        // --- v1.19.0: remote ACCOUNT LINK confirmation ---
        linkTarget?.let { device ->
            AccountLinkDialog(
                device = device,
                password = linkPassword,
                passwordVisible = linkPasswordVisible,
                onPasswordChange = { linkPassword = it },
                state = state,
                onSend = {
                    // v1.23.77 (deep-audit D-7): capture-then-clear, the
                    // SetPinDialog discipline — the account password must not
                    // sit filled in the field for the whole multi-minute link
                    // watch (the dialog stays open on purpose: it is the
                    // surface that shows the watch's linkMessage updates).
                    val pwToSend = linkPassword
                    linkPassword = ""
                    viewModel.linkAccount(device, pwToSend)
                },
                onDismiss = {
                    linkTarget = null
                    linkPassword = ""
                    viewModel.dismissLinkMessage()
                },
            )
        }
    }

        // ------------- v1.22.18 BIG VIEW: fullscreen live-video overlay -------------
        // Sibling of the whole app Column (child of the root Box) — it covers
        // the header, tabs AND the bottom bar while open. The SAME track gets
        // a second sink here (WebRTC tracks allow several sinks; the decode
        // is shared, only the GPU blit is doubled) so the proven card
        // renderer's attach logic is never touched.
        if (bigView) {
            val track = state.rt.videoTrack
            val eglCtx = viewModel.rtEglContext
            // Auto-close when the session/video goes away. Never assign
            // state during composition — the side effect lives here.
            LaunchedEffect(track, eglCtx) {
                if (track == null || eglCtx == null) bigView = false
            }
            if (track != null && eglCtx != null) {
                // v1.23.90: NEVER mirror — the owner is a REMOTE viewer, not
                // the selfie subject. The kid's Camera2Capturer sends raw
                // un-mirrored frames for BOTH lenses (WebRTC never mirrors
                // on the wire), so the old front-lens selfie mirror flipped
                // the whole scene left-right ("dan ke bam dekhay bam ke dan").
                // Full history: LiveViewMirrorPolicy.
                val mirror = LiveViewMirrorPolicy.mirrorFor(state.rt.cameraSide)
                val bigRenderer = remember { mutableStateOf<SurfaceViewRenderer?>(null) }
                // v1.23.57 (full audit S-5): the track this fullscreen
                // renderer is currently sunk to — the small card's
                // relay-retry swap handling, ported. A mid-session engine
                // rebuild swaps the VideoTrack object; the old shape only
                // ever added the sink in the one-shot factory and RELEASED
                // the renderer on the DisposableEffect(track) restart, so
                // fullscreen went permanently black until re-entered.
                val bigSinkTrack = remember { mutableStateOf<VideoTrack?>(null) }
                DisposableEffect(Unit) {
                    onDispose {
                        // The overlay left composition (closed, or the
                        // session/video went away): detach + release our own
                        // renderer only. Deliberately NOT keyed on `track` —
                        // a track SWAP must re-sink, not release (see the
                        // update block below).
                        bigRenderer.value?.let { r ->
                            bigSinkTrack.value?.let { t ->
                                runCatching { t.removeSink(r) }
                            }
                            runCatching { r.release() }
                        }
                        bigRenderer.value = null
                        bigSinkTrack.value = null
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                        .clickable { bigView = false },
                ) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceViewRenderer(ctx).apply {
                                runCatching {
                                    init(eglCtx, null)
                                    setMirror(mirror)
                                    setEnableHardwareScaler(true)
                                    // FIT inside the fullscreen box: the whole
                                    // frame always visible, never cropped —
                                    // in portrait it letterboxes, rotated
                                    // landscape it nearly fills the screen.
                                    setScalingType(
                                        org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FIT
                                    )
                                }
                                runCatching { track.addSink(this) }
                                bigRenderer.value = this
                                bigSinkTrack.value = track
                            }
                        },
                        update = { renderer ->
                            // v1.23.57 (full audit S-5): re-sink on a track
                            // swap (relay-retry rebuild) — the small card's
                            // proven shape.
                            if (bigSinkTrack.value !== track) {
                                bigSinkTrack.value?.let { old ->
                                    runCatching { old.removeSink(renderer) }
                                }
                                runCatching { track.addSink(renderer) }
                                bigSinkTrack.value = track
                            }
                            runCatching { renderer.setMirror(mirror) }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    // v1.22.19 CROP BADGE in fullscreen too — the verdict
                    // must be visible wherever the video is watched (the
                    // field report compared this fullscreen view with the
                    // small card and misread the wide-off crop as a size
                    // bug). Hidden until a v1.22.19+ kid reports (null).
                    val fovNow = state.rt.fovFull
                    if (state.rt.phase == "live" && fovNow != null) {
                        Text(
                            if (fovNow == true) "FULL AREA ✓" else "⚠ CROPPED VIEW",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(10.dp)
                                .background(
                                    if (fovNow == true) Color(0xFF2E7D32)
                                    else MaterialTheme.colorScheme.error,
                                    RoundedCornerShape(6.dp),
                                )
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    // v1.22.20: the whose-network badge in fullscreen too —
                    // the verdict must be visible wherever the video is
                    // watched, same as the crop badge above. v1.22.21: the
                    // TopStart badges stack in a Column with the new PATH
                    // badge (DIRECT / TURN RELAY) under it.
                    val netB = netBadgeFor(
                        state.rt.netKidLevel, state.rt.netOwnLevel
                    )
                    if (state.rt.phase == "live" &&
                        (netB != null || state.rt.netViaRelay != null)
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(10.dp),
                            verticalArrangement =
                                Arrangement.spacedBy(4.dp),
                        ) {
                            if (netB != null) {
                                Text(
                                    netB.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier
                                        .background(
                                            if (netB.severe) Error else Amber,
                                            RoundedCornerShape(6.dp),
                                        )
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                            // v1.22.21 PATH BADGE in fullscreen too — the
                            // quota story must be visible wherever the
                            // video is watched (mirror of the crop badge).
                            state.rt.netViaRelay?.let { relay ->
                                Text(
                                    if (relay) "☁ TURN RELAY"
                                    else "DIRECT P2P ✓",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier
                                        .background(
                                            if (relay) ViaRelayColor
                                            else ViaDirectColor,
                                            RoundedCornerShape(6.dp),
                                        )
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    }
                    // v1.22.22 PURE FULLSCREEN: the bottom diagnostics strip
                    // is GONE from BIG VIEW (the field report — the black
                    // shadow block was eating the bottom of the picture).
                    // The video now runs edge to edge; the only overlays
                    // left are the small top-corner badges (crop verdict /
                    // whose-net / DIRECT-vs-TURN). Tapping anywhere still
                    // exits, and the full numbers stay under the SMALL card
                    // video for anyone who wants them.
                    // v1.23.56 LOCAL MUTE CHIP: the ONE extra control the
                    // owner asked for — silence this phone while watching
                    // fullscreen ("shudhu dekhbo"). Only on the video-call
                    // session (the sole sound-carrying kind that reaches
                    // BIG VIEW — CAMERA/BACK camera send no audio track).
                    // Its own click is consumed here, so it never triggers
                    // the tap-anywhere-to-exit around it.
                    if (state.rt.kind == RealtimeService.KIND_CAM_AUDIO) {
                        Text(
                            if (state.rt.muted) "SOUND MUTED" else "SOUND ON",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(14.dp)
                                .background(
                                    if (state.rt.muted) Error else Color(0xFF2E7D32),
                                    RoundedCornerShape(18.dp),
                                )
                                .clickable { viewModel.setRtAudioMuted(!state.rt.muted) }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

// =============================================================================
// v1.23.33 (audit M-18): the three tab bodies, extracted verbatim from the
// when(selectedTab) dispatch into same-file private composables. The 3,120-
// line composable-body god-block made diff review and recomposition-scope
// reasoning impossible; each tab now owns its scope (H-17/H-18's hot paths
// were already off these bodies — this is pure structure). Dialog state
// stays hoisted in SenderScreen (the dialogs render at screen level, the
// tab buttons only REQUEST them through the callbacks); the bodies are
// byte-identical apart from the 7 write-sites that became callback calls.
// =============================================================================

@Composable
private fun AlertTab(
    viewModel: SenderViewModel,
    state: SenderUiState,
) {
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
                // v1.23.61 (audit idea 2): the receiver's CLOUD-CHANNEL line —
                // its own bridge telemetry (btel), reported by the heartbeat.
                // "Alive" above can be a phone living on the HTTPS rescue lane
                // (the bridge keeps lastSeen fresh); this line says so before
                // the owner burns a LIVE attempt on a degraded channel.
                c.channelNote?.let { note ->
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (c.channelDegraded == true) Amber else Success,
                    )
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
        onClick = { viewModel.stopRemoteAlarm() },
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
}

@Composable
private fun LiveViewTab(
    viewModel: SenderViewModel,
    state: SenderUiState,
    customDurationText: String,
    onCustomDurationText: (String) -> Unit,
    onOpenBigView: () -> Unit,
) {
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
                // v1.23.88 (the "sobi onek soto jaygay preview hosse" round):
                // the v1.23.87 full-screen zoom viewer existed but had NO
                // visible affordance — the owner saw small card previews and
                // had no way to know a tap opens the HD detail. The video
                // card has carried this exact hint since v1.22.18; the photo
                // card now does too.
                // v1.23.96: the hint now names the 1:1 button — the field
                // report "standard ar HD photo ekdom same lage" was the
                // fit-to-screen viewer hiding the difference (see
                // ZoomablePhotoImage).
                Text(
                    "Tap any photo for FULL-SCREEN — pinch to zoom, or press 1:1 " +
                        "to see every pixel of the HD copy. The pill under the photo " +
                        "tells you which copy it is (green = HD).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Amber,
                )
                Spacer(modifier = Modifier.height(8.dp))

                if (state.frontImageBase64 != null) {
                    Text("Front Camera:")
                    // v1.23.87 (the "high resolution er photo eto soto
                    // kno" round): the honest size line under every photo —
                    // the owner SEES whether this lens holds the 1600 px
                    // standard copy or the landed HD copy, per lens, instead
                    // of guessing which one "the high resolution photo" is.
                    state.frontPhotoMeta?.let { m ->
                        Text(
                            m.line(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (m.isHd) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val bitmap = decodedStillBitmap(state.frontImageBase64)
                    ZoomablePhotoImage(
                        cardBitmap = bitmap,
                        base64 = state.frontImageBase64,
                        contentDescription = "Front Camera",
                        meta = state.frontPhotoMeta,
                    )
                }

                if (state.backImageBase64 != null) {
                    Text("Back Camera:")
                    state.backPhotoMeta?.let { m ->
                        Text(
                            m.line(),
                            style = MaterialTheme.typography.bodySmall,
                            color = if (m.isHd) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // v1.22.3 (audit H11): async decode — see
                    // [decodedStillBitmap].
                    val bitmap = decodedStillBitmap(state.backImageBase64)
                    ZoomablePhotoImage(
                        cardBitmap = bitmap,
                        base64 = state.backImageBase64,
                        contentDescription = "Back Camera",
                        meta = state.backPhotoMeta,
                    )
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
                            onCustomDurationText("")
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
                    val parsed = digits.toIntOrNull()
                    onCustomDurationText(digits)
                    // The ViewModel clamps to 5..300 — the record button
                    // label always shows what will actually be recorded.
                    parsed?.let { viewModel.setAudioDurationSec(it) }
                    // v1.23.77 (deep-audit D-8): take(3) still admits "999",
                    // but the ViewModel clamps at
                    // AmbientAudio.AUDIO_DURATION_MAX_SEC (300) — the field
                    // kept showing 999 while the button recorded 300. Rewrite
                    // the field to the clamped ceiling so display and
                    // recording agree (presets untouched).
                    if (parsed != null && parsed > AmbientAudio.AUDIO_DURATION_MAX_SEC) {
                        onCustomDurationText(
                            AmbientAudio.AUDIO_DURATION_MAX_SEC.toString()
                        )
                    }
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
        // v1.23.32 (audit H-12): the prepareAsync window. A PAUSE tap
        // landing between prepareAsync() and OnPreparedListener used to
        // call pause() in the Preparing state -> IllegalStateException
        // crash; the flags below make that window inert instead of
        // fatal (pause is recorded, the listener obeys it and simply
        // never starts).
        var isPreparing by remember { mutableStateOf(false) }
        var pauseDuringPrepare by remember { mutableStateOf(false) }
        // v1.23.33 (audit L-24): the Prepared-state latch — a real RESUME
        // is now start() on the already-prepared player; the old code
        // re-decoded the whole payload and re-prepared on every PLAY
        // after a PAUSE (restart from 0:00).
        var preparedFile by remember { mutableStateOf<File?>(null) }
        // v1.23.33 (audit L-20): playback failures show ON the card —
        // they used to go to logcat only (printStackTrace).
        var playError by remember { mutableStateOf<String?>(null) }
        val mediaPlayer = remember { MediaPlayer() }
        val playScope = rememberCoroutineScope()

        DisposableEffect(Unit) {
            onDispose {
                // v1.22.14: runCatching — stop() throws when the player
                // sits in a state that cannot be stopped (idle/error).
                runCatching { if (mediaPlayer.isPlaying) mediaPlayer.stop() }
                runCatching { mediaPlayer.release() }
                // v1.22.14 PRIVACY: the temp playback file was only
                // deleted on natural completion — leaving the screen
                // mid-playback (or after a decode error) kept the whole
                // recording in cacheDir forever, breaking the
                // "nothing of the recording stays on this phone"
                // promise. Wipe it on every dispose.
                runCatching { File(context.cacheDir, "temp_playback.3gp").delete() }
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
                        if (isPlaying || isPreparing) {
                            if (isPreparing) {
                                // pause() is ILLEGAL in the Preparing
                                // state — record the intent; the
                                // OnPreparedListener below obeys it and
                                // stays silent in Prepared state.
                                pauseDuringPrepare = true
                            } else {
                                runCatching { mediaPlayer.pause() }
                            }
                            isPlaying = false
                        } else if (preparedFile != null) {
                            // v1.23.33 (audit L-24): TRUE resume — the
                            // player is still Prepared from the pause;
                            // no decode, no reset, no restart at 0:00.
                            runCatching { mediaPlayer.start() }
                            isPlaying = true
                        } else {
                            // v1.23.33 (audit M-14): the multi-MB Base64
                            // decode + temp-file write ran ON THE MAIN
                            // THREAD inside this click handler (only the
                            // prepare had been moved in v1.22.14). It is
                            // a Dispatchers.IO job now; the button keeps
                            // working during the write so the H-12
                            // pause-during-prepare window stays intact.
                            playError = null
                            isPreparing = true
                            playScope.launch(Dispatchers.IO) {
                                val tempFile = File(context.cacheDir, "temp_playback.3gp")
                                try {
                                    val bytes = Base64.decode(state.audioBase64, Base64.DEFAULT)
                                    tempFile.writeBytes(bytes)
                                } catch (e: Exception) {
                                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                                        isPlaying = false
                                        isPreparing = false
                                        playError = "Could not decode the recording: ${e.message}"
                                    }
                                    return@launch
                                }
                                kotlinx.coroutines.withContext(Dispatchers.Main) {
                                    try {
                                        mediaPlayer.reset()
                                        mediaPlayer.setDataSource(tempFile.absolutePath)
                                        // v1.22.14: prepareAsync — prepare() on the
                                        // main thread janked/ANR'd on longer
                                        // recordings; the async prepare starts
                                        // playback from OnPreparedListener instead.
                                        mediaPlayer.setOnPreparedListener { mp ->
                                            isPreparing = false
                                            if (pauseDuringPrepare) {
                                                // The owner tapped PAUSE inside
                                                // the prepare window — do not
                                                // start. Stay in Prepared state;
                                                // the next PLAY resumes cleanly.
                                                pauseDuringPrepare = false
                                            } else {
                                                mp.start()
                                                preparedFile = tempFile
                                            }
                                        }
                                        mediaPlayer.setOnErrorListener { mp, _, what ->
                                            isPlaying = false
                                            isPreparing = false
                                            preparedFile = null
                                            playError = "Playback failed ($what) — the recording is kept, try again."
                                            // PRIVACY: a failed playback must not
                                            // leave the temp file behind either.
                                            runCatching { tempFile.delete() }
                                            runCatching { mp.reset() }
                                            true
                                        }
                                        mediaPlayer.prepareAsync()
                                        isPlaying = true

                                        mediaPlayer.setOnCompletionListener {
                                            isPlaying = false
                                            // Completed: the next PLAY is a
                                            // fresh prepare from the start.
                                            preparedFile = null
                                            // PRIVACY: nothing of the recording may
                                            // stay on this phone — wipe the temp
                                            // playback file as soon as it ends.
                                            tempFile.delete()
                                        }
                                    } catch (e: Exception) {
                                        // v1.23.33 (audit L-20): the failure is
                                        // on the card, not just logcat.
                                        isPlaying = false
                                        isPreparing = false
                                        playError = "Could not play: ${e.message}"
                                    }
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Success),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (isPlaying) "PAUSE" else "PLAY RECORDING", color = Color.Black)
                }
                playError?.let {
                    Text(
                        it,
                        color = Color(0xFFFF6B6B),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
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
                "Audio runs up to 30 min, video ~4.5 min and screen ~5 min, " +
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
                            // v1.23.57 (full audit S-7): assign only GOOD
                            // decodes — one corrupt/truncated JPEG used to
                            // blank the picture until the next frame landed
                            // (the RT twin below has kept the last good
                            // frame since v1.23.x; this is the same guard).
                            val decoded = withContext(Dispatchers.Default) {
                                val bytes = liveFrame.bytes
                                if (bytes != null && bytes.isNotEmpty()) {
                                    runCatching {
                                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                    }.getOrNull()
                                } else null
                            }
                            if (decoded != null) value = decoded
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
                    // v1.23.32 (audit H-17): the chunk counter rides its
                    // own flow — reading it here no longer recomposes the
                    // whole screen on every played chunk.
                    val liveAudioChunks by viewModel.liveAudioChunks.collectAsState()
                    Text("LIVE AUDIO - listening...", color = Amber, fontWeight = FontWeight.SemiBold)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        if (liveAudioChunks > 0)
                            "Playing live sound ($liveAudioChunks chunks played)"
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
                            "Playing on the MAIN SPEAKER — at YOUR OWN volume level (the app no longer raises it). The volume keys work live during the stream."
                        else "Playing on the EARPIECE — private listening. The volume keys work live during the stream.",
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
                        // v1.23.79: the honest bound — the wake budget grew
                        // with RT_CHECK_TIMEOUT_MS (45 s -> 60 s) so slow
                        // wake-ups get their full chance; the text must
                        // never promise less than the code waits.
                        "Waking the other phone and testing a direct link " +
                            "(up to 60 s)…",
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
                // v1.23.55: CAMERA (RT) and BACK CAM (RT) are GONE — the
                // owner's rule was "realtime e hudai eto feature er dorkar
                // nai" (too many redundant realtime buttons). The VIDEO
                // CALL button still carries the front camera, and its FLIP
                // CAMERA control reaches the back lens mid-call, so no
                // camera capability was lost — only the two redundant
                // entry points.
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
                        onClick = { viewModel.rtStart(RealtimeService.KIND_AUDIO) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Text("AUDIO (RT)", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium)
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                // v1.23.56: the v1.23.55 "MUTE PHONE" button that stood here
                // is GONE — it was a misread of the owner's ask. What the
                // owner asked for ("realtim video chola kalin jodi chai kono
                // shobdo dhunbo na shudhu dekhbo — tokhon jeno mute hoy") is
                // a LOCAL playback mute DURING the live session: the video
                // keeps playing, only THIS phone's speaker goes silent. That
                // toggle now lives INSIDE the active session below (and in
                // FULLSCREEN) where it is actually usable. The kid-side
                // mute_toggle handler stays for wire compat; the owner UI
                // for it is retired ("realtime e hudai eto feature er
                // dorkar nai" — fewer buttons, the right ones).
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
                            // v1.9.0 un-mirrored the back lens only; v1.20.0
                            // made the mirror follow the live lens — but kept
                            // the SELFIE mirror for front, flipping the
                            // owner's view left-right (field report
                            // 2026-11-21: "dan ke bam dekhay bam ke dan").
                            // v1.23.90: the mirror is GONE — the owner is a
                            // REMOTE viewer and the kid's Camera2Capturer
                            // sends raw un-mirrored frames for BOTH lenses
                            // (WebRTC never mirrors on the wire). The true
                            // photo-like frame — the same orientation as the
                            // HD photos — is what both lenses now show.
                            // Full history: LiveViewMirrorPolicy.
                            val mirror = LiveViewMirrorPolicy.mirrorFor(state.rt.cameraSide)
                            // v1.22.19 CROP BADGE: the kid's ";fov=" verdict
                            // rides ON the video itself — "FULL AREA ✓"
                            // (green) when the whole sensor is streaming,
                            // "⚠ CROPPED VIEW" (red) when the current mode
                            // is a suspected center crop. The field report
                            // compared FULLSCREEN (wide on) with the small
                            // card (wide off) and read the cut edges as a
                            // view-SIZE bug; with the badge the cropped
                            // state is visible at a glance in BOTH places.
                            // Hidden until a v1.22.19+ kid reports (null).
                            Box {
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
                                        // v1.23.90: mirror is always false —
                                        // re-asserted on every update so a
                                        // mid-session lens swap can never
                                        // resurrect the old selfie flip.
                                        runCatching { renderer.setMirror(mirror) }
                                    },
                                    // v1.21.10 "পুরো এড়িয়া": match the streamed
                                    // 4:3 aspect — zero crop, zero bars; on rare
                                    // 16:9-only kid sensors the FIT scaling above
                                    // letterboxes instead of cropping.
                                    // v1.22.18 BIG VIEW: tap the live video for
                                    // the fullscreen overlay (see the root Box).
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(4f / 3f)
                                        .clickable { onOpenBigView() },
                                )
                                val fovNow = state.rt.fovFull
                                if (state.rt.phase == "live" && fovNow != null) {
                                    Text(
                                        if (fovNow == true) "FULL AREA ✓" else "⚠ CROPPED VIEW",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .padding(8.dp)
                                            .background(
                                                if (fovNow == true) Color(0xFF2E7D32)
                                                else MaterialTheme.colorScheme.error,
                                                RoundedCornerShape(6.dp),
                                            )
                                            .padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                // v1.22.20 SMOOTH VIDEO: the whose-network
                                // badge — amber/red the moment either
                                // side's 5 s report goes weak/bad, naming
                                // the side (mirror of the crop badge).
                                // v1.22.21: the TopStart badges stack in a
                                // Column so the new PATH badge (DIRECT /
                                // TURN RELAY) sits right under it.
                                val netB = netBadgeFor(
                                    state.rt.netKidLevel, state.rt.netOwnLevel
                                )
                                if (state.rt.phase == "live" &&
                                    (netB != null || state.rt.netViaRelay != null)
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .align(Alignment.TopStart)
                                            .padding(8.dp),
                                        verticalArrangement =
                                            Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (netB != null) {
                                            Text(
                                                netB.text,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White,
                                                modifier = Modifier
                                                    .background(
                                                        if (netB.severe) Error else Amber,
                                                        RoundedCornerShape(6.dp),
                                                    )
                                                    .padding(
                                                        horizontal = 8.dp,
                                                        vertical = 3.dp,
                                                    ),
                                            )
                                        }
                                        // v1.22.21 PATH BADGE: the persistent
                                        // DIRECT / TURN RELAY verdict the
                                        // user asked for — visible from the
                                        // first 5 s report for the whole
                                        // session, blue when the cloud is
                                        // carrying the bytes (quota in use),
                                        // green when it is pure P2P.
                                        state.rt.netViaRelay?.let { relay ->
                                            Text(
                                                if (relay) "☁ TURN RELAY"
                                                else "DIRECT P2P ✓",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White,
                                                modifier = Modifier
                                                    .background(
                                                        if (relay) ViaRelayColor
                                                        else ViaDirectColor,
                                                        RoundedCornerShape(6.dp),
                                                    )
                                                    .padding(
                                                        horizontal = 8.dp,
                                                        vertical = 3.dp,
                                                    ),
                                            )
                                        }
                                    }
                                }
                            }
                            Text(
                                "Tap the video for FULLSCREEN — rotate the " +
                                    "phone sideways there for the biggest picture.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                            // v1.22.20 SMOOTH VIDEO / WHOSE NETWORK: the
                            // two live network lines — whose link is the
                            // bottleneck, with the numbers, refreshed
                            // every 5 s. The kid line is its uplink
                            // capacity (a soft-but-smooth picture is ITS
                            // report to make); the own line is THIS
                            // phone's arrival quality (loss/freeze on
                            // arrival names THIS phone).
                            if (state.rt.phase == "live") {
                                // v1.22.21 PATH LINE: the connection's ride
                                // in plain words — DIRECT = no cloud quota,
                                // TURN RELAY = the cloud quota is being
                                // spent while you watch (the badge's story
                                // spelled out with the numbers' line).
                                state.rt.netViaRelay?.let { relay ->
                                    Text(
                                        netViaLine(relay),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (relay) ViaRelayColor else Success,
                                    )
                                }
                                Text(
                                    netKidLine(
                                        state.rt.netKidLevel,
                                        state.rt.netKidText
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = netLevelColor(state.rt.netKidLevel),
                                )
                                if (state.rt.netOwnLevel.isNotBlank()) {
                                    Text(
                                        netOwnLine(
                                            state.rt.netOwnLevel,
                                            state.rt.netOwnText
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = netLevelColor(state.rt.netOwnLevel),
                                    )
                                }
                            }
                            // v1.22.15: the kid's REAL camera mode — capture
                            // size, native readout, wide state. One glance
                            // answers "is the crop the mode or the lens?"
                            // without needing the kid's logcat.
                            if (state.rt.cameraInfo.isNotBlank()) {
                                Text(
                                    "Camera mode: " + state.rt.cameraInfo,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // v1.22.18 HONEST FRAME METER: what the kid's
                            // camera REALLY delivers vs the requested mode —
                            // a silently cropping/scaling driver (the field
                            // back camera: asked 3000x3000@15, ships
                            // 816x612@7) is now visible on the screen.
                            if (state.rt.cameraActual.isNotBlank()) {
                                Text(
                                    "Camera really sends: " + state.rt.cameraActual,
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
                                        "each lens streams its own widest full-area view.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // v1.22.15 WIDE VIEW: toggle the kid's capture
                            // between the normal mode and the sensor's FULL
                            // readout (the snapshot's whole area). For phone
                            // cameras whose every listed "video" mode is a
                            // center crop, this is THE button that shows the
                            // room instead of a zoomed square.
                            if (state.rt.phase == "live" && (
                                state.rt.kind == RealtimeService.KIND_CAM_AUDIO ||
                                    state.rt.kind == RealtimeService.KIND_CAMERA ||
                                    state.rt.kind == RealtimeService.KIND_BACK_CAMERA
                                )
                            ) {
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { viewModel.rtToggleWideView() },
                                    enabled = !state.rt.widePending,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        when {
                                            state.rt.widePending -> "SWITCHING VIEW…"
                                            state.rt.wideOn ->
                                                "WIDE VIEW: ON ✓ full sensor — tap for normal"
                                            // v1.22.19: with the kid's ;fov=crop
                                            // verdict the OFF button names the
                                            // cut openly instead of implying a
                                            // healthy "normal" state.
                                            state.rt.fovFull == false ->
                                                "WIDE VIEW: OFF ⚠ CROPPED — tap for FULL area"
                                            else -> "WIDE VIEW: OFF — tap for widest"
                                        },
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                Text(
                                    "WIDEST = the camera's full sensor area (the same " +
                                        "view a snapshot takes). The small card and " +
                                        "FULLSCREEN always show the SAME area — only " +
                                        "this setting changes it. If the live picture " +
                                        "shows less than a snapshot does, turn this ON.",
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
                            "MAIN SPEAKER — at YOUR OWN volume level (the app no longer raises it); the volume keys work live. Switch to earpiece any time."
                        else "EARPIECE — private listening. The volume keys work live; switch back to the loud speaker any time.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // v1.23.56 LOCAL PLAYBACK MUTE — the owner's clarified
                    // ask, in the owner's words: "realtim video chola kalin
                    // jodi chai kono shobdo dhunbo na shudhu dekhbo tokhon
                    // jeno mute hoy" (while the realtime video plays, if I
                    // don't want to hear anything and just watch — it must
                    // mute then). One tap silences THIS phone; the video,
                    // the session and the other phone's sending are all
                    // untouched. The speaker/earpiece choice above survives
                    // an unmute; a NEW session always starts audible.
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { viewModel.setRtAudioMuted(!state.rt.muted) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (state.rt.muted)
                                "SOUND: MUTED — tap to hear again"
                            else "MUTE SOUND — watch without hearing",
                            fontWeight = FontWeight.Bold,
                            color = if (state.rt.muted) Error else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Text(
                        if (state.rt.muted)
                            "You are watching silently — the session is still " +
                                "running and the other phone keeps sending."
                        else
                            "Turns the sound OFF on THIS phone only — the video " +
                                "keeps playing and the session keeps running.",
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
}

@Composable
private fun MonitorTab(
    viewModel: SenderViewModel,
    state: SenderUiState,
    selectedDevice: DeviceInfo?,
    onRequestLockConfirm: () -> Unit,
    onRequestSetPin: () -> Unit,
    onRequestWipe: () -> Unit,
) {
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
            // v1.24.02 (the "deep sleep wake" round): the owner's remote WAKE
            // button — silent, no screen/sound on the kid phone. The status
            // text below the card carries the verdict ("AWAKE" / refused /
            // expired / no answer), same lane the lock button reports on.
            Button(
                onClick = { viewModel.wakeNow() },
                enabled = !state.sending && !state.isSendingWake && !state.isSendingLock,
                colors = ButtonDefaults.buttonColors(containerColor = Amber),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Text(
                    if (state.isSendingWake) "WAKING…" else "⚡ WAKE PHONE (silent)",
                    color = Color.Black, fontWeight = FontWeight.Bold,
                )
            }
            Text(
                "Wakes the other phone from deep sleep with NO sound and NO screen — " +
                    "its CPU stays up for 2 minutes so your next command lands on a live " +
                    "phone. When the status says AWAKE, send what you need right away.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onRequestLockConfirm,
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

    // --- v1.23.19 SECURITY POWERS: the same Find Hub powers the owner
    //     saw on Google's device-admin screen (wipe / new PIN / lock)
    //     plus two extras Find Hub does not offer: a system-wide camera
    //     block and wrong-PIN (watch-login) telemetry. Everything rides
    //     the device admin already active on that phone. ---
    Text("Security Powers", style = MaterialTheme.typography.titleMedium, color = Amber)
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {

            // ---- wrong-PIN watch (read from the device doc; the kid
            //      phone reports every failed unlock) ----
            selectedDevice?.let { d ->
                val fails = d.unlockFails ?: 0
                val streak = d.lastUnlockStreak ?: 0
                val lastAtText = formatUnlockTime(d.lastUnlockFailAt ?: 0L)
                when {
                    fails > 0 -> Text(
                        "⚠ Wrong-PIN tries on that phone: $fails" +
                            (if (lastAtText.isNotEmpty()) " — still locked (latest $lastAtText)" else " — still locked") +
                            ". Someone is guessing the PIN.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Amber,
                    )
                    streak > 0 -> Text(
                        "Last unlock on that phone took $streak wrong trie(s) first" +
                            (if (lastAtText.isNotEmpty()) " ($lastAtText)." else "."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    else -> Text(
                        "No wrong-PIN attempts reported by that phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            // ---- camera block toggle (the Find Hub extra) ----
            val camOn = selectedDevice?.camBlockedOn
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Camera on this phone:",
                        color = Color.White, fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            state.camBlockToggling -> "Sending the command…"
                            camOn == null -> "Working (never blocked)"
                            camOn -> "BLOCKED — every camera app there shows black"
                            else -> "Working normally"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (camOn == true) Error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = camOn == true,
                    onCheckedChange = { viewModel.toggleCameraBlock(state.targetDeviceId, it) },
                    enabled = !state.camBlockToggling && state.targetDeviceId.isNotBlank(),
                    colors = SwitchDefaults.colors(checkedTrackColor = Error),
                )
            }
            Text(
                "Blocks that phone's cameras system-wide (its camera apps stop " +
                    "working until you turn this off). Your OWN commands — photo, " +
                    "live video, realtime camera — still work: they quietly lift " +
                    "the block for the capture and restore it right after.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ---- new unlock PIN (Find Hub parity) ----
            Button(
                onClick = onRequestSetPin,
                enabled = !state.sending && !state.isSendingPin,
                colors = ButtonDefaults.buttonColors(containerColor = Amber),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text(
                    if (state.isSendingPin) "SETTING…" else "🔑 SET NEW UNLOCK PIN",
                    color = Color.Black, fontWeight = FontWeight.Bold,
                )
            }
            Text(
                "Sets that phone's screen-unlock PIN / password remotely (4-16 " +
                    "letters/digits) — but ONLY while it has NO lock set: Android 7+ " +
                    "forbids any app, even an active device admin, from REPLACING a " +
                    "PIN/pattern that already exists (if one is set you get an honest " +
                    "refusal naming exactly that). Lock, wipe and camera block are " +
                    "unaffected.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ---- factory reset (Find Hub parity, the irreversible one) ----
            Button(
                onClick = onRequestWipe,
                enabled = !state.sending && !state.isWiping,
                colors = ButtonDefaults.buttonColors(containerColor = Error),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text(
                    if (state.isWiping) "WIPING…" else "💥 FACTORY RESET (WIPE)",
                    color = Color.White, fontWeight = FontWeight.Bold,
                )
            }
            Text(
                "Erases EVERYTHING on that phone — including this app. No undo, " +
                    "no further reports. The confirmation asks you to type RESET.",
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

    // --- v1.23.0 AUTOMATIC CALL RECORDER: per-phone recordings vault ---
    Spacer(modifier = Modifier.height(16.dp))
    CallRecordingsSection(state = state, viewModel = viewModel)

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
                        "phone's Downloads (up to 64 MB on an up-to-date phone; 20 MB on an " +
                        "older app). " +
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

                // --- v1.23.4 SORT ROW: newest first by default -------
                // Owner request 2026-11-01: "files er sort-by: notungulo
                // prothome ashbe — erokom filter korar option rakho".
                // One tap re-sorts the ALREADY-received listing locally
                // (no new request to the kid phone). Directories always
                // stay as the first block so folders stay navigable.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "SORT:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                    FileSortMode.entries.forEach { mode ->
                        val selected = state.files.sortMode == mode
                        TextButton(
                            onClick = { viewModel.setFileSort(mode) },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                                horizontal = 8.dp, vertical = 0.dp,
                            ),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (selected) Amber.copy(alpha = 0.22f)
                                    else androidx.compose.ui.graphics.Color.Transparent
                                ),
                        ) {
                            Text(
                                mode.name,
                                color = if (selected) Amber
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }

                // --- Status line (requesting / error / counts) ---
                if (state.files.requesting) {
                    Text(state.files.statusText, color = Amber, style = MaterialTheme.typography.bodySmall)
                } else if (state.files.isError) {
                    Text(state.files.statusText, color = Error, style = MaterialTheme.typography.bodySmall)
                } else if (state.files.truncated) {
                    Text(
                        "Showing the newest ${state.files.entries.size} of ${state.files.total} " +
                            "entries (folders first) — open a subfolder to see more.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else if (state.files.total > 0) {
                    Text(
                        "${state.files.total} items — ${state.files.sortMode.label.lowercase()}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                // --- Entries (dirs first, then the selected sort) ---
                if (!state.files.requesting || state.files.entries.isNotEmpty()) {
                    var shownCount by remember(state.files.path) { mutableStateOf(100) }
                    // v1.23.32 (audit H-18): the old showAll flag composed
                    // EVERY entry at once — a 3000-file folder put 3000
                    // Rows on screen in one frame inside the screen-level
                    // verticalScroll (no windowing anywhere). Paging by
                    // 100 keeps a frame bounded while staying inside the
                    // single-scroll architecture; the full LazyColumn
                    // restructure stays the Phase-3 refactor.
                    val shown = state.files.entries.take(shownCount)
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
                    if (shownCount < state.files.entries.size) {
                        TextButton(
                            onClick = { shownCount += 100 },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "SHOW 100 MORE (${state.files.entries.size - shownCount} left)",
                                color = Amber,
                            )
                        }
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
    // Round 3 (senderui#41): the per-chunk byte counter comes from a dedicated
    // StateFlow — the monolithic UI state no longer changes per chunk, so the
    // 100+ file rows below are not recomposed on every progress tick.
    val dl = state.fileDownload
    val dlBytes by viewModel.fileDownloadBytes.collectAsState()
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
                            progress = { (dlBytes.toFloat() / dl.totalBytes).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        "${formatFileSize(dlBytes)}" +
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
                                // v1.22.13 (audit): sliderPos is ALREADY
                                // in milliseconds (valueRange 0..durationMs)
                                // — the old code multiplied by durationMs a
                                // SECOND time, so every scrub requested a
                                // frame at pos*duration (a 60 s video
                                // scrubbed halfway asked for ~500 HOURS in)
                                // and the kid could only answer with
                                // clamped/garbage frames. Feature was
                                // effectively broken since v1.17.0.
                                viewModel.scrubVideoPeek(sliderPos.toLong())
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
                            // v1.23.33 (audit L-21): Locale.US — bn_BD
                            // phones rendered Bengali digits here while
                            // the rest of the screen stayed Western.
                            "%.5f, %.5f".format(java.util.Locale.US, c.lat, c.lng),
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
                        ctx.safeStartActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri))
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
                    // v1.23.89 (the "map er location er kono name dekha jay
                    // na" round): the reverse-geocoded place line — village,
                    // upazila, district (Bangla-first) — resolved by
                    // [PlaceNameResolver] once per ~110 m of movement. Absent
                    // until the first lookup lands; never a placeholder.
                    state.targetPlaceName?.let { name ->
                        Text(
                            "📍 $name",
                            color = Amber,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text("Last Updated: ${com.signal.receiver.util.Extensions.fullDateTime(state.targetLocationUpdatedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // v1.23.33 (audit M-16): no GPS fix, no map. The old
                // fallback painted Dhaka's coordinates (23.8103, 90.4125)
                // as if they were the phone's REAL position — to a
                // Bangladesh user that default is indistinguishable from
                // a genuine fix. The map renders only with a real fix;
                // otherwise an honest placeholder. (CI compile fix:
                // delegated properties can't smart-cast — locals first.)
                val fixLat = state.targetLat
                val fixLng = state.targetLng
                if (fixLat != null && fixLng != null) {
                    LiveSatelliteMap(
                        lat = fixLat,
                        lng = fixLng,
                        modifier = Modifier.fillMaxWidth().height(250.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val context = androidx.compose.ui.platform.LocalContext.current
                    Button(
                        onClick = {
                            val uri = android.net.Uri.parse("https://maps.google.com/?q=$fixLat,$fixLng")
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                            context.safeStartActivity(intent)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Success),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("OPEN IN GOOGLE MAPS APP", color = Color.Black)
                    }
                } else {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = DarkCard),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(120.dp),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text("🛰️ No GPS fix yet", color = Amber, fontWeight = FontWeight.SemiBold)
                            Text(
                                "The map appears with the first real position from the phone.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
