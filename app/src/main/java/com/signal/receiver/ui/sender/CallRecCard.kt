package com.signal.receiver.ui.sender

import android.media.MediaPlayer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.signal.receiver.calls.rec.OwnerCallRecStore
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Extensions

/**
 * v1.23.0 AUTOMATIC CALL RECORDER — the owner's MONITOR-tab card.
 *
 * THE OWNER'S SPEC, implemented literally:
 *   • every call on the selected kid phone is recorded and uploaded to the
 *     cloud whenever that phone has internet (then deleted from it);
 *   • THIS phone receives them automatically when it is online, saves them
 *     locally and deletes the cloud copies ("shob receive korle cloud theke
 *     delete hoye jabe");
 *   • the owner can play, delete, or "save to phone" (public Music
 *     library) each recording;
 *   • with MULTIPLE kid phones the list always shows ONLY the phone picked
 *     in the Target Device selector ("beshi hole alda alda vabe show
 *     korbe") — every recording carries its source phone.
 */
@Composable
fun CallRecordingsSection(
    state: SenderUiState,
    viewModel: SenderViewModel,
) {
    val context = LocalContext.current

    // The phone the picker is aimed at — the card's WHOLE universe.
    val selectedDevice = state.devices.find { it.deviceId == state.targetDeviceId }
    val recs = remember(state.callRecs, state.targetDeviceId) {
        state.callRecs.filter { it.did == state.targetDeviceId }
    }

    // ---- playback (one shared player, released with the card) ----------
    var playingId by remember { mutableStateOf<String?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    // v1.23.33 (audit L-20): playback failures show ON the card (the old
    // code swallowed them in runCatching — the owner saw nothing).
    var playError by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { player?.release() }
            player = null
            playingId = null
        }
    }
    fun stopPlayback() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingId = null
    }
    fun togglePlay(owned: OwnerCallRecStore.Owned) {
        if (playingId == owned.recId) {
            stopPlayback()
            return
        }
        stopPlayback()
        val f = OwnerCallRecStore.audioFile(context, owned.recId) ?: run {
            playError = "The recording file is missing on this phone — tap SYNC NOW."
            return
        }
        // v1.23.33 (audit M-15): prepareAsync — the old SYNCHRONOUS
        // prepare() ran on the MAIN thread (jank on every tap), and a
        // failure vanished into runCatching with the player LEAKED (never
        // released) and zero feedback to the owner.
        runCatching {
            val p = MediaPlayer()
            p.setDataSource(f.absolutePath)
            p.setOnPreparedListener { mp -> mp.start() }
            p.setOnErrorListener { _, _, what ->
                playError = "Playback failed ($what) — tap PLAY again."
                stopPlayback()
                true
            }
            p.setOnCompletionListener { stopPlayback() }
            p.prepareAsync()
            player = p
            playingId = owned.recId
            playError = null
        }.onFailure {
            playError = "Could not play: ${it.message}"
            runCatching { player?.release() }
            player = null
            playingId = null
        }
    }

    // v1.23.33 (audit L-25): switching the target phone or a changed
    // recordings list stops playback — the old code kept playing a row
    // that had just vanished or belonged to the previous phone.
    LaunchedEffect(state.targetDeviceId, state.callRecs) { stopPlayback() }

    Text("📞 Call Recordings", style = MaterialTheme.typography.titleMedium, color = Amber)
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                "Records every call on the selected phone, uploads it to the cloud as soon " +
                    "as that phone has internet (and deletes it from the phone the moment it " +
                    "is sent). THIS phone then receives it automatically whenever it is " +
                    "online and saves it below — the cloud copy is deleted only after the " +
                    "audio has landed here. Recordings from several phones are always shown " +
                    "separately: the list below belongs to the phone picked in the Target " +
                    "Device selector above.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(12.dp))

            // ---- on/off toggle for the SELECTED phone -------------------
            val on = selectedDevice?.callRecOn
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Recording on this phone:",
                        color = Color.White, fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        when {
                            state.callRecToggling -> "Sending the command…"
                            on == null -> "Off (never turned on)"
                            on -> "ON — every call is recorded"
                            else -> "Off"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (on == true) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = on == true,
                    onCheckedChange = { viewModel.toggleCallRec(state.targetDeviceId, it) },
                    enabled = !state.callRecToggling && state.targetDeviceId.isNotBlank(),
                    colors = SwitchDefaults.colors(checkedTrackColor = Amber),
                )
            }

            // ---- honest status lines ------------------------------------
            selectedDevice?.callRecPending?.takeIf { it > 0 }?.let { pending ->
                Text(
                    "⏳ $pending recording(s) still on that phone, waiting for internet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Amber,
                )
            }
            if (selectedDevice?.callRecMuted == true) {
                Text(
                    "⚠ That phone's system mutes the microphone during calls — its " +
                        "recordings may contain silence. The badge below marks each one honestly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Error,
                )
            }
            if (on == true) {
                Text(
                    "One-time on that phone: after updating its app, open it and tap " +
                        "the red shield button once (bottom-right of its home screen) — " +
                        "the call-recording permission (phone state) is asked together " +
                        "with Calls & SMS.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.callRecSyncing) {
                Text(
                    "Receiving recordings from the cloud…",
                    color = Amber, fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (state.callRecCloudWaiting > 0) {
                Text(
                    "${state.callRecCloudWaiting} recording(s) not ready yet (still uploading " +
                        "or could not be decrypted) — SYNC retries them.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            playError?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = Error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(
                onClick = { viewModel.syncCallRecordings(manual = true) },
                enabled = !state.callRecSyncing,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Text("SYNC NOW", color = Color.White, fontWeight = FontWeight.Bold)
            }

            // ---- the recordings of the SELECTED phone ------------------
            if (recs.isEmpty()) {
                Text(
                    "No recordings received from this phone yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            } else {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    "📞 ${recs.size} recording(s) from this phone (newest first)",
                    color = Amber, fontWeight = FontWeight.Bold,
                )
                Spacer(modifier = Modifier.height(4.dp))
                recs.forEach { r ->
                    Column(modifier = Modifier.padding(vertical = 6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                (if (r.name.isNotBlank()) "${r.name} (${r.number})" else r.number)
                                    .ifBlank { "Unknown number" },
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Text(
                                when (r.dir) {
                                    "in" -> "📥 incoming"
                                    "out" -> "📤 outgoing"
                                    else -> r.dir
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White,
                            )
                        }
                        Text(
                            "${Extensions.fullDateTime(r.callAt)}" +
                                "  •  ${r.durSec / 60}m ${r.durSec % 60}s" +
                                "  •  ${formatKb(r.bytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (r.silent) {
                            Text(
                                "🔇 silent file — that phone's system blocked call audio",
                                style = MaterialTheme.typography.bodySmall,
                                color = Error,
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            Button(
                                onClick = { togglePlay(r) },
                                enabled = !r.silent,
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (playingId == r.recId) Error
                                    else MaterialTheme.colorScheme.primary,
                                ),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (playingId == r.recId) "⏹ STOP" else "▶ PLAY",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            OutlinedButton(
                                onClick = { viewModel.exportCallRecording(r.recId) },
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("💾 SAVE TO PHONE") }
                            OutlinedButton(
                                onClick = { viewModel.deleteCallRecording(r.recId) },
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("🗑 DELETE") }
                        }
                    }
                }
            }
        }
    }
    Spacer(modifier = Modifier.height(16.dp))
}

// v1.23.33 (audit L-21): pinned to Locale.US — on a bn_BD phone "%.1f"
// produced Bengali digits ("১.৫ MB") while the rest of the sender screen
// showed Western numerals: two number systems on one screen.
private fun formatKb(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(java.util.Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}
