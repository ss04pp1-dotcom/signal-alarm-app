package com.signal.receiver.ui.control

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.foundation.Image
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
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
 */
@Composable
fun ScreenControlScreen(
    vm: ScreenControlViewModel = viewModel(),
) {
    val ui by vm.ui.collectAsState()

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
                Text(
                    "TOUCH: tap = tap, drag = swipe.   DRAW: drag = one full stroke " +
                        "(pattern / PIN trail). Wrong PIN attempts count on the other " +
                        "phone — watch the feed and type carefully.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // -------------------------------------------------- buttons
        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    ui.phase == "live" -> Button(onClick = { vm.stopControl() }) {
                        Text("END SESSION")
                    }
                    !ui.active -> Button(
                        onClick = { vm.startControl() },
                        enabled = ui.targetDeviceId.isNotBlank() &&
                            ui.targetDeviceId != ui.ownDeviceId,
                    ) { Text("START CONTROL") }
                    else -> {}
                }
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
}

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

    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(ratio)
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
    }
}
