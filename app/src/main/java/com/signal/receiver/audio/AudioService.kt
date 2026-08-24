package com.signal.receiver.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.os.Build
import android.util.Base64
import android.util.Log
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.signal.receiver.R
import com.signal.receiver.SignalApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class AudioService : LifecycleService() {
    private val TAG = "AudioService"
    private var recorder: MediaRecorder? = null
    private var isRecording = false
    private lateinit var tempFile: File

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val signalId = intent?.getStringExtra("signalId")
        if (signalId == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(2002, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(2002, buildNotification())
        }
        startRecording(signalId)
        
        return START_NOT_STICKY
    }

    private fun startRecording(signalId: String) {
        if (isRecording) return
        
        tempFile = File(cacheDir, "record_${System.currentTimeMillis()}.3gp")
        
        recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder?.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                setOutputFile(tempFile.absolutePath)
                prepare()
                start()
            }
            isRecording = true
            
            // Record for 10 seconds then upload
            lifecycleScope.launch(Dispatchers.IO) {
                delay(10000)
                stopAndUpload(signalId)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording", e)
            stopSelf()
        }
    }

    private suspend fun stopAndUpload(signalId: String) {
        if (!isRecording) return
        try {
            recorder?.stop()
            recorder?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping recorder", e)
        }
        recorder = null
        isRecording = false

        if (tempFile.exists()) {
            try {
                val bytes = tempFile.readBytes()
                val base64 = Base64.encodeToString(bytes, Base64.DEFAULT)
                Log.d(TAG, "Uploading audio of size ${bytes.size} bytes for signal $signalId")
                
                val app = application as SignalApp
                app.firestoreRepository.updateSignalAudio(signalId, base64)
                
                tempFile.delete()
            } catch (e: Exception) {
                Log.e(TAG, "Error uploading audio", e)
            }
        }
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isRecording) {
            try {
                recorder?.stop()
                recorder?.release()
            } catch(e: Exception) {}
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "audio_recording",
                "Audio Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Recording ambient audio remotely"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification() = NotificationCompat.Builder(this, "audio_recording")
        .setContentTitle("Security Feature Active")
        .setContentText("Mic is in use...")
        .setSmallIcon(R.drawable.ic_launcher_foreground)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .build()
}
