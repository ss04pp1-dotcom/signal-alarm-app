package com.signal.receiver.firebase

import android.content.Context
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.storage.SettingsStore
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.tasks.await

/**
 * Manages the FCM registration token: get it, persist it locally, push it to
 * Firestore (under devices/{deviceId}) so the Cloud Function can address this
 * device by deviceId.
 *
 * FCM token lifecycle:
 *  - The token is generated on first call to FirebaseMessaging.getInstance().token
 *    and is stable across app launches and device reboots.
 *  - The token can change (rotated) — the Firebase SDK notifies via
 *    onNewToken() in FcmService. We re-publish when this happens.
 *  - If the user clears app data, the token is regenerated.
 *
 * We never expose the token to anything other than our own Firestore /devices
 * document, secured by rules that only allow self-write.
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
     * @param force if true, bypass the local cache and re-fetch (used after boot).
     */
    suspend fun ensureRegistered(force: Boolean = false): Result<String> = runCatching {
        try {
        val settings = settingsStore.data.first()

        val cached = settings.fcmToken
        val token = if (force || cached.isBlank()) {
            val t = fcm.token.await()
            settingsStore.setFcmToken(t)
            t
        } else {
            cached
        }

        val deviceId = ensureDeviceId(settings.deviceId)
        if (settings.deviceId.isBlank()) settingsStore.setDeviceId(deviceId)

        if (!settings.fcmRegistered || force) {
            val device = DeviceInfo(
                deviceId = deviceId,
                deviceName = settings.deviceName,
                fcmToken = token,
                ownerUid = settings.ownerUid,
            )
            firestoreRepository.registerDevice(device).onFailure {
                Log.w(tag, "Firestore device registration failed: ${it.message}")
                settingsStore.setFcmError("Firestore Error: ${it.message}")
                return@runCatching token
            }
            settingsStore.setFcmRegistered(true)
            settingsStore.setFcmError("")
        }
        token
        } catch(e: Exception) {
            settingsStore.setFcmError(e.message ?: "Error fetching token")
            throw e
        }
    }

    /** Called by FcmService.onNewToken — re-publish. */
    suspend fun onNewToken(token: String) {
        settingsStore.setFcmToken(token)
        settingsStore.setFcmRegistered(false) // force a re-publish
        ensureRegistered(force = true)
    }

    private suspend fun ensureDeviceId(existing: String): String {
        if (existing.isNotBlank()) return existing
        // Derive the id from ANDROID_ID instead of a random UUID. On Android 8+
        // ANDROID_ID is scoped per (device, user, signing key) and SURVIVES app
        // uninstall/reinstall — and since every build signs with the pinned
        // keystore, reinstalling re-registers the SAME Firestore doc instead
        // of creating a duplicate "second phone".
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
