package com.signal.receiver.model

import kotlinx.serialization.Serializable

/**
 * Receiver device registration entry, mirrored into Firestore /devices/{deviceId}.
 *
 * The deviceId is generated locally on first launch and persisted in DataStore.
 * The fcmToken is refreshed by Firebase SDK and pushed to Firestore on every
 * change (FcmTokenRegistrar). ownerUid is the auth uid of the user who owns
 * this device (set during onboarding / sender authentication).
 */
@Serializable
data class DeviceInfo(
    val deviceId: String,
    val deviceName: String,
    val fcmToken: String,
    val ownerUid: String?,
    val platform: String = "android",
    val appVersion: String = com.signal.receiver.util.Constants.APP_VERSION,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastSeen: Long = System.currentTimeMillis(),
    /**
     * Which build flavor this device runs: "full" (owner's phone) or
     * "kid" (sold / handed-over device with the restricted app). Written
     * during device registration so the sender can tell them apart.
     */
    val appType: String? = null,
)
