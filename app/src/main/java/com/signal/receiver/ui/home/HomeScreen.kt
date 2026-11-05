package com.signal.receiver.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.ui.nav.Routes
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Info
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Extensions

@Composable
fun HomeScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.ui.collectAsState()

    // v1.23.12 (audit 10b): re-read the permission flags on every resume —
    // HomeViewModel's combine no longer re-sweeps them per emission (audit
    // 10), so this screen needs the same ON_RESUME refresh the Setup screen
    // got in v1.23.10: walk into Settings from a card, grant, press BACK —
    // the row must read OK the moment this screen is on top again.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshPermissions()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        viewModel.refresh()
    }

        LaunchedEffect(state.loaded, state.onboardingDone) {
            // v1.22.3 (audit H12): the runtime permission prompt used to fire
            // on EVERY Home composition — even long after onboarding finished,
            // re-prompting (or re-dinging the system "denied" state) on every
            // app open. Now it waits for the REAL DataStore state (loaded —
            // the all-false default must not fire it) and only runs while
            // onboarding is still in progress; afterwards the user's choice
            // (grant OR deny) is respected.
            if (!state.loaded || state.onboardingDone) return@LaunchedEffect
            val perms = mutableListOf(
                Manifest.permission.CAMERA,
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permissionLauncher.launch(perms.toTypedArray())
        }


    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Header — title + connection status
        Header(state)

        // Connection & Firebase
        StatusCard(title = "Connection", rows = listOf(
            "Status" to state.connStatusText,
            "FCM" to state.fcmStatusText,
            "Device ID" to state.deviceId.ifBlank { "—" },
            "Owner UID" to (state.ownerUid ?: "—"),
        ))

        // Permissions
        PermissionsCard(state, onSetupClick = { navController?.navigate(Routes.ONBOARDING) })

        // Last signal / last alarm
        LastActivityCard(state)

        Spacer(modifier = Modifier.height(8.dp))

        // Primary actions
        Button(
            onClick = { viewModel.triggerTestAlarm() },
            colors = ButtonDefaults.buttonColors(containerColor = Amber),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text("TEST ALARM", fontWeight = FontWeight.SemiBold, fontSize = 18.sp, color = Color.Black)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = { navController?.navigate(Routes.SETTINGS) },
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Settings") }
            OutlinedButton(
                onClick = { navController?.navigate(Routes.SENDER) },
                modifier = Modifier.weight(1f).height(48.dp),
                shape = RoundedCornerShape(12.dp),
            ) { Text("Sender") }
        }
    }
}

@Composable
private fun Header(state: HomeUiState) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text(
                "SIGNAL RECEIVER",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(if (state.online) Success else Error),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    "Status: ${if (state.online) "Connected" else "Disconnected"}",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
        }
    }
}

@Composable
private fun StatusCard(title: String, rows: List<Pair<String, String>>) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = Amber)
            rows.forEach { (k, v) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(v, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

@Composable
private fun PermissionsCard(state: HomeUiState, onSetupClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Permissions", fontWeight = FontWeight.SemiBold, color = Amber)
            PermissionRow("Notifications", state.permNotifications)
            PermissionRow("Location (Always)", state.permLocation)
            PermissionRow("Microphone", state.permMicrophone)
            PermissionRow("Camera", state.permCamera)
            PermissionRow("Overlay (Background Start)", state.permOverlay)
            PermissionRow("Full Screen", state.permFullScreen)
            PermissionRow("DND", state.permDnd)
            PermissionRow("Battery Optimization", state.permBattery)
            Spacer(modifier = Modifier.height(4.dp))
            OutlinedButton(
                onClick = onSetupClick,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) { Text("SETUP PERMISSIONS") }
        }
    }
}

@Composable
private fun PermissionRow(label: String, granted: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (granted) Success else Error),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(if (granted) "Granted" else "Missing", color = if (granted) Success else Error)
        }
    }
}

@Composable
private fun LastActivityCard(state: HomeUiState) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Last Signal", fontWeight = FontWeight.SemiBold, color = Amber)
            if (state.lastSignalAt == null) {
                Text("No signal received yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(
                    text = state.lastSignalPreview.ifBlank { "(no message body)" },
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = Extensions.fullDateTime(state.lastSignalAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("Last Alarm", fontWeight = FontWeight.SemiBold, color = Amber)
            if (state.lastAlarmAt == null) {
                Text("No alarm triggered yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(
                    text = Extensions.fullDateTime(state.lastAlarmAt),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
