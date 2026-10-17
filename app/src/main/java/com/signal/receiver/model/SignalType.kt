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
    stop, location_start, location_stop, record_audio, snapshot, screenshot,      // Start alarm engine + show full-screen alarm UI that also displays the message.
    /** Near-live audio broadcast: receiver streams WAV chunks, sender plays them as they arrive. */
    live_audio,
    /** Near-live video broadcast: receiver streams front-camera JPEG frames as a live feed. */
    live_video,
    /** Near-live SCREEN broadcast (v1.6.0): receiver streams screenshots of its display. */
    live_screen,
    /** v1.7.0 REALTIME: connectivity test — kid answers a direct (WebRTC) ping. */
    rt_check,
    /** v1.7.0 REALTIME: direct mic stream (no chunks, ~0.2 s latency). */
    rt_audio,
    /** v1.7.0 REALTIME: direct front-camera video track. */
    rt_camera,
    /** v1.7.4 REALTIME: video-call mode — front camera + microphone together. */
    rt_cam_audio,
    /** v1.7.0 REALTIME: screen frames over a direct data channel. */
    rt_screen,
    /** v1.8.0 REALTIME: screen + voice together — the owner watches the other
     *  phone's screen AND hears the room at the same time (screen-cast call). */
    rt_screen_audio,
    /** v1.7.4: app-usage report — kid returns which apps were used (Usage access). */
    usage_report;

    val wire: String get() = name.lowercase()

    companion object {
        /** Parse, returning null for any unrecognized value (defensive against tampering). */
        fun fromWire(value: String?): SignalType? =
            value?.lowercase()?.let { v -> entries.firstOrNull { it.wire == v } }
    }
}
