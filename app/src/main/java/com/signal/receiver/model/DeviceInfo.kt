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
    /**
     * v1.8.0 permission health snapshot — refreshed with every heartbeat
     * (merge-set into the same device doc). Lets the owner's phone see, from
     * a distance, exactly which of the phone's grants went missing (OEM ROMs
     * love silently resetting them after an update), e.g.:
     *   overlay / battery / notifications / usage / accessibility /
     *   exactAlarms / deviceAdmin -> Boolean.
     * Null = the phone runs an older app version that does not report yet.
     */
    val perm: Map<String, Boolean>? = null,
    /**
     * v1.9.0 phone status (refreshed with every heartbeat): battery percent,
     * charging flag, network kind ("wifi" | "mobile" | "none") and the WiFi
     * name when readable. Nulls = older app version on that phone.
     */
    val batteryPct: Int? = null,
    val charging: Boolean? = null,
    val net: String? = null,
    val wifiSsid: String? = null,
    /**
     * v1.9.0 location breadcrumbs — the last ~10 h of periodic points
     * (newest LAST) appended by that phone's heartbeat. Null/empty = no
     * location permission on that phone or an older app version.
     */
    val crumbs: List<Crumb>? = null,
) {
    /**
     * One periodic location history point. Kept as a nested type so the
     * Firestore parsing (map -> data class) lives next to the definition.
     */
    @kotlinx.serialization.Serializable
    data class Crumb(val lat: Double, val lng: Double, val ts: Long)
}
