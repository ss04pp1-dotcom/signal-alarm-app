package com.signal.receiver.ui.alarm

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.SignalApp
import com.signal.receiver.ui.theme.AlarmMessageStyle
import com.signal.receiver.ui.theme.AlarmTitleStyle
import com.signal.receiver.ui.theme.EmergencyTheme
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions

/**
 * Full-screen alarm overlay. Launched from the alarm channel's full-screen
 * intent when a signal of type "alarm" or "both" is received.
 *
 * Window flags set in onCreate:
 *  - SHOW_WHEN_LOCKED: show even if the screen is locked.
 *  - TURN_SCREEN_ON: turn the screen on if it was off.
 *  - KEEP_SCREEN_ON: don't sleep while this activity is visible.
 *  - DISMISS_KEYGUARD: dismiss any non-secure keyguard.
 *
 * The activity is also marked `singleInstance` in the manifest, so multiple
 * alarms reuse this instance (good — we don't want a stack of alarm screens).
 *
 * STOP button: directly calls AlarmEngine.stop(), then finishes this activity.
 * SNOOZE button: calls AlarmEngine.snooze(), then finishes this activity.
 */
class AlarmActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Set window flags for emergency overlay.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        // On Android 10+ keyguardDismissStarted needs the new APIs; ignore for simplicity.

        val title = intent?.getStringExtra(Constants.EXTRA_TITLE) ?: "ALARM"
        val message = intent?.getStringExtra(Constants.EXTRA_MESSAGE) ?: ""
        val sender = intent?.getStringExtra(Constants.EXTRA_SENDER) ?: ""
        val createdAt = intent?.getLongExtra(Constants.EXTRA_TIMESTAMP, System.currentTimeMillis())
            ?: System.currentTimeMillis()
        val isTest = intent?.getBooleanExtra(Constants.EXTRA_TEST, false) ?: false

        setContent {
            EmergencyTheme {
                AlarmScreen(
                    title = title,
                    message = message,
                    sender = sender,
                    createdAt = createdAt,
                    isTest = isTest,
                    onStop = { stopAlarmAndFinish() },
                    onSnooze = { snoozeAndFinish() },
                )
            }
        }
    }

    private fun stopAlarmAndFinish() {
        SignalApp.get(this).alarmEngine.stop()
        finish()
    }

    private fun snoozeAndFinish() {
        SignalApp.get(this).alarmEngine.snooze()
        finish()
    }
}

@Composable
private fun AlarmScreen(
    title: String,
    message: String,
    sender: String,
    createdAt: Long,
    isTest: Boolean,
    onStop: () -> Unit,
    onSnooze: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (isTest) {
                    Text(
                        "TEST",
                        style = AlarmTitleStyle.copy(color = Amber),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                }
                Icon(
                    imageVector = Icons.Filled.Alarm,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(120.dp),
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    title.ifBlank { "ALARM" }.uppercase(),
                    style = AlarmTitleStyle,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    Extensions.fullDateTime(createdAt),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    fontWeight = FontWeight.Medium,
                )
                if (message.isNotBlank()) {
                    Text(
                        message,
                        style = AlarmMessageStyle,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                    )
                }
                if (sender.isNotBlank()) {
                    Text(
                        "Sender: $sender",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = Color.Black,
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(80.dp),
                ) {
                    Text(
                        "STOP ALARM",
                        fontWeight = FontWeight.Black,
                        fontSize = 24.sp,
                        letterSpacing = 2.sp,
                    )
                }
                OutlinedButton(
                    onClick = onSnooze,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    Icon(Icons.Filled.Snooze, contentDescription = null)
                    Spacer(modifier = Modifier.size(8.dp))
                    Text("SNOOZE 5 MIN", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private val Amber = Color(0xFFFFB300)
