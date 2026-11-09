package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object AmbientAudio {
    // --- Ambient audio recording ---
    const val AUDIO_DURATION_MIN_SEC = 5
    const val AUDIO_DURATION_MAX_SEC = 300      // AMR-NB ≈ 1 KB/s → ~400 KB base64, safely under the 1 MB doc limit
    const val AUDIO_DURATION_DEFAULT_SEC = 10
    const val DIR_PENDING_AUDIO = "pending_audio"
    const val WORK_NAME_PENDING_AUDIO = "pending_audio_upload"
}
