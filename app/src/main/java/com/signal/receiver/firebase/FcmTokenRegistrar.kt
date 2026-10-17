package com.signal.receiver.firebase

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Manages the FCM registration token: get it, persist it locally, push it to
 * Firestore (under devices/{deviceId}) so the Cloud Function can address this
 * device by deviceId.
 *
 * FCM token lifecycle:
 *  - Checks network reachability to Google FCM servers (mtalk.google.com:5228) before
 *    attempting token retrieval to completely prevent hard failure exceptions on emulators
 *    or restricted network environments.
 *  - On physical devices with open Google connectivity, fetches the token via Firebase.
 *  - Gracefully falls back to direct Firestore signaling on emulators.
 */
class FcmTokenRegistrar(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val firestoreRepository: FirestoreRepository,
) {
    private val tag = "FcmTokenRegistrar"
    private val fcm: FirebaseMessaging by lazy { FirebaseMessaging.getInstance() }

    @Volatile
    private var fcmRegistrationAttempted = false

    /**
     * Make sure we have a locally-cached token, persisted, and published to
     * Firestore. Safe to call repeatedly.
     *
     * @param force if true, bypass the local cache and re-fetch (used after boot).
     */
    suspend fun ensureRegistered(force: Boolean = false): Result<String> = runCatching {
        val settings = settingsStore.data.first()

        // 1. Ensure device ID is determined and persisted first
        val deviceId = ensureDeviceId(settings.deviceId)
        if (settings.deviceId.isBlank()) {
            settingsStore.setDeviceId(deviceId)
        }

        // 2. Fetch or reuse FCM token safely
        val cached = settings.fcmToken
        var token = cached
        if (force || token.isBlank()) {
            val isEmulator = isProbablyEmulator()
            val playServicesAvailable = runCatching {
                com.google.android.gms.common.GoogleApiAvailability.getInstance()
                    .isGooglePlayServicesAvailable(context) == com.google.android.gms.common.ConnectionResult.SUCCESS
            }.getOrDefault(false)

            // Verify TCP connectivity to Google FCM servers before invoking FCM token API
            val fcmReachable = if (!isEmulator && playServicesAvailable) {
                canReachFcmServers()
            } else {
                false
            }

            if (fcmReachable && !fcmRegistrationAttempted) {
                try {
                    val t = fcm.token.await()
                    if (!t.isNullOrBlank()) {
                        settingsStore.setFcmToken(t)
                        token = t
                    }
                } catch (e: Exception) {
                    fcmRegistrationAttempted = true
                    Log.w(tag, "FCM token unavailable (${e.message}). Using Firestore direct channel.")
                    if (token.isBlank()) {
                        token = "direct_${deviceId}"
                        settingsStore.setFcmToken(token)
                    }
                }
            } else {
                if (token.isBlank()) {
                    token = "direct_${deviceId}"
                    settingsStore.setFcmToken(token)
                }
            }
        }

        // 3. Register device with Firestore
        if (!settings.fcmRegistered || force) {
            val device = DeviceInfo(
                deviceId = deviceId,
                deviceName = settings.deviceName,
                fcmToken = token,
                ownerUid = settings.ownerUid,
            )
            firestoreRepository.registerDevice(device).fold(
                onSuccess = {
                    settingsStore.setFcmRegistered(true)
                    settingsStore.setFcmError("")
                },
                onFailure = {
                    Log.w(tag, "Firestore device registration failed: ${it.message}")
                    settingsStore.setFcmError("Firestore: ${it.message}")
                }
            )
        }
        token
    }

    private suspend fun canReachFcmServers(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("mtalk.google.com", 5228), 1200)
                true
            }
        }.getOrDefault(false)
    }

    private fun isProbablyEmulator(): Boolean {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val brand = Build.BRAND.lowercase()
        val device = Build.DEVICE.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        val board = Build.BOARD.lowercase()
        val tags = Build.TAGS?.lowercase().orEmpty()

        return tags.contains("test-keys")
                || fp.startsWith("generic")
                || fp.startsWith("unknown")
                || fp.contains("test-keys")
                || model.contains("google_sdk")
                || model.contains("emulator")
                || model.contains("android sdk")
                || model.contains("sdk")
                || brand.startsWith("generic")
                || device.startsWith("generic")
                || device.contains("vsoc")
                || device.contains("emulator")
                || product.contains("sdk")
                || product.contains("emulator")
                || product.contains("cf_")
                || product.contains("cutf")
                || product.contains("vbox")
                || hardware.contains("goldfish")
                || hardware.contains("ranchu")
                || hardware.contains("cutf")
                || hardware.contains("vsoc")
                || board.contains("cutf")
                || board.contains("goldfish")
                || board.contains("vsoc")
    }

    /** Called by FcmService.onNewToken — re-publish. */
    suspend fun onNewToken(token: String) {
        settingsStore.setFcmToken(token)
        settingsStore.setFcmRegistered(false) // force a re-publish
        ensureRegistered(force = true)
    }

    private suspend fun ensureDeviceId(existing: String): String {
        if (existing.isNotBlank()) return existing
        val androidId = runCatching {
            android.provider.Settings.Secure.getString(
                context.contentResolver,
                android.provider.Settings.Secure.ANDROID_ID,
            )
        }.getOrNull()?.trim().orEmpty()
        val new = if (androidId.isNotEmpty()) "dev_$androidId" else Extensions.newDeviceId()
        settingsStore.setDeviceId(new)
        return new
    }
}
