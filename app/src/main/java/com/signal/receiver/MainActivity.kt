package com.signal.receiver

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.signal.receiver.ui.nav.AppNavHost
import com.signal.receiver.ui.theme.SignalReceiverTheme

/**
 * Single-activity host. All routine UI lives in Compose navigation; the
 * full-screen alarm UI is a separate [com.signal.receiver.ui.alarm.AlarmActivity]
 * launched from the alarm channel's full-screen intent so it can overlay the
 * lock screen.
 */
class MainActivity : ComponentActivity() {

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
}
