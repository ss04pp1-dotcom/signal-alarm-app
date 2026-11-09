package com.signal.receiver.util

/**
 * v1.23.33 (audit M-61, cosmetic phase): this domain object was split out
 * of the 515-line Constants god-file — same package, same values, single
 * source of truth per feature domain. `Constants` keeps the cross-cutting
 * wire protocol + app shell; feature constants live next to their domain.
 */
object NotifBuffer {
    // --- v1.9.0 Notification listener buffer (kid side) ---
    /** On-disk ring buffer of captured notifications: newest 300 kept, older
     *  than 48 h dropped on every write. Feeds the remote NOTIFICATIONS
     *  report; nothing is uploaded live. */
    const val DIR_NOTIF_BUFFER = "notif_buffer"
    const val FILE_NOTIF_BUFFER = "buffer.json"
    const val NOTIF_BUFFER_MAX = 300
    const val NOTIF_BUFFER_TTL_MS = 48 * 60 * 60 * 1000L
    const val NOTIF_TITLE_MAX_CHARS = 120
    const val NOTIF_TEXT_MAX_CHARS = 400
}
