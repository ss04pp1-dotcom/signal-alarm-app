package com.signal.receiver.ui.alarm

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Message
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signal.receiver.SignalApp
import com.signal.receiver.ui.theme.EmergencyTheme
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

class AlarmActivity : ComponentActivity() {

    // v1.22.3 (audit correctness): this activity is singleInstance, so a
    // SECOND alarm arriving while the screen is already up is delivered
    // through onNewIntent — which was never overridden: the new alarm's
    // title / message were dropped and the screen kept showing the OLD
    // content. The content is now observable state that BOTH entry points
    // refresh.
    private val alarmTitle = mutableStateOf("Urgent Alert")
    private val alarmMessage = mutableStateOf("")
    private val alarmType = mutableStateOf("alarm")
    private val alarmIsTest = mutableStateOf(false)

    // v1.22.26 (kid stop): true when AlarmService launched this screen on a
    // KID build as the on-device STOP UI — no snooze, back gesture stops.
    private val alarmIsKidStop = mutableStateOf(false)

    private fun applyAlarmIntent(intent: Intent?) {
        alarmTitle.value = intent?.getStringExtra(Constants.EXTRA_TITLE) ?: "Urgent Alert"
        alarmMessage.value = intent?.getStringExtra(Constants.EXTRA_MESSAGE) ?: ""
        alarmType.value = intent?.getStringExtra(Constants.EXTRA_SIGNAL_TYPE) ?: "alarm"
        alarmIsTest.value = intent?.getBooleanExtra(Constants.EXTRA_TEST, false) ?: false
        alarmIsKidStop.value = intent?.getBooleanExtra(Constants.EXTRA_KID_STOP_UI, false) ?: false
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // singleInstance re-delivery — refresh the on-screen alarm.
        setIntent(intent)
        applyAlarmIntent(intent)
    }

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Constants.ACTION_ALARM_STOPPED) {
                finish()
            }
        }
    }

    // v1.22.26 (kid stop): registered for the whole lifetime (was onStart /
    // onStop) — a KID-build screen the holder backgrounded with HOME must
    // still close itself when the siren ends (owner's remote STOP or the
    // 5-minute auto-stop), instead of sitting in its excluded-from-recents
    // task showing a stale "ringing" UI it can no longer reach.
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ContextCompat.registerReceiver(
            this, stopReceiver, IntentFilter(Constants.ACTION_ALARM_STOPPED), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        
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

        applyAlarmIntent(intent)

        // v1.23.33 (audit M-36): KEEP_SCREEN_ON on EVERY path — the API 27+
        // branch relied on setTurnScreenOn alone, so the display could time
        // out MID-SIREN (the legacy branch always kept it on). Reaching STOP
        // then needed power + unlock with the siren still blaring.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            EmergencyTheme {
                AlarmScreen(
                    title = alarmTitle.value,
                    message = alarmMessage.value,
                    type = alarmType.value,
                    isTest = alarmIsTest.value,
                    isKidStop = alarmIsKidStop.value,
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
        // v1.23.44 (trio audit AL-5): hand the screen's alarm payload to the
        // engine so a COLD-service snooze re-fires THIS alarm (id / title /
        // message / TEST marker) instead of a generic empty-id "ALARM".
        SignalApp.get(this).alarmEngine.snooze(intent)
        finish()
    }

    override fun onDestroy() {
        // v1.22.26: receiver is registered in onCreate for the lifetime —
        // runCatching so a double-unregister path can never crash the exit.
        runCatching { unregisterReceiver(stopReceiver) }
        super.onDestroy()
    }
}

