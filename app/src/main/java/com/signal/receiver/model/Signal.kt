package com.signal.receiver.model

import kotlinx.serialization.Serializable

/**
 * A normalized in-memory representation of an incoming signal.
 *
 * Created either from an FCM data payload (FcmService) or from a Firestore
 * document snapshot (FirestoreRepository / history replay). The wire fields
 * are deliberately small so the payload fits inside an FCM data message and so
 * the Cloud Function can validate it cheaply.
 *
 * IMPORTANT: `signalId` MUST be unique per logical signal. We use it to
 * deduplicate (FCM occasionally delivers a message more than once, especially
 * under high latency / retry paths).
 */
@Serializable
data class Signal(
    val signalId: String,
    val type: SignalType,
    val title: String,
    val message: String,
    val sender: String? = null,
    val createdAt: Long,         // epoch millis (server time preferred)
    val targetDeviceId: String, // the device this signal is addressed to
    val status: SignalStatus = SignalStatus.received,
    val receivedAt: Long = System.currentTimeMillis(),
) {
    /** True if this signal is older than [Constants.SIGNAL_TTL_MS]. */
    fun isExpired(now: Long = System.currentTimeMillis()): Boolean =
        now - createdAt > com.signal.receiver.util.Constants.SIGNAL_TTL_MS

    /** Short human label for the type. */
    val typeLabel: String get() = when (type) {
        SignalType.message -> "Message"
        SignalType.alarm -> "Alarm"
        SignalType.both -> "Message + Alarm"
        SignalType.stop -> "Stop"
        SignalType.account_link -> "Account link"
        SignalType.wake_nudge -> "Wake nudge"
        else -> type.name
    }
}

@Serializable
enum class SignalStatus { sent, delivered, received, expired, failed, duplicate, stopped }
