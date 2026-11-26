package com.signal.receiver.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.signal.receiver.SignalApp
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * v1.18.0 (audit S1/S2) — one-time ACCOUNT setup.
 *
 * v1.19.0: this screen now exists on the OWNER (full) phone ONLY — the kid
 * build never shows it (no account UI at all on a sold phone). Sign in here
 * once; every kid phone is then linked REMOTELY and invisibly from
 * Sender -> Manage devices -> LINK ACCOUNT.
 *
 * The shared account authorizes the locked Firestore rules and the push/TURN
 * backends, and its password derives the media-encryption key, so both
 * phones can read each other's encrypted photos/audio while the database
 * alone cannot.
 *
 * Shown by AppNavHost whenever the current session is missing or anonymous
 * (fresh install, pre-v1.18.0 upgrade, or signed out).
 */
@Composable
fun AccountScreen(onDone: () -> Unit) {
    val app = SignalApp.get(LocalContext.current)
    val scope = rememberCoroutineScope()

    var email by rememberSaveable { mutableStateOf("") }
    // v1.22.3 (audit security): the password must NOT be rememberSaveable —
    // saveable state lands in the saved-instance-state bundle, which
    // bug-report dumps (and some OEM backup paths) can capture in plain
    // text. Plain remember keeps it in memory only (SenderScreen already
    // made this exact change for the link password).
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Account setup",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Sign in ONCE on THIS (owner) phone.\n" +
                "Protected phones are linked automatically later — open\n" +
                "Sender -> Manage devices -> LINK ACCOUNT on each one.\n" +
                "This account authorizes the phones and encrypts media —\n" +
                "keep the password safe.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))

        OutlinedTextField(
            value = email,
            onValueChange = { email = it; error = null },
            label = { Text("Email") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = password,
            onValueChange = { password = it; error = null },
            label = { Text("Password (min 6 characters)") },
            singleLine = true,
            visualTransformation = if (showPassword) VisualTransformation.None
            else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { showPassword = !showPassword }) {
                    Icon(
                        if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = "Toggle password visibility",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))

        Button(
            onClick = {
                if (busy) return@Button
                busy = true
                error = null
                scope.launch {
                    // Audit round (high, shell#15): the await is BOUNDED now.
                    // FirebaseAuthGate.signInOrCreate has no internal timeout
                    // (verified), and on the app's own documented weak/captive
                    // networks a silent hang left the owner on a dead spinner
                    // with no cancel path — busy stayed true forever. 45 s is
                    // generous for the auth round-trip (2-5 s typical); the
                    // honest error hands control back.
                    val outcome = withTimeoutOrNull(45_000L) {
                        app.authGate.signInOrCreate(email, password)
                    }
                    when {
                        outcome == null -> {
                            busy = false
                            error = "Sign-in is taking too long — check your " +
                                "connection and try again."
                        }
                        outcome.isSuccess -> {
                            // Instant effect FIRST: the owner IS signed in —
                            // let them through immediately. The device-doc
                            // re-registration + presence refresh (startupChain
                            // + heartbeat, 30-60 s+ on a slow network) rides
                            // the app scope in the background; the heartbeat
                            // would do it within ~15 min anyway. The old code
                            // awaited presenceTick() BEFORE un-busying, so a
                            // SUCCESSFUL sign-in still showed an inert spinner
                            // for a minute and mid-flow app kills were routine.
                            app.appScope.launch { runCatching { app.presenceTick() } }
                            busy = false
                            onDone()
                        }
                        else -> {
                            busy = false
                            error = outcome.exceptionOrNull()?.message
                                ?: "Sign-in failed — check your connection."
                        }
                    }
                }
            },
            enabled = !busy && email.isNotBlank() && password.length >= 6,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.height(20.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Text("Sign in / Create account")
            }
        }

        error?.let { msg ->
            Spacer(Modifier.height(16.dp))
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "Sign-in failed",
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(msg, color = MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }

        Spacer(Modifier.height(24.dp))
        Text(
            "Why this screen exists: any anonymous user used to be able to " +
                "read and control the database. Now only this account can — " +
                "and its password alone can decrypt the media stored in the " +
                "cloud. Protected (kid) phones never ask for a login: they " +
                "receive this account invisibly when you link them.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
