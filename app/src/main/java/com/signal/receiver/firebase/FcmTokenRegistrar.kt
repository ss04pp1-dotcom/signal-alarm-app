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

    /**
     * Make sure we have a locally-cached token, persisted, and published to
     * Firestore. Safe to call repeatedly.
     *
     * v1.18.0 (audit N1) — the "direct_" placeholder rules:
     *   - It is kept ONLY inside the local settings (marks "real token
     *     still missing — retry every pass").
     *   - It is NEVER published to the device doc anymore: the doc gets an
     *     EMPTY fcmToken instead, which both push backends already treat as
     *     "deferred" (202, left for catch-up). The old behavior published the
     *     dead placeholder FOREVER, and every heartbeat re-published it right
     *     after the backends cleared it.
     *   - A failed real fetch no longer sets a PERMANENT latch: the next
     *     presenceTick (~15 min) retries, so a phone that missed Google at
     *     install time recovers by itself.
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

        // 2. Fetch or reuse FCM token safely.
        //    A "direct_" placeholder means the REAL FCM token was never
        //    obtained (emulator, or a slow-network moment at install time).
        //    Retry the real fetch on EVERY pass — a real phone recovers the
        //    instant-push channel as soon as the network allows it, while an
        //    emulator quietly stays on the placeholder forever.
        val cached = settings.fcmToken
        var token = cached
        val needsRealToken = force || token.isBlank() || token.startsWith("direct_")
        if (needsRealToken) {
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

            if (fcmReachable) {
                // v1.18.0 (N1): no permanent latch — one failure just means
                // "try again on the next pass" (presenceTick every ~15 min).
                try {
                    val t = fcm.token.await()
                    if (!t.isNullOrBlank()) {
                        settingsStore.setFcmToken(t)
                        token = t
                    }
                } catch (e: Exception) {
                    Log.w(tag, "FCM token fetch failed this pass (${e.message}) — retrying next heartbeat.")
                    if (token.isBlank()) {
                        token = "direct_${deviceId}"
                        settingsStore.setFcmToken(token)
                    }
                }
            } else {
                // Not reachable RIGHT NOW (or emulator): keep the internal
                // placeholder marker and retry next pass.
                if (token.isBlank()) {
                    token = "direct_${deviceId}"
                    settingsStore.setFcmToken(token)
                }
            }
        }

        // 3. Register device with Firestore.
        //    Also re-publish whenever the token CHANGED in this pass — the
        //    placeholder→real transition (or a rotation) must reach the
        //    device doc, or the push backends would keep addressing a dead
        //    token while the phone believes itself fully registered.
        val tokenChanged = token != settings.fcmToken
        if (!settings.fcmRegistered || force || tokenChanged) {
            // v1.18.0 (N1): publish the SAFE value — a "direct_…" placeholder
            // is dead by definition (it was never issued by Google); writing
            // it to the doc made every push fail against it and the
            // dead-token-clearing backends fight the heartbeat in a loop.
            // An empty fcmToken is the designed "no token yet" state.
            val publishToken = if (token.startsWith("direct_")) "" else token
            val device = DeviceInfo(
                deviceId = deviceId,
                deviceName = settings.deviceName,
                fcmToken = publishToken,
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
                // 2.5 s: 1.2 s was too tight for 2G/3G handshakes (DNS + TCP
                // can take 2+ s on slow mobile networks) — a false negative
                // here needlessly delayed the real-token recovery.
                socket.connect(InetSocketAddress("mtalk.google.com", 5228), 2_500)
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
