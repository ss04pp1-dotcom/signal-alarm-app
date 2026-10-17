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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.R
import com.signal.receiver.ui.home.HomeViewModel
import com.signal.receiver.ui.nav.Routes
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success

/**
 * Home screen for the KID (sold-device) build.
 *
 * This is the ONLY screen the holder ever sees besides onboarding. It has:
 *  - no Sender / History / Settings,
 *  - no buttons that trigger or stop anything,
 *  - just a passive status view (is protection set up?) so the owner can
 *    verify all permissions are green at hand-over time.
 *
 * The app itself keeps working entirely in the background through FCM:
 * silent commands (photo / screenshot / audio / location) run without any
 * visible trace, and an alarm arrives as a notification with a STOP action.
 */
@Composable
fun KidHomeScreen(
    navController: NavHostController? = null,
    viewModel: HomeViewModel = viewModel(),
) {
    val state by viewModel.ui.collectAsState()
    LaunchedEffect(Unit) { viewModel.refresh() }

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
                stringResource(R.string.app_name),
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
                InfoRow("Device ID", state.deviceId.ifBlank { "—" })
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
                StatusRow("Notifications", state.permNotifications)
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
