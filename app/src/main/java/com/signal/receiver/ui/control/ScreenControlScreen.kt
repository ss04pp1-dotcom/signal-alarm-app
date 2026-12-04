package com.signal.receiver.ui.control

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.foundation.Image
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.Success
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.hypot

/**
 * v1.22.0 SCREEN CONTROL — the owner's standalone CONTROL tab (its own
 * entry in the bottom navigation, exactly as requested: fully separate
 * from the Sender).
 *
 * Idle: pick the target phone + START.
 * Live: the other phone's screen at ~2 fps while the owner drives it with
 * their own finger — TOUCH mode (tap / swipe) for everyday use, DRAW mode
 * for pattern + PIN strokes, plus Home / Back / Recents / Notifs keys.
 * The kid's display stays at near-zero brightness the whole time: "off" to
 * the eye, fully working underneath; it locks itself back off when the
 * session ends.
 *
 * v1.23.22 UNLOCK REPLAY: while live, ● REC captures every command that
 * lands (taps / strokes / keys + their pacing) — stop it, name it, and the
 * trail is saved for one-press replay on the dedicated Unlock Replay
 * screen. GUIDE overlays an approximate PIN-pad on the black keyguard feed
 * so blind PIN taps have something to aim at.
 */
@Composable
fun ScreenControlScreen(
    vm: ScreenControlViewModel = viewModel(),
    onOpenReplay: (() -> Unit)? = null,
) {
    val ui by vm.ui.collectAsState()

    // v1.23.22: the name dialog for a just-stopped recording (offered only
    // when there are steps to save).
    var showSaveDialog by remember { mutableStateOf(false) }
    var saveName by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                "Screen Control",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Watch the other phone's screen and drive it with your own finger — " +
                    "tap apps, type, draw its PIN / pattern to unlock. Its display stays " +
                    "near-black the whole time and locks itself back off when you end.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // -------------------------------------------------- target picker
        if (!ui.active) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text(
                                "Target phone",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.weight(1f))
                            OutlinedButton(onClick = { vm.refreshDevices() }) {
                                Text("Refresh")
                            }
                        }
                        when {
                            ui.loading -> Row {
                                CircularProgressIndicator(
                                    modifier = Modifier.width(24.dp).height(24.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Loading devices…")
                            }
                            ui.devices.isEmpty() -> Text(
                                "No devices yet. The other phone must have the app " +
                                    "installed and be online.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            else -> {
                                val others = ui.devices.filter { it.deviceId != ui.ownDeviceId }
                                if (others.isEmpty()) {
                                    Text(
                                        "No other phone found — only this phone is " +
                                            "registered. Install the app on the other " +
                                            "phone first.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                } else {
                                    others.forEach { d ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                        ) {
                                            RadioButton(
                                                selected = ui.targetDeviceId == d.deviceId,
                                                onClick = { vm.pickTarget(d.deviceId) },
                                            )
                                            Column {
                                                Text(
                                                    d.deviceName.ifBlank { "Phone" },
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                Text(
                                                    if (d.appType == "kid") "kid phone" else "full app",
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
                }
            }
        }

        // -------------------------------------------------- status card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        ui.error -> MaterialTheme.colorScheme.errorContainer
                        ui.phase == "live" -> MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
            ) {
                Column(Modifier.padding(12.dp)) {
                    when (ui.phase) {
                        "connecting" -> Row {
                            CircularProgressIndicator(
                                modifier = Modifier.width(24.dp).height(24.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(ui.statusText)
                        }
                        "live" -> Text(
                            ui.statusText,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        "failed", "stopped" -> Text(
                            ui.statusText.ifBlank { "Session ended." },
                            color = if (ui.error) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        else -> Text(
                            "Pick the other phone above, then press START. " +
                                "It must run Android 11+ with the app's Accessibility " +
                                "service enabled (the same one screenshots use).",
                        )
                    }
                    if (ui.lastAction.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Last action: ${ui.lastAction}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        // -------------------------------------------------- live feed
        if (ui.phase == "live" && ui.frame != null) {
            item { ControlFeed(vm, ui) }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { vm.setMode("touch") },
                        enabled = ui.mode != "touch",
                    ) { Text("TOUCH") }
                    OutlinedButton(
                        onClick = { vm.setMode("draw") },
                        enabled = ui.mode != "draw",
                    ) { Text("DRAW (pattern)") }
                    // v1.23.22: approximate PIN-pad guide over the black
                    // keyguard feed — aim the blind taps somewhere.
                    // v1.23.57 (full audit U-3): re-tappable — the old
                    // enabled=!ui.pinGuide made the toggle ONE-WAY (once on,
                    // permanently disabled), so after the phone unlocked and
                    // the feed went visible the digit rings stayed painted
                    // over the real home screen for the rest of the session
                    // (and across sessions — pinGuide never reset).
                    OutlinedButton(
                        onClick = { vm.togglePinGuide() },
                    ) { Text(if (ui.pinGuide) "GUIDE: ON" else "GUIDE") }
                    // v1.23.56 LOCAL MUTE — the owner's clarified rule on
                    // the control screen too ("shudhu dekhbo" — watch the
                    // feed without hearing the room). Silences THIS phone
                    // only; the feed, the driving and the mic sending all
                    // keep running. Harmless on a pre-v1.22.16 kid (no
                    // audio track exists — the button is just inert).
                    OutlinedButton(onClick = { vm.setMuted(!ui.muted) }) {
                        Text(
                            if (ui.muted) "SOUND: OFF" else "SOUND: ON",
                            fontWeight = FontWeight.Bold,
                            color = if (ui.muted) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
            item {
                // v1.23.86 (advanced touch): the one-shot armed gestures.
                // Press a chip, then tap the feed — that tap lands as a
                // long-press / double-tap / pinch at the spot you tapped,
                // and the arm clears (plain taps again). Long-press ALSO
                // works natively: just hold your finger on the feed.
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { vm.armGesture("long") }) {
                        Text(
                            if (ui.armed == "long") "HOLD ✓" else "HOLD",
                            fontWeight = if (ui.armed == "long") FontWeight.Bold else FontWeight.Normal,
                            color = if (ui.armed == "long") MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    OutlinedButton(onClick = { vm.armGesture("dtap") }) {
                        Text(
                            if (ui.armed == "dtap") "2× TAP ✓" else "2× TAP",
                            fontWeight = if (ui.armed == "dtap") FontWeight.Bold else FontWeight.Normal,
                            color = if (ui.armed == "dtap") MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    OutlinedButton(onClick = { vm.armGesture("pinch_out") }) {
                        Text(
                            if (ui.armed == "pinch_out") "PINCH + ✓" else "PINCH +",
                            fontWeight = if (ui.armed == "pinch_out") FontWeight.Bold else FontWeight.Normal,
                            color = if (ui.armed == "pinch_out") MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    OutlinedButton(onClick = { vm.armGesture("pinch_in") }) {
                        Text(
                            if (ui.armed == "pinch_in") "PINCH − ✓" else "PINCH −",
                            fontWeight = if (ui.armed == "pinch_in") FontWeight.Bold else FontWeight.Normal,
                            color = if (ui.armed == "pinch_in") MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
            item {
                // v1.23.22 UNLOCK REPLAY: the record toggle. While ON, every
                // command that lands on the other phone is captured with
                // its pacing; turning it OFF with steps in the buffer opens
                // the save dialog.
                val recColors = if (ui.recording) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                }
                Button(
                    onClick = {
                        if (!ui.recording) {
                            vm.startRecording()
                        } else {
                            // v1.23.33 (audit L-27): the VM reads its LIVE
                            // buffer — the old `ui.recordStepCount > 0` read
                            // a stale composition snapshot and a just-landed
                            // final step lost its save dialog.
                            if (vm.stopRecording()) {
                                saveName = ""
                                showSaveDialog = true
                            }
                        }
                    },
                    colors = recColors,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (ui.recording) "■ STOP REC (${ui.recordStepCount})" else "● REC UNLOCK")
                }
                if (ui.recording) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Recording every touch that lands — draw the PIN / pattern " +
                            "unlock now. The feed turning visible = it worked; " +
                            "still black = it did not unlock (discard and retry).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = { vm.sendKey("home") }) { Text("Home") }
                    OutlinedButton(onClick = { vm.sendKey("back") }) { Text("Back") }
                    OutlinedButton(onClick = { vm.sendKey("recents") }) { Text("Recents") }
                    OutlinedButton(onClick = { vm.sendKey("notifs") }) { Text("Notifs") }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // v1.23.64 — the owner's brightness pair (the clarified
                    // rule: "ami chaile alo kome jabe button chaple; na hole
                    // kono poriborton kid er pabe na"). The session runs at
                    // NORMAL brightness by default — the kid sees an
                    // ordinary phone; DIM takes it near-black (stealth) until
                    // LIGHT or the session ends.
                    if (ui.displayDimmed) {
                        OutlinedButton(onClick = { vm.lightScreenNow() }) {
                            Text("☀ LIGHT (un-dim)")
                        }
                    } else {
                        OutlinedButton(onClick = { vm.dimScreenNow() }) {
                            Text("🌑 DIM (stealth)")
                        }
                    }
                }
                Text(
                    "TOUCH: tap = tap, drag = swipe, HOLD your finger = long-press.   " +
                        "DRAW: drag = one full stroke (pattern / PIN trail).   " +
                        "HOLD / 2× TAP / PINCH chips arm the NEXT tap as that gesture " +
                        "(PINCH + zooms in at the tapped spot, PINCH − zooms out). " +
                        "Wrong PIN attempts count on the other phone — watch the feed " +
                        "and type carefully.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // -------------------------------------------------- buttons
        item {
            Column(Modifier.fillMaxWidth()) {
                when {
                    ui.phase == "live" -> {
                        // v1.23.31 AUTO-UNLOCK — the owner's one-press flow:
                        // the phone sits on its lock screen (near-black),
                        // this types its own recorded PIN / pattern and
                        // then brings the screen back to normal.
                        Button(
                            onClick = { vm.autoUnlock() },
                            enabled = !ui.pulling,
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                            ),
                        ) {
                            Text(if (ui.pulling) "⏳ WORKING…" else "🔓 AUTO-UNLOCK — it types the PIN itself")
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { vm.stopControl() },
                                modifier = Modifier.weight(1f),
                            ) { Text("END SESSION") }
                            // v1.23.28 PULL UNLOCK — the owner's one-press ask
                            // ("lal goler vitor pull"): with the other phone on
                            // its lock screen, this pulls its recorded unlock
                            // trails and replays the best one, unlocking it.
                            Button(
                                onClick = { vm.pullAndUnlock() },
                                enabled = !ui.pulling,
                                modifier = Modifier.weight(1f),
                            ) { Text(if (ui.pulling) "⏳ PULLING…" else "⬇ PULL UNLOCK") }
                        }
                    }
                    !ui.active -> Button(
                        onClick = { vm.startControl() },
                        enabled = ui.targetDeviceId.isNotBlank() &&
                            ui.targetDeviceId != ui.ownDeviceId,
                    ) { Text("START CONTROL") }
                    else -> {}
                }
            }
            // v1.23.28: the pull+unlock flow's own honest progress line.
            if (ui.phase == "live" && ui.pullStatus.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    ui.pullStatus,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // -------------------------------------------------- v1.23.22 replay entry
        // Saved unlock recordings live on their OWN dedicated screen (the
        // user's "each feature on its own screen" rule): this button is
        // only the door to it.
        if (!ui.active && onOpenReplay != null) {
            item {
                OutlinedButton(
                    onClick = onOpenReplay,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("UNLOCK REPLAY — saved unlock recordings") }
            }
        }

        // -------------------------------------------------- how-it-works
        if (!ui.active) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("How it works", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "• The other phone's screen stays almost black — from the " +
                                "outside it looks off, but everything keeps working.\n" +
                                "• You see it live (~2 frames/s) and your finger on this " +
                                "feed becomes a real touch there.\n" +
                                "• Unlock: switch to DRAW and trace its pattern, or tap " +
                                "the PIN digits in TOUCH. You must KNOW the PIN / " +
                                "pattern — there is no bypass, by design.\n" +
                                "• v1.23.22: press ● REC UNLOCK first and the whole " +
                                "unlock trail is SAVED — later, Unlock Replay sends the " +
                                "exact same trail again with one press.\n" +
                                "• v1.23.28 PULL UNLOCK (live, beside END SESSION): one " +
                                "press asks that phone for the unlock trails its OWN " +
                                "lock screen recorded and replays the newest proven one — " +
                                "with the phone sitting on its lock screen, this unlocks " +
                                "it. Works when that phone runs v1.23.27+ and its holder " +
                                "unlocked with a PIN at least once.\n" +
                                "• v1.23.31 AUTO-UNLOCK (the big button, live): ONE press " +
                                "types the phone's own recorded PIN / pattern itself (no " +
                                "pull round-trip when a trail is already saved) and then " +
                                "BRINGS THE SCREEN BACK from black to normal brightness — " +
                                "the feed shows the unlocked phone. Light (un-dim) does " +
                                "just the brightness half by hand.\n" +
                                "• GUIDE draws a PIN pad over the black lock screen: GREEN " +
                                "digits are that phone's REAL keyguard positions (learned " +
                                "from its pulled recordings — the pad updates to exactly " +
                                "where its digits live); white digits are still approximate " +
                                "guesses until a PULL teaches them.\n" +
                                "• Banking apps and other FLAG_SECURE screens show as " +
                                "black — the feed cannot see them (Android rule).\n" +
                                "• Sessions cap at 10 minutes; ending locks the other " +
                                "phone's display back off instantly.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------ v1.23.22 save dialog
    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = {
                showSaveDialog = false
                vm.discardRecording()
            },
            title = { Text("Save this unlock recording?") },
            text = {
                Column {
                    Text(
                        "${ui.recordStepCount} recorded step(s). Name it — you will " +
                            "replay it by this name from the Unlock Replay screen.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = saveName,
                        onValueChange = { saveName = it },
                        singleLine = true,
                        label = { Text("Name (e.g. \"kid PIN\")") },
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.saveRecording(saveName)
                        showSaveDialog = false
                    },
                ) { Text("SAVE") }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = {
                        showSaveDialog = false
                        vm.discardRecording()
                    },
                ) { Text("DISCARD") }
            },
        )
    }
}

/** v1.22.1: one instant tap-feedback ring (see [ControlFeed]). */
private data class TapPing(val x: Float, val y: Float, val atMs: Long)

/** v1.22.1: how long a tap ring stays on the owner's feed (ms). */
private const val TAP_PING_MS = 600L

/**
 * The live feed + the touch overlay that converts the owner's finger into
 * normalized control commands. The Box carries the frame's own aspect ratio
 * so the Image fills it exactly — pointer positions then map linearly onto
 * the kid's real display (the protocol normalizes 0..1).
 */
@Composable
private fun ControlFeed(vm: ScreenControlViewModel, ui: ControlUiState) {
    val frame = ui.frame ?: return
    val ratio = frame.width.toFloat() / frame.height.toFloat()

    // In-progress DRAW-mode trace so the owner sees their own stroke while
    // the (at most ~2 fps) feed catches up.
    val trace = remember { mutableStateOf(listOf<Offset>()) }

    // v1.25.06 (round-10): the clock tick the freshness line reads — the
    // same 100 ms loop that sweeps the tap pings keeps it current; only
    // [FrameFreshness] recomposes on it (the feed's Canvases are
    // untouched by the tick).
    val nowTick = remember { mutableStateOf(System.currentTimeMillis()) }

    // v1.22.1: instant tap-feedback rings. At ~2 fps the live frame that
    // CONFIRMS a tap takes up to ~1 s to arrive — without a local marker
    // every tap feels dead ("did it even land?"). Each tap pops a ring at
    // the exact spot; this cheap loop sweeps expired ones away.
    val tapPings = remember { mutableStateListOf<TapPing>() }
    LaunchedEffect(Unit) {
        while (isActive) {
            delay(100)
            nowTick.value = System.currentTimeMillis()
            if (tapPings.isNotEmpty()) {
                val now = System.currentTimeMillis()
                tapPings.removeAll { now - it.atMs > TAP_PING_MS }
            }
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(ratio)
            // v1.22.1 THE "TOUCH DOESN'T REGISTER" FIX: the drag detector
            // below only fires once the finger crosses the system touch
            // slop (~8 dp). A CLEAN tap — press and release without moving —
            // NEVER reached onDragStart/onDragEnd, so it was silently
            // dropped: scrolls worked, taps vanished. This tap detector
            // catches exactly those clean presses (and the under-slop
            // micro-jitter ones too). TOUCH mode only — in DRAW mode a
            // stationary press is not a stroke.
            .pointerInput(ui.mode) {
                if (ui.mode == "touch") {
                    detectTapGestures(
                        onTap = { off ->
                            val w = size.width.coerceAtLeast(1)
                            val h = size.height.coerceAtLeast(1)
                            tapPings.add(TapPing(off.x, off.y, System.currentTimeMillis()))
                            // v1.23.86: the tap routes through the armed
                            // gesture (if any) — the VM reads its LIVE
                            // armed state, so a chip armed after this
                            // pointerInput block launched is still honored.
                            vm.tapArmed(off.x.toDouble() / w, off.y.toDouble() / h)
                        },
                        // v1.23.86 (advanced touch): a held finger is a
                        // long-press — no chip needed. Fires right at the
                        // system's long-press timeout, independent of the
                        // armed-gesture path.
                        onLongPress = { off ->
                            val w = size.width.coerceAtLeast(1)
                            val h = size.height.coerceAtLeast(1)
                            tapPings.add(TapPing(off.x, off.y, System.currentTimeMillis()))
                            vm.sendLong(off.x.toDouble() / w, off.y.toDouble() / h)
                        },
                    )
                }
            }
            .pointerInput(ui.mode) {
                var start = Offset.Zero
                var last = Offset.Zero
                var startedAtMs = 0L
                val pts = ArrayList<Offset>()

                detectDragGestures(
                    onDragStart = { off ->
                        start = off
                        last = off
                        startedAtMs = System.currentTimeMillis()
                        pts.clear()
                        pts.add(off)
                        trace.value = listOf(off)
                    },
                    onDrag = { change, _ ->
                        last = change.position
                        if (ui.mode == "draw") {
                            val prev = pts.lastOrNull() ?: change.position
                            // Sample the trail ~every 8 px — a pattern stroke
                            // keeps its shape without flooding the channel.
                            val far = hypot(
                                change.position.x - prev.x,
                                change.position.y - prev.y,
                            ) > 8f
                            if (far || pts.isEmpty()) pts.add(change.position)
                            trace.value = pts.toList()
                        }
                    },
                    onDragEnd = {
                        val dur = (System.currentTimeMillis() - startedAtMs)
                            .coerceIn(60, 10_000)
                        val w = size.width.coerceAtLeast(1)
                        val h = size.height.coerceAtLeast(1)
                        val nx1 = start.x.toDouble() / w
                        val ny1 = start.y.toDouble() / h
                        val nx2 = last.x.toDouble() / w
                        val ny2 = last.y.toDouble() / h
                        if (ui.mode == "draw") {
                            val mapped = pts.map { it.x.toDouble() / w to it.y.toDouble() / h }
                            vm.sendPath(mapped, dur)
                        } else {
                            val travel = hypot(nx2 - nx1, ny2 - ny1)
                            if (travel < 0.03) {
                                // Finger stayed put — a tap, however long it
                                // was held; duration only matters for strokes.
                                // (v1.22.1: this catches the sloppy taps that
                                // crossed the system touch slop; CLEAN taps
                                // never reach the drag detector at all — the
                                // tap detector above handles those.)
                                tapPings.add(
                                    TapPing(start.x, start.y, System.currentTimeMillis())
                                )
                                vm.sendTap(nx1, ny1)
                            } else {
                                vm.sendSwipe(nx1, ny1, nx2, ny2, dur)
                            }
                        }
                        trace.value = emptyList()
                    },
                    onDragCancel = { trace.value = emptyList() },
                )
            },
    ) {
        Image(
            bitmap = frame.asImageBitmap(),
            contentDescription = "Live screen of the other phone",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
        // v1.25.06 (round-10, the "control er fps / manage device" round):
        // LIVE freshness line over the feed. The kid's display is NEAR-BLACK
        // by design (stealth dim — "its display stays near-black the whole
        // time"), so a LIVE feed and a dead one look IDENTICAL: the field
        // screenshot (2026-12-04 07:23, DRAW + GUIDE over a black feed) is
        // exactly that state. One quiet line names the last frame's age so
        // "drawing blind on a live session" and "the session silently
        // died" are one glance apart.
        FrameFreshness(
            ui.frameAtMs,
            nowTick,
            Modifier
                .align(Alignment.TopStart)
                .padding(6.dp),
        )
        // v1.22.1: instant tap rings — the local "it registered" marker
        // while the ~2 fps live feed catches up.
        if (tapPings.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val green = Color(0xFF3DFF88)
                tapPings.toList().forEach { p ->
                    drawCircle(
                        color = green.copy(alpha = 0.85f),
                        radius = 10.dp.toPx(),
                        center = Offset(p.x, p.y),
                        style = Stroke(width = 2.5.dp.toPx()),
                    )
                    drawCircle(
                        color = green,
                        radius = 3.5.dp.toPx(),
                        center = Offset(p.x, p.y),
                    )
                }
            }
        }
        if (ui.mode == "draw" && trace.value.size >= 2) {
            Canvas(Modifier.fillMaxSize()) {
                val p = Path().apply {
                    moveTo(trace.value.first().x, trace.value.first().y)
                    trace.value.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(
                    p,
                    color = Color(0xFF3DFF88),
                    style = Stroke(width = 3.dp.toPx()),
                )
            }
        }
        // v1.23.22 PIN-PAD GUIDE: on the LOCK screen the feed is black — the
        // keyguard can never be captured — yet injected taps DO land there.
        // v1.23.28 REAL POSITIONS: every digit that phone's own recordings
        // taught us (pulled trails carry each pressed key's REAL keyguard
        // position) is drawn GREEN at exactly that spot; the rest stay on
        // the old faint approximate grid. One pull and the pad fits that
        // phone — the owner asked for exactly this ("guide er button thik
        // shei position e update hobe").
        if (ui.pinGuide) {
            // v1.23.33 (audit L-33): the label Paint used to be rebuilt on
            // EVERY Canvas draw pass — hoisted to composition; only the
            // per-digit color mutates on the shared instance now.
            val guideDensity = LocalDensity.current
            val label = remember(guideDensity) {
                android.graphics.Paint().apply {
                    isAntiAlias = true
                    textAlign = android.graphics.Paint.Align.CENTER
                    textSize = with(guideDensity) { 14.dp.toPx() }
                    color = 0xB3FFFFFF.toInt() // 70% white
                }
            }
            Canvas(Modifier.fillMaxSize()) {
                val cols = floatArrayOf(0.315f, 0.5f, 0.685f)
                val rows = floatArrayOf(0.52f, 0.64f, 0.76f)
                val ringApprox = Color.White.copy(alpha = 0.28f)
                val ringReal = Color(0xFF3DFF88).copy(alpha = 0.60f)
                fun drawDigit(d: String, approxX: Float, approxY: Float) {
                    val real = ui.guideDigits[d]
                    val isReal = real != null
                    val x = (real?.first?.toFloat() ?: approxX) * size.width
                    val y = (real?.second?.toFloat() ?: approxY) * size.height
                    drawCircle(
                        if (isReal) ringReal else ringApprox,
                        radius = if (isReal) 18.dp.toPx() else 16.dp.toPx(),
                        center = Offset(x, y),
                        style = Stroke(width = if (isReal) 2f.dp.toPx() else 1.5f.dp.toPx()),
                    )
                    label.color = if (isReal) 0xFF7CFFB2.toInt() else 0xB3FFFFFF.toInt()
                    drawIntoCanvas { c ->
                        c.nativeCanvas.drawText(d, x, y + label.textSize / 3f, label)
                    }
                }
                var digit = 1
                rows.forEach { ry ->
                    cols.forEach { cx ->
                        drawDigit(digit.toString(), cx, ry)
                        digit++
                    }
                }
                // The 0, centered under the 8 (unless that phone taught us better).
                drawDigit("0", 0.5f, 0.88f)
            }
        }
    }
}

/**
 * v1.25.06 (round-10): the LIVE freshness line over the control feed.
 * Reads the ticking clock [nowTick] itself so ONLY this line recomposes
 * on the 100 ms tick — the feed's pointer/Canvas blocks are untouched.
 *
 * The text is deliberately Locale-free integer math (the RtVideoLine
 * rule: a "%.1f".format would print Bengali digits on a Bengali phone —
 * "${tenths / 10}.${tenths % 10} s" keeps Western digits everywhere).
 *
 * Verdicts (the honest ladder the field screenshot was missing):
 *  - green  "● LIVE — last frame 0.8 s ago" — the session is alive, the
 *    near-black feed is the kid phone's own stealth dim, not a dead feed;
 *  - amber  "… (running behind)" after 3 s — frames are arriving but the
 *    link / the other phone is slow;
 *  - amber  "● no fresh frame for N s …" after 15 s — the feed is stuck
 *    (the other phone's app was frozen or the link dropped) — end the
 *    session and restart it instead of drawing blind on a corpse.
 */
@Composable
private fun FrameFreshness(
    frameAtMs: Long,
    nowTick: State<Long>,
    modifier: Modifier = Modifier,
) {
    val ageMs = (nowTick.value - frameAtMs).coerceAtLeast(0L)
    val (text, color) = when {
        frameAtMs <= 0L -> "● LIVE" to Success
        ageMs <= 3_000L -> {
            val tenths = ageMs / 100
            "● LIVE — last frame ${tenths / 10}.${tenths % 10} s ago" to Success
        }
        ageMs <= 15_000L -> {
            val tenths = ageMs / 100
            "● LIVE — last frame ${tenths / 10}.${tenths % 10} s ago (running behind)" to Amber
        }
        else -> "● no fresh frame for ${ageMs / 1000} s — the other phone froze or the link dropped" to Amber
    }
    Text(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = color,
        modifier = modifier,
    )
}
