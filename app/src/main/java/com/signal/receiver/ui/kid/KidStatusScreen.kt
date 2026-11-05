package com.signal.receiver.ui.kid

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.R
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.ui.nav.Routes
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import kotlinx.coroutines.delay

/**
 * Original Kid Home Status screen matching the previous app UI.
 * Shows full device protection status and lets the user launch setup (START SETUP / Run setup again).
 */
@Composable
fun KidStatusScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.ui.collectAsState()
    LaunchedEffect(Unit) { viewModel.refresh() }

    // v1.23.10 LIVE STATUS: this screen lists the same OK/Pending rows as
    // the Setup screen, so returning from a Settings walk must re-read
    // them too — previously only a fresh navigation did (the rows sat
    // stale exactly like the Setup screen's did, field report 2026-11-05:
    // "setup theke permission deuyar poro setup screen e OK ashe na").
    // LOCAL-ONLY refresh (no network), same ON_RESUME pattern the owner
    // Settings screen and the Setup screen use.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissions()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // v1.19.13: the owner's chosen name for THIS phone (set on the owner's
    // app via Sender -> gear -> pencil, pushed to this device's cloud doc).
    // Shown below as "Name: ..." — how the holder tells which entry they
    // are, and how the owner confirms which phone an entry is. Reads ONLY
    // this device's own doc, ONLY this one field; the device id used to
    // address the doc is never shown anywhere (v1.19.11). Hidden entirely
    // while loading / offline / no name set — nothing changes for phones
    // the owner has not named.
    val ownerName by produceState<String?>(initialValue = null, state.deviceId) {
        if (state.deviceId.isNotBlank()) {
            // v1.19.14 (audit L1): a single read meant one transient miss
            // (offline moment / doc not readable yet) hid the name until
            // the screen was reopened. Retry with backoff — bounded (5
            // tries over about a minute) so a phone the owner never named
            // never polls forever. Reopening the screen always starts
            // fresh, and a set name still arrives on the very first try.
            var waitMs = 2_000L
            for (attempt in 1..5) {
                if (value != null) break
                value = com.signal.receiver.SignalApp.get()
                    .firestoreRepository.getOwnerLabel(state.deviceId)
                if (value == null && attempt < 5) {
                    delay(waitMs)
                    waitMs = minOf(waitMs * 2, 32_000L)
                }
            }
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Filled.Security,
                contentDescription = null,
                tint = Amber,
                modifier = Modifier.size(40.dp),
            )
            Spacer(Modifier.size(12.dp))
            Text(
                // v1.23.8: the kid-facing headline is the LAUNCHER
                // identity ("Islamic Life"); the app_name string is the
                // system-facing disguise label.
                stringResource(R.string.launcher_name),
                style = MaterialTheme.typography.headlineMedium,
                color = Amber,
            )
        }

        Text(
            if (state.allCritical) {
                "Protection is active on this device."
            } else {
                "Setup is not finished — protection is incomplete."
            },
            style = MaterialTheme.typography.bodyLarge,
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                InfoRow("Device", Build.MODEL)
                // v1.19.13: the owner-set name — shown ONLY when one exists.
                ownerName?.let { InfoRow("Name", it) }
                // v1.19.11: the raw Device ID row is REMOVED from the kid /
                // sold-phone app. It was the first step of the rebind attack
                // (read the id here, force-stop the app, re-register it from
                // an attacker's install after the 30-min stale window). The
                // owner can still see the full id any time on THEIR phone
                // (Sender -> gear -> Info). Nothing on this phone needs it.
                InfoRow("Connection", state.connStatusText)
                InfoRow("Protection", if (state.allCritical) "Active" else "Incomplete")
            }
        }

        Text("Protection status", color = Amber, fontWeight = FontWeight.SemiBold)

        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                StatusRow("Camera", state.permCamera)
                StatusRow("Microphone", state.permMicrophone)
                StatusRow("Location", state.permLocation)
                // v1.22.6: no Notifications row on the kid build — the kid
                // app deliberately never holds POST_NOTIFICATIONS (stealth:
                // granted, every foreground-service notification would be
                // visible in the shade). allCritical no longer counts it.
                StatusRow("Display over other apps", state.permOverlay)
                StatusRow("Screenshot service", state.permScreenshot)
                StatusRow("Battery optimization", state.permBattery)
                StatusRow("App usage access", state.permUsage)
            }
        }

        if (state.onboardingDone) {
            OutlinedButton(
                onClick = { navController?.navigate(Routes.ONBOARDING) },
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Run setup again") }

            Text(
                "Protection runs quietly in the background. There is nothing to configure on this phone.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Button(
                onClick = { navController?.navigate(Routes.ONBOARDING) },
                colors = ButtonDefaults.buttonColors(containerColor = Amber),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Text("START SETUP", color = Color.Black, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value)
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(if (ok) "OK" else "Pending", color = if (ok) Success else Error)
    }
}
