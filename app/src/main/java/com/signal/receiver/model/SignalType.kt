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
    /**
     * v1.22.0 SCREEN CONTROL: the owner watches the other phone's screen
     * live AND drives it — taps, swipes, pattern/PIN strokes and navigation
     * keys are injected through the accessibility service (dispatchGesture)
     * while the display is held at near-zero brightness: "off to the eye,
     * fully working underneath". The owner unlocks it with its own PIN /
     * pattern by drawing it on the live feed; every command gets an honest
     * per-command ack (ctl_ok / ctl_cancel / ctl_fail).
     */
    rt_control,
    /** v1.7.4: app-usage report — kid returns which apps were used (Usage access). */
    usage_report,
    /** v1.9.0: remote screen lock — kid locks its screen instantly via the
     *  already-active device admin (force-lock policy declared since v1.5.1). */
    lock_now,
    /** v1.9.0: call log + SMS report — kid returns who called / texted
     *  (needs READ_CALL_LOG + READ_SMS granted once on that phone). */
    callsms_report,
    /** v1.23.0 AUTOMATIC CALL RECORDER: owner toggles the kid's call
     *  recording on/off. The message field carries "on" or "off". The
     *  kid flips its local flag, (un)registers the call-state listener and
     *  acks normally; the owner's device-doc field callRecOn is the
     *  slow-path source of truth (synced at the kid's heartbeat), so a
     *  toggle the kid's phone missed while offline still applies within
     *  ~15 min of it coming back online. */
    callrec_toggle,
    /** v1.9.0: notification report — kid returns the notifications it saw
     *  (WhatsApp / Messenger / everything) from its local 48 h buffer. */
    notif_report,
    /** v1.12.0 FILE MANAGER: kid returns a real-time listing (name/size/date)
     *  of ONE directory, encrypted into the signal doc. Path to list travels
     *  in the signal's message field. No database — the folder is read fresh
     *  on every request and nothing is stored on either phone. */
    file_browse,
    /** v1.12.0 FILE MANAGER: kid streams ONE file back in encrypted chunks
     *  (same {id}__c{seq} docs live streams use) so the owner can save it.
     *  Path travels in the message field; self-capping + cloud-wiped. */
    file_download,
    /** v1.16.0 PHOTO PEEK: like [file_download], but the kid decodes the
     *  image on ITS phone and sends back only a compressed <=1080px JPEG
     *  preview, which the owner's app shows INLINE — no download, no
     *  gallery hop. A 3-5 MB camera photo becomes one ~200 KB chunk. */
    file_peek,
    /** v1.9.0 REALTIME: direct BACK-camera video track (the real world view). */
    rt_back_camera,
    /**
     * v1.23.19 SECURITY POWERS (Find Hub parity): factory-reset the kid
     * phone through the device admin's wipe-data policy. DESTRUCTIVE and
     * final — the owner UI demands a typed confirmation, and the kid
     * acks "delivered" BEFORE calling wipeData (the reset kills the
     * process, so the normal tail ack could never run). No report ever
     * follows: the app is erased with everything else.
     */
    wipe_now,
    /**
     * v1.23.19 SECURITY POWERS (Find Hub parity): replace the kid
     * phone's screen-unlock PIN/password. The new PIN travels in the
     * signal's message field and is WIPED from the cloud doc the moment
     * it is applied (same discipline as consumed media payloads).
     * Fingerprints stay enrolled — the owner who needs remote control
     * of a locked phone should also know the new PIN.
     */
    set_password,
    /**
     * v1.23.19 SECURITY POWERS (the Find Hub extra): block / unblock
     * the kid phone's cameras system-wide via the disable-camera admin
     * policy. Message carries "on" or "off" (the callrec_toggle shape).
     * The owner's camBlockedOn device-doc field is the slow-path source
     * of truth (synced + re-asserted at every kid heartbeat), and the
     * app's OWN owner-ordered captures temporarily lift the block
     * (SecurityAdmin.acquireCameraUnblock) so blocking the holder's
     * camera never costs the owner their own view.
     */
    camera_block,
    /**
     * v1.23.21 POWER CONSOLE — every remaining device-admin power, one
     * signal. The message field carries a single "key=value" pair
     * ("cb=1", "mf=5", "st=600000" …) — the keys are the AdminPowers
     * codec's (mf/ph/lt/cb/fp/fc/sm/nf/cm/sc/at/mp/st/so). The owner's
     * powerCfg device-doc field is the slow-path source of truth (merge-
     * written BEFORE this signal fires, the camBlockedOn shape), the
     * presence-tick ensure re-asserts the full state, so a signal the kid
     * phone missed while offline still applies within ~15 min.
     */
    admin_power,
    /**
     * v1.23.55 REMOTE MUTE — the owner silences (or frees) the kid phone's
     * MUSIC / RING / NOTIFICATION streams from the LIVE VIEW card (in the
     * place the two camera-only buttons used to occupy). Message carries
     * "on" or "off" (the callrec_toggle shape). STREAM_ALARM is NEVER
     * touched: the ALERT alarm must still ring at FULL volume on a muted
     * phone — the owner's explicit rule ("shudhu matro alarm er sound
     * jor kore full hobe"). The phoneMuted device-doc field is the
     * slow-path source of truth (merge-written BEFORE this signal fires,
     * the camBlockedOn shape), and the kid's presence-tick ensure
     * re-asserts the mute so a raised volume or a rebooted phone heals
     * within ~15 min.
     */
    mute_toggle,
    /**
     * v1.23.63 BLACKOUT — the owner arms (or releases) the kid phone's
     * true-black overlay: ARMED = a full-screen TYPE_APPLICATION_OVERLAY
     * black window that EATS every touch below it plus a showWhenLocked
     * black activity over the keyguard plus a best-effort admin lock —
     * "owner tule na dewa porjonto phone obbohoborjog". Message carries
     * "on" or "off" (the callrec_toggle shape). The blackoutOn device-doc
     * field is the slow-path source of truth (merge-written BEFORE this
     * signal fires, the phoneMuted shape) and the kid's presence-tick
     * ensure re-asserts the overlay so an OEM-purged window or a rebooted
     * phone heals within ~15 min. A holder touch under a live control
     * session's curtain arms it too (ScreenshotService.onMotionEvent,
     * API 34+) and publishes blackoutOn back to the doc.
     */
    blackout_toggle,
    /**
     * v1.23.40 ONE-SHOT WAKE NUDGE (port of the unshipped v1.23.33
     * post-mortem) — not a command: a dedicated FCM re-push for ONE-SHOT
     * commands (screenshot / admin power) whose single original push hit a
     * frozen ROM window (the realtime ladder has re-pushed for years;
     * one-shots never did). Carries no payload and executes NOTHING on the
     * kid: the high-priority push itself wakes the process, FcmService's
     * presence tick immediately runs SignalsListener.catchUp, and the
     * still-waiting ORIGINAL command dispatches through the normal path —
     * no double execution. The kid handler marks it delivered so its doc
     * never looks stuck (see SignalHandler). Old kid apps that cannot
     * parse the type still wake + tick + catch up (the presence tick fires
     * for ANY data payload before the parse check), so the nudge heals
     * them too.
     */
    wake_nudge,
    /** v1.19.0 ACCOUNT LINK: the owner remotely delivers the shared account
     *  (email + password, RSA-encrypted to THIS device's public key) to a
     *  phone that has no account UI — the sold/kid flavor. The receiver
     *  signs in silently in the background, derives the media key, marks its
     *  device doc linked and DELETES this credential document immediately.
     *  No notification, no UI, nothing visible on the target phone. */
    account_link;

    val wire: String get() = name.lowercase()

    companion object {
        /** Parse, returning null for any unrecognized value (defensive against tampering). */
        fun fromWire(value: String?): SignalType? =
            value?.lowercase()?.let { v -> entries.firstOrNull { it.wire == v } }
    }
}
