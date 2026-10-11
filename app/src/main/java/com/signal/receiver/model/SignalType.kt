package com.signal.receiver.model

import kotlinx.serialization.Serializable

/**
 * Type of signal the receiver must react to.
 *
 * Serialized as a plain lowercase string on the wire (Firestore + FCM payload)
 * so it round-trips cleanly with the Cloud Function that writes Firestore.
 */
@Serializable
enum class SignalType {
    message,   // Show notification (and optionally full-screen message UI).
    alarm,     // Start alarm engine + show full-screen alarm UI.
    both,
    stop, location_start, location_stop, record_audio, snapshot, screenshot;      // Start alarm engine + show full-screen alarm UI that also displays the message.

    val wire: String get() = name.lowercase()

    companion object {
        /** Parse, returning null for any unrecognized value (defensive against tampering). */
        fun fromWire(value: String?): SignalType? =
            value?.lowercase()?.let { v -> entries.firstOrNull { it.wire == v } }
    }
}
