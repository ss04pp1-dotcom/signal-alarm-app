package com.signal.receiver.ui.sender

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import android.media.MediaPlayer
import android.util.Base64
import java.io.File
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SenderScreen(viewModel: SenderViewModel = viewModel()) {
    val state by viewModel.ui.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Send Signal", style = MaterialTheme.typography.headlineMedium, color = Amber)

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

        var expanded by remember { mutableStateOf(false) }
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = {
                expanded = !expanded
                if (expanded) viewModel.refreshDevices()
            }
        ) {
            OutlinedTextField(
                value = state.targetDeviceId,
                onValueChange = { viewModel.setTargetDeviceId(it) },
                label = { Text(if (state.loadingDevices) "Loading devices..." else "Target Device") },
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
                state.devices.forEach { device ->
                    DropdownMenuItem(
                        text = {
                            val online = (System.currentTimeMillis() - device.lastSeen) < 5 * 60 * 1000L
                            val marker = if (online) "🟢 Online" else "🔴 Offline"
                            // kid devices (sold phones) get a [protected] tag so
                            // the owner can tell them apart from their own phone.
                            val tag = if (device.appType == "kid") " [protected]" else ""
                            Text("$marker - ${device.deviceName}$tag (${device.deviceId})")
                        },
                        onClick = {
                            viewModel.setTargetDeviceId(device.deviceId)
                            expanded = false
                        }
                    )
                }
            }
        }

        if (state.resultText.isNotBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (state.isError)
                        Error.copy(alpha = 0.15f)
                    else
                        Success.copy(alpha = 0.15f)
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    state.resultText,
                    modifier = Modifier.padding(12.dp),
                    color = if (state.isError) Error else Success,
                )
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

        Spacer(modifier = Modifier.height(16.dp))
        

        Spacer(modifier = Modifier.height(16.dp))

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
                    Spacer(modifier = Modifier.height(8.dp))
                    
                    if (state.backImageBase64 != null) {
                        Text("Back Camera:")
                        // Decode once per image (remember-cached) — the old code
                        // re-decoded on EVERY recomposition on the main thread,
                        // causing jank and OOM crashes with two photos + a map.
                        val bitmap = remember(state.backImageBase64) {
                            decodeBase64Bitmap(state.backImageBase64)
                        }
                        if (bitmap != null) {
                            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "Back Camera", modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        }
                    }
                    
                    if (state.frontImageBase64 != null) {
                        Text("Front Camera:")
                        val bitmap = remember(state.frontImageBase64) {
                            decodeBase64Bitmap(state.frontImageBase64)
                        }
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
                    Spacer(modifier = Modifier.height(8.dp))
                    val bitmap = remember(state.screenshotBase64) {
                        decodeBase64Bitmap(state.screenshotBase64)
                    }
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
        Button(
            onClick = { viewModel.startAudioRecording() },
            enabled = !state.sending && !state.isRecordingAudio,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) {
            Text(if (state.isRecordingAudio) "RECORDING (WAIT 10S)..." else "RECORD AMBIENT AUDIO (10S)", color = Color.White, fontWeight = FontWeight.Bold)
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
    }
}

/** Safe one-time base64 → Bitmap decode (null on any failure — never crashes
 *  composition with a bad payload). */
private fun decodeBase64Bitmap(base64: String?): android.graphics.Bitmap? {
    if (base64 == null) return null
    return runCatching {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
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