@Composable
private fun AlarmScreen(
    title: String,
    message: String,
    type: String,
    isTest: Boolean,
    isKidStop: Boolean,
    onStop: () -> Unit,
    onSnooze: () -> Unit,
) {
    val isMessageOnly = type == "message"
    // v1.22.26 (kid stop): on the kid stop UI the back gesture IS stop — a
    // dismissed screen must never strand a ringing siren the holder can no
    // longer reach (the activity is excluded from recents, and on Android
    // 13+ there is no notification to reopen it from).
    // v1.23.33 (audit L-42): the OWNER build used to let back simply
    // finish() while the siren kept ringing somewhere behind it — the same
    // stranded-siren hazard the kid path already guards against. Back =
    // stop on every ringing path now.
    // v1.23.42 (owner request "kono vabe stop button kete gele alarm o
    // bondho hoye jabe"): REVERSED for the KID stop UI — the holder was
    // silencing the alarm by pressing back, which made the whole point of
    // the alarm (ring until acknowledged) defeatable in one tap. The siren
    // now survives EVERY dismissal of this screen, and AlarmService's
    // relaunch ladder (startKidStopUiLoop) brings the screen back within
    // ~2 s while it rings — the stranded-siren concern that justified
    // back=stop is covered structurally now. So on the kid UI back is
    // SWALLOWED: the only ways out are the STOP button, the owner's remote
    // STOP, or the 5-minute auto-stop. The OWNER path keeps back=stop
    // (v1.23.33 L-42): the owner's own phone always has the notification
    // to fall back to, and the owner is the one who armed the alarm.
    BackHandler(enabled = !isMessageOnly) {
        // v1.23.42: on the KID stop UI back is swallowed — see the note
        // above; only the owner path keeps back = stop.
        if (!isKidStop) onStop()
    }
    val bgColor = if (isMessageOnly) Color(0xFF0A101A) else Color(0xFF1A0A0A)
    val accentColor = if (isMessageOnly) Color(0xFF1976D2) else Color(0xFFD32F2F)
    val glowColor = accentColor.copy(alpha = 0.15f)
    
    val timeFormat = SimpleDateFormat("hh:mm:ss a", Locale.getDefault())
    // v1.23.33 (audit L-44): a live 1 s ticker — the clock used to freeze
    // at the first composition and showed the START time all alarm long.
    val currentTime by androidx.compose.runtime.produceState(timeFormat.format(Date())) {
        while (true) {
            kotlinx.coroutines.delay(1_000L)
            value = timeFormat.format(Date())
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0A0D14), // Main dark background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (isTest) {
                Text(
                    text = "TEST MODE",
                    color = Color(0xFFFFB300),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 16.dp)
                )
            }
            
            // Main Card Body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(bgColor, shape = RoundedCornerShape(24.dp))
                    .border(1.dp, accentColor.copy(alpha = 0.4f), RoundedCornerShape(24.dp))
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Glowing Icon Placeholder
                Box(
                    modifier = Modifier
                        .size(110.dp)
                        .background(glowColor, shape = CircleShape)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isMessageOnly) Icons.Default.Message else Icons.Default.Notifications,
                        contentDescription = "Alert Icon",
                        tint = accentColor,
                        modifier = Modifier.size(54.dp)
                    )
                }

                Spacer(modifier = Modifier.height(28.dp))

                Text(
                    text = if (isMessageOnly) "MESSAGE" else "ALARM",
                    color = accentColor,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 2.sp
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = title.ifEmpty { if(isMessageOnly) "Message" else "Alarm" },
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )

                if (message.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = message,
                        color = Color.LightGray,
                        fontSize = 16.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 24.sp
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                
                Text(
                    text = currentTime,
                    color = Color.White.copy(alpha = 0.7f),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium
                )

                Spacer(modifier = Modifier.height(40.dp))

                // Stop / OK Button
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(containerColor = accentColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text(
                        // v1.23.44 (trio audit AL-6, the K-4 family): the KID
                        // stop-UI button was English ("■ STOP ALARM") on a
                        // screen the Bengali-speaking holder must be able to
                        // act on instantly while the siren blares. Kid stop
                        // path gets Bengali; the owner build keeps its label.
                        text = when {
                            isMessageOnly -> "OK"
                            isKidStop -> "■ অ্যালার্ম বন্ধ করুন"
                            else -> "■ STOP ALARM"
                        },
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }

                // Snooze Button (owner/full builds only — the kid never
                // gets to re-arm the siren; v1.22.26)
                if (!isMessageOnly && !isKidStop) {
                    Spacer(modifier = Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onSnooze,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                        border = BorderStroke(1.dp, Color(0xFF333333)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(56.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("⏰ SNOOZE (5 MIN)", fontSize = 16.sp)
                    }
                }
            }
        }
    }
}
