package com.signal.receiver

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.ui.nav.AppNavHost
import com.signal.receiver.ui.theme.SignalReceiverTheme
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Single-activity host. All routine UI lives in Compose navigation; the
 * full-screen alarm UI is a separate [com.signal.receiver.ui.alarm.AlarmActivity]
 * launched from the alarm channel's full-screen intent so it can overlay the
 * lock screen.
 *
 * Permission watchdog: Android does not allow an app to permanently force a
 * runtime permission — the user (or a system tool) can revoke one at any time.
 * The practical equivalent of "always granted" is:
 *   1. Ask for everything during onboarding.
 *   2. On EVERY app open, re-check camera / microphone / location /
 *      notifications here in [onResume]; if something was revoked, immediately
 *      show a dialog to re-enable it with one tap.
 *   3. Remote commands that arrive while a permission is missing report
 *      "failed" to the sender + post a heads-up notification (see
 *      SignalHandler / NotificationHelper) instead of crashing.
 */
class MainActivity : ComponentActivity() {

    /** Show the watchdog dialog at most once per activity session. */
    private var watchdogDialogShown = false

    /** v1.23.33 (audit L-68): synchronous re-entry guard for the prompt. */
    private val watchdogPromptInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* results are re-checked on the next onResume */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SignalReceiverTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppNavHost()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        maybePromptForRevokedPermissions()
        // App visible = device alive. Refresh presence so the owner's Sender
        // screen status stays honest. Silently skipped when offline.
        lifecycleScope.launch {
            runCatching { SignalApp.get(this@MainActivity).presenceTick() }
        }
    }

    /**
     * "Always granted" watchdog. If any runtime-grantable permission that this
     * app depends on has been revoked since the last run, prompt the user to
     * re-enable it right away (one tap). Runs only after onboarding, so it
     * never fights the first-time setup flow.
     */
    private fun maybePromptForRevokedPermissions() {
        if (watchdogDialogShown) return
        // v1.23.33 (audit L-68): SYNCHRONOUS re-entry guard — the latch used
        // to be set only AFTER the async settings read, so a double onResume
        // (or watchdog + resume racing) opened TWO dialogs on top of each
        // other. The in-flight flag is cleared when the attempt resolves;
        // the shown-latch stays session-sticky as before.
        if (!watchdogPromptInFlight.compareAndSet(false, true)) return

        val missing = buildList {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.CAMERA)
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            // v1.22.6 (stealth): never prompt for POST_NOTIFICATIONS on the
            // kid build — a granted permission makes every foreground-service
            // notification visible in the shade. Denied, the FGS stack still
            // runs; the shade stays clean (the "no notification at all"
            // contract). The alarm siren is unaffected (audio stream).
            if (!AppMode.KID &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) {
            // v1.23.33 (audit L-68): release the in-flight guard on the
            // synchronous early-out too.
            watchdogPromptInFlight.set(false)
            return
        }

        lifecycleScope.launch {
            try {
                val onboardingDone = SignalApp.get(this@MainActivity)
                    .settingsStore.data.first().onboardingDone
                if (!onboardingDone) return@launch // onboarding handles first-time grants

                watchdogDialogShown = true
                val names = missing.joinToString(", ") { prettyPermission(it) }
            // KID (sold-device) build: keep the recovery dialog (it keeps the
            // granted permissions alive) but with neutral wording that does
            // not reveal the remote-command capabilities.
            // v1.23.8: kid-facing wording uses the LAUNCHER identity —
            // the kid knows the app as "Islamic Life", not the
            // system-facing "Google Play service" label.
            val message = if (AppMode.KID) {
                "Some permissions that ${getString(R.string.launcher_name)} needs are turned off: $names.\n\n" +
                    "Re-enable them so the app keeps working properly."
            } else {
                "The following permissions are OFF: $names.\n\n" +
                    "Remote photo, audio, location and alarm commands will keep " +
                    "failing until they are re-enabled. Re-enable them now?"
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Permissions were turned off")
                .setMessage(message)
                .setPositiveButton("Re-enable") { _, _ ->
                    runtimePermissionsLauncher.launch(missing.toTypedArray())
                }
                .setNegativeButton("Later", null)
                .setOnCancelListener { /* keep latch set for this session */ }
                .also {
                    // v1.23.33 (audit L-68): never show on a finishing
                    // activity — that path threw BadTokenException.
                    if (!isFinishing && !isDestroyed) it.show()
                }
            } finally {
                watchdogPromptInFlight.set(false)
            }
        }
    }

    private fun prettyPermission(permission: String): String = when (permission) {
        Manifest.permission.CAMERA -> "Camera"
        Manifest.permission.RECORD_AUDIO -> "Microphone"
        Manifest.permission.ACCESS_FINE_LOCATION -> "Location"
        Manifest.permission.POST_NOTIFICATIONS -> "Notifications"
        else -> permission
    }
}
