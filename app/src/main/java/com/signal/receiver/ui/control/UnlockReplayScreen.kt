package com.signal.receiver.ui.control

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.23.22 UNLOCK REPLAY — its own dedicated screen, exactly as the owner
 * asked ("akdom alada screen e alada feature hishebe").
 *
 * The lock screen itself can never be SEEN (the feed goes black on the
 * keyguard — Android rule), but the control channel's injected taps DO
 * land on it, which the owner proved by unlocking the phone blind. So:
 * RECORD the unlock trail once in Screen Control (● REC UNLOCK), and this
 * screen replays that exact trail any time with one press — same taps,
 * same order, same pacing — while the live feed below shows the verdict
 * (black = still locked, home screen = unlocked).
 *
 * v1.23.27 PULL: the other phone's own lock screen now records its
 * holder's REAL unlock trails by itself (every PIN digit's press, order
 * and pacing — see UnlockRecorder). PULL FROM THAT PHONE fetches them
 * into the list below: the one recorded trail that is guaranteed to be
 * the holder's true unlock, no guessing at PIN-pad geometry. A pulled
 * trail shows its digits ("4·2·7·9") next to its name when the other
 * phone's keyguard exposed them.
 */
@Composable
fun UnlockReplayScreen(
    vm: UnlockReplayViewModel = viewModel(),
    onOpenControl: (() -> Unit)? = null,
) {
    val ui by vm.ui.collectAsState()
    // v1.23.33 (audit L-33): the frame rides its OWN flow so the per-frame
    // recomposition is confined to the feed card below.
    val frame by vm.liveFrame.collectAsState()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text(
                "Unlock Replay",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Replay a recorded unlock with one press. The other phone's lock " +
                    "screen shows black on any feed (Android rule) — but the recorded " +
                    "taps still land on it. The feed below turns visible the moment " +
                    "the phone unlocks: that is your confirmation. Two ways to get a " +
                    "recording: PULL the ones that phone recorded off its own lock " +
                    "screen (the holder's real unlock), or record one yourself in the " +
                    "Control tab.",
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
                            Text("Target phone", style = MaterialTheme.typography.titleMedium)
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
                            else -> {
                                val others = ui.devices.filter { it.deviceId != ui.ownDeviceId }
                                if (others.isEmpty()) {
                                    Text(
                                        "No other phone found — install the app on the " +
                                            "other phone first.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                } else {
                                    others.forEach { d ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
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

        // -------------------------------------------------- saved recordings
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Saved unlock recordings", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.weight(1f))
                        Button(
                            onClick = { vm.pullFromPhone() },
                            enabled = !ui.active &&
                                ui.targetDeviceId.isNotBlank() &&
                                ui.targetDeviceId != ui.ownDeviceId,
                        ) { Text("⬇ PULL FROM THAT PHONE") }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "PULL connects to the other phone once and fetches the unlock " +
                            "trails its own lock screen recorded — the holder's real " +
                            "presses, digits named (4·2·7·9), pacing kept. Already-held " +
                            "trails are skipped, so pulling again only fetches new ones. " +
                            // v1.25.01 (the correct-PIN round): the marking
                            // confused the owner ("why is every new trail
                            // dead-buttoned?"). A trail pulled from a phone
                            // that is NOT the target selected above replays
                            // against the WRONG keypad — the button stays
                            // disabled until the target matches.
                            "A trail pulled from a DIFFERENT phone than the one " +
                            "selected above shows OTHER PHONE — switch the target " +
                            "to that phone to replay it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (ui.gestures.isEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "None yet. Two ways to get one:\n" +
                                "A. PULL FROM THAT PHONE above — it records its own " +
                                "holder's unlock automatically (a lock screen unlocked " +
                                "with a PIN leaves a trail; the one that worked is " +
                                "named 'unlocked').\n" +
                                "B. Record one yourself:\n" +
                                "1. Go to the Control tab and START CONTROL.\n" +
                                "2. Press ● REC UNLOCK, then draw the phone's PIN / pattern " +
                                "unlock (GUIDE overlays an approximate PIN pad to aim at).\n" +
                                "3. The feed turning visible = it unlocked — press ■ STOP REC, " +
                                "name it, SAVE.\n" +
                                "Either way it appears here, ready to replay any time.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (onOpenControl != null) {
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = onOpenControl,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("GO TO CONTROL TO RECORD ONE") }
                        }
                    } else {
                        ui.gestures.forEach { g ->
                            // v1.23.52 (realtime audit UG-1): a trail from a
                            // DIFFERENT phone than the selected target — its
                            // keyguard positions do not transfer, replaying it
                            // types a wrong PIN. Marked here and refused by the
                            // ViewModel; blank = an old owner-recorded trail.
                            val fromOtherPhone = g.targetDeviceId.isNotBlank() &&
                                g.targetDeviceId != ui.targetDeviceId
                            // v1.25.01: name WHICH phone — a bare "OTHER " +
                            // "PHONE" with a dead button told the owner
                            // nothing about what to switch the target to.
                            val otherLabel = if (fromOtherPhone) {
                                val dName = ui.devices.firstOrNull {
                                    it.deviceId == g.targetDeviceId
                                }?.deviceName?.trim().orEmpty()
                                if (dName.isNotEmpty()) "OTHER PHONE ($dName)" else "OTHER PHONE"
                            } else ""
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(g.name, style = MaterialTheme.typography.bodyMedium)
                                    val digits = UnlockGestureStore.digitsHint(g.steps)
                                    Text(
                                        formatWhen(g.createdAtMs) + " · " +
                                            g.steps.size + " step(s)" +
                                            (if (digits.isNotBlank()) " · digits $digits" else "") +
                                            (if (fromOtherPhone) " · $otherLabel" else ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (fromOtherPhone) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                OutlinedButton(
                                    onClick = { vm.deleteGesture(g.id) },
                                    enabled = !ui.active,
                                ) { Text("Delete") }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = { vm.replay(g) },
                                    enabled = !ui.active &&
                                        ui.targetDeviceId.isNotBlank() &&
                                        ui.targetDeviceId != ui.ownDeviceId &&
                                        !fromOtherPhone,
                                ) { Text(if (fromOtherPhone) "OTHER" else "REPLAY") }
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
                        ui.phase == "live" || ui.phase == "replaying" || ui.phase == "pulling" ->
                            MaterialTheme.colorScheme.primaryContainer
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            ) {
                Column(Modifier.padding(12.dp)) {
                    when (ui.phase) {
                        "connecting", "replaying", "pulling" -> Row {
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
                            "Pick a recording above and press REPLAY — the phone is " +
                                "woken, connected, and the saved trail is sent step by " +
                                "step, each tap confirmed before the next. Or PULL FROM " +
                                "THAT PHONE to fetch the trails its own lock screen " +
                                "recorded.",
                        )
                    }
                    if (ui.phase == "replaying") {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "\"${ui.replayingGestureName}\" — step ${ui.replayStep} of ${ui.replayTotal}" +
                                if (ui.replayLog.isNotBlank()) "\n${ui.replayLog}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (ui.phase == "pulling" && ui.pullCount > 0) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${ui.pullCount} trail(s) arrived so far…",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // -------------------------------------------------- live feed (the verdict)
        if (ui.active && frame != null) {
            item {
                val bmp = frame ?: return@item
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(8.dp)) {
                        Text(
                            "Live feed — black = still locked, home screen = unlocked",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Live screen of the other phone",
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(bmp.width.toFloat() / bmp.height.toFloat()),
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
            }
        }

        // -------------------------------------------------- end button
        if (ui.active) {
            item {
                Button(
                    onClick = { vm.stopSession() },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("END SESSION (locks its display back off)") }
            }
        }

        // -------------------------------------------------- safety card
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Read this once", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "• A replay sends EXACTLY the recorded trail — it cannot adapt. " +
                            "If the phone's PIN / pattern CHANGED since the recording, the " +
                            "replay will simply fail (still black) and the wrong attempts " +
                            "COUNT on that phone.\n" +
                            "• If you armed the failed-PIN WIPE power on that phone, a " +
                            "stale replay can trip it — re-record after any PIN change, " +
                            "and keep the wipe limit sensible.\n" +
                            "• Replays work best when the phone is LOCKED. If it is " +
                            "already unlocked, the taps land wherever they land.\n" +
                            "• PULL works on phones running this app's v1.23.27 or newer " +
                            "(older versions simply never answer the ask — the pull ends " +
                            "with a clear failure, nothing breaks). A pulled trail only " +
                            "exists when that phone's holder unlocked it at least once — " +
                            "PINs record on v1.23.27+; PATTERNs record on v1.23.29+ " +
                            "(AOSP-style pads only — some maker pads stay silent).\n" +
                            "• Recordings are stored ONLY on this phone (never uploaded); " +
                            "a PULL copies them phone-to-phone over the same direct " +
                            "encrypted session, never through any server.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/** "3 Jan 2026, 21:14" — never crashes on a bad stamp. */
private fun formatWhen(atMs: Long): String = runCatching {
    if (atMs <= 0L) "unknown date" else
        SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(atMs))
}.getOrDefault("unknown date")
