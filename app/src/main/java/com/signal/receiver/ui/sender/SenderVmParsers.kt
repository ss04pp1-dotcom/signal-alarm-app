package com.signal.receiver.ui.sender

// =============================================================================
// v1.22.5 (audit H10 part 2 — god-file split): the ViewModel's PURE reason →
// human-text mappers (no state, no coroutines, no Firebase — pure `when`
// tables) moved out of the 4 390-line SenderViewModel.kt as top-level
// functions. Call sites inside the ViewModel are unchanged (same package).
// NOTE: unlinkedTargetNote stays IN the class (reads _ui state — not
// pure). wavToPcm moved on: v1.23.33 (H-21 phase 1) it left with the whole
// live-audio engine for SenderLiveAudioEngine.kt.
// =============================================================================

/** Kid-side failure reasons → owner-facing snapshot/photo failure text. */
internal fun photoFailureText(reason: String?): String = when (reason) {
    "camera_permission_missing" ->
        "Photos failed — the receiver phone's camera permission is turned off."
    "camera_busy" ->
        "Photos failed — another app was using the receiver phone's camera " +
            "at that moment (video call / camera app). Try again."
    "camera_replaced_by_newer_command" ->
        // v1.21.5: a newer camera command (live view / realtime call)
        // replaced this snapshot mid-capture on the receiver.
        "Photos cancelled — a newer camera command replaced this snapshot " +
            "on the receiver phone (photos that had already arrived are kept)."
    "camera_capture_failed" ->
        "Photos failed — the camera did not deliver a frame on the receiver " +
            "phone. Try again."
    // v1.23.93 (the v1.23.92 round): the camera SUBSYSTEM never started —
    // ProcessCameraProvider.getInstance() timed out (a stuck ROM camera
    // service / HAL, often after a live session displaced). Different
    // repair from a lens problem: usually clears by itself in a minute
    // or with a reboot of that phone.
    "camera_init_timeout" ->
        "Photos failed — the camera system on the receiver phone did not " +
            "start in time (a temporary phone OS hiccup, usually after a " +
            "video session). Try again in a minute; if it keeps failing, " +
            "restart that phone."
    "photo_upload_failed" ->
        // v1.23.74: this reason now means the relay/connection REFUSED the
        // upload quickly (a kid on v1.23.73- or older still writes it for
        // timeouts too, so the text keeps covering slow links as well).
        "Photos were taken on the receiver phone but could not be uploaded — " +
            "its internet connection was too slow or the relay refused the " +
            "upload. Try again."
    // v1.23.78 (the "full network but the relay refused the photo upload"
    // field round): the kid now appends the relay's HONEST refusal token
    // to the set reason — the banner finally says WHICH refusal it was
    // instead of guessing between setup and network.
    "photo_upload_failed_rate_limited" ->
        "Photos were taken on the receiver phone but the relay's rate limit " +
            "refused the upload — that phone had sent too many uploads or " +
            "polls within a few minutes. Wait 2–3 minutes and try again."
    "photo_upload_failed_gone" ->
        "Photos were taken on the receiver phone, but the command's cloud " +
            "copy was already cleaned up before they finished arriving (the " +
            "upload ran too long, or a newer capture replaced it). Try again."
    "photo_upload_failed_too_large" ->
        "Photos were taken on the receiver phone but were too large for the " +
            "relay to accept after encryption. Install the latest app update " +
            "on that phone and try again."
    "photo_upload_failed_app_check" ->
        "Photos were taken on the receiver phone but the relay refused them — " +
            "that phone's app-integrity check failed. Open the app once on " +
            "that phone (or update it) and try again."
    "photo_upload_failed_auth" ->
        "Photos were taken on the receiver phone but its session with the " +
            "relay was refused (expired or not paired at that moment). Open " +
            "the app once on that phone and try again."
    // v1.23.79 (the "full network tarporo eita bole" round 2): the three
    // Worker error strings that had no token — a refusal with an unmapped
    // error used to fold into the OLD combined "too slow or the relay
    // refused" line above (the exact 2026-11-20 04:02 field banner), which
    // guessed between a network problem and a relay problem and named
    // neither. Now each says what actually happened.
    "photo_upload_failed_worker_error" ->
        "Photos were taken on the receiver phone but the relay hit a " +
            "problem on its own side (its storage write failed). This is " +
            "usually brief — wait a few minutes and try again."
    // v1.23.81 (the quota round): the relay's honest daily-quota verdict —
    // the free Firebase plan's 50K daily reads ran out (the 2026-11-20
    // field state, proven live with wrangler tail: every read 429'd on a
    // perfect network). The banner finally names the REAL cause and the
    // REAL fix instead of "wait a few minutes" (a daily quota does not
    // heal in minutes; it resets at midnight US Pacific).
    "photo_upload_failed_quota" ->
        "Photos were taken on the receiver phone but the relay's free " +
            "Firebase daily quota ran out — nothing can be stored until it " +
            "resets (midnight US Pacific). This app version uses far less " +
            "quota, so tomorrow should last all day; a permanent fix is " +
            "enabling billing on the Firebase project."
    "photo_upload_failed_empty" ->
        "Photos were taken on the receiver phone but the relay refused " +
            "the upload — the app on that phone sent an empty write (an " +
            "app bug this update fixes). Update it and try again."
    "photo_upload_failed_bad_payload" ->
        "Photos were taken on the receiver phone but the relay rejected " +
            "the upload as malformed (the connection corrupted it in " +
            "transit). Try again."
    "photo_upload_timeout" ->
        // v1.23.74 (the 2026-11-19 field fix): the honest slow-link verdict
        // — photos existed, the upload burned its RAISED 60 s budget AND the
        // smaller-size retry on a congested mobile-data uplink (the smaller
        // screenshot still landing is exactly this signature — "full bars"
        // says nothing about uplink throughput).
        "The photos were taken on the receiver phone but its internet was " +
            "too slow to upload them in time — they were also retried at a " +
            "smaller size without success. Try again in a while, or when that " +
            "phone is on Wi-Fi."
    "camera_service_start_failed" ->
        "Photos failed — the receiver phone could not start its camera " +
            "service. Try again."
    // v1.23.50 (snapshot audit SN-N4): the two reasons CameraService's
    // launch ladder actually writes that had no mapping — they used to fall
    // to the generic else text, hiding the real cause from the owner.
    "foreground_service_refused" ->
        "Photos failed — the receiver phone's OS refused the camera " +
            "foreground service (a ROM battery manager likely froze the " +
            "app; see its Battery → App launch settings)."
    "camera_launch_failed" ->
        "Photos failed — the receiver phone refused the camera launch " +
            "from the background. Try again in a moment."
    "overlay_permission_missing" ->
        "Photos failed — enable 'Display over other apps' for the app on the " +
            "receiver phone."
    // Round 2 fix (sendervm#5): v1.23.92's original camera_init_timeout
    // branch lived here — it became DEAD CODE when the v1.23.93 round added
    // the same key near the top of this when (first match wins), so the
    // duplicate (a compiler warning and a misleading "live" text nobody
    // ever saw) is removed; the top entry carries the behavior, pinned by
    // PhotoFailureTextTest.
    else ->
        "Snapshot failed on the receiver — check its camera permission / Display over other apps."
}

/** Kid-side failure reasons → owner-facing screenshot failure text. */
internal fun screenshotFailureText(reason: String?): String = when (reason) {
    "screenshot_service_disabled" ->
        "Screenshot failed — on the receiver phone enable the app's accessibility " +
            "service in Settings → Accessibility ('Signal Screenshot' on the owner " +
            "build, 'Google Play service' on the kid build). One-time setup."
    "screenshot_service_slow" ->
        // v1.23.7: the service is ON in Settings but its app-side connection
        // never came up in time (cold start / ROM bind delay) — NOT a setup
        // problem; the owner should just try again.
        "The accessibility service is ON on the receiver phone but did not " +
            "start in time (its app may have just restarted). Wait a few " +
            "seconds and try again."
    "screenshot_requires_android_11" ->
        "Screenshot failed — the receiver phone is below Android 11 and " +
            "cannot capture its screen."
    "screenshot_failed_code_1", "screenshot_launch_failed",
    "screenshot_decode_failed", "screenshot_compress_failed" ->
        "Screen capture failed on the receiver (its screen was likely OFF or " +
            "mid-transition). This version auto-wakes and retries the screen — " +
            "please try again. If it keeps failing, update that phone to " +
            "v1.21.6+ (stronger screen wake)."
    "screenshot_failed_code_3" ->
        "The receiver is capturing too fast (Android rate limit). " +
            "Wait a few seconds and try again."
    // v1.23.79 (the screenshot field round): the bridge ladder now reports
    // the Worker's honest refusal token (the photo lane's v1.23.78
    // discipline, one lane over) — the old single "upload timeout" verdict
    // guessed "internet too slow" for EVERY bridge failure, including
    // refusals the Worker answered in milliseconds on a perfect network
    // (the exact 2026-11-20 04:02 field report).
    "screenshot_upload_refused_rate_limited" ->
        "The receiver captured the frame but the relay's rate limit refused " +
            "the upload — that phone had sent too many uploads or polls " +
            "within a few minutes. Wait 2–3 minutes and try again."
    "screenshot_upload_refused_gone" ->
        "The receiver captured the frame, but the command's cloud copy was " +
            "already cleaned up before it finished arriving (the upload ran " +
            "too long, or a newer capture replaced it). Try again."
    "screenshot_upload_refused_too_large" ->
        "The receiver captured the frame but it was too large for the relay " +
            "to accept after encryption. Update the app on that phone and " +
            "try again."
    "screenshot_upload_refused_app_check" ->
        "The receiver captured the frame but the relay refused it — that " +
            "phone's app-integrity check failed. Open the app once on that " +
            "phone (or update it) and try again."
    "screenshot_upload_refused_auth" ->
        "The receiver captured the frame but its session with the relay was " +
            "refused (expired or not paired at that moment). Open the app " +
            "once on that phone and try again."
    "screenshot_upload_refused_worker_error" ->
        "The receiver captured the frame but the relay hit a problem on its " +
            "own side (its storage write failed). This is usually brief — " +
            "wait a few minutes and try again."
    // v1.23.81 (the quota round): the screenshot lane's twin of the photo
    // banner above — the free Firebase daily quota ran out (the
    // 2026-11-20 field state this whole round fixes).
    "screenshot_upload_refused_quota" ->
        "The receiver captured the frame but the relay's free Firebase " +
            "daily quota ran out — nothing can be stored until it resets " +
            "(midnight US Pacific). This app version uses far less quota, " +
            "so tomorrow should last all day; a permanent fix is enabling " +
            "billing on the Firebase project."
    "screenshot_upload_refused_empty" ->
        "The receiver captured the frame but the relay refused the upload — " +
            "the app on that phone sent an empty write (an app bug this " +
            "update fixes). Update it and try again."
    "screenshot_upload_refused_bad_payload" ->
        "The receiver captured the frame but the relay rejected the upload " +
            "as malformed (the connection corrupted it in transit). Try again."
    "screenshot_upload_timeout" ->
        "The receiver captured the frame but could not upload it — check the " +
            "receiver phone's internet connection."
    else ->
        "Screenshot failed on the receiver phone. If it keeps failing, check " +
            "that 'Signal Screenshot' stays enabled in its Accessibility settings."
}

/** v1.6.1: same reason-mapping for failed audio recordings. */
internal fun audioFailureText(reason: String?): String = when (reason) {
    "microphone_permission_missing" ->
        "Audio failed — the receiver phone's microphone permission is turned off."
    "microphone_blocked_background" ->
        "Audio failed — Android blocked the microphone while the receiver " +
            "phone was in the background. Try again."
    "overlay_permission_missing" ->
        "Audio failed — enable 'Display over other apps' for the app on the " +
            "receiver phone."
    "audio_busy" ->
        // v1.21.4 (audit M5): the kid now reports this honestly instead
        // of silently ignoring the second command.
        "Audio failed — another recording was still running on the receiver " +
            "phone. Wait a moment and try again."
    "audio_mic_busy_call" ->
        // v1.25.04 (round-8, the "bar bar eita uthe" round): a call
        // (WhatsApp / phone) had the receiver phone's microphone — Android
        // gives the in-call app exclusive use, so nothing could be heard.
        "Audio failed — a call was active on the receiver phone (WhatsApp " +
            "or a phone call). Android gives the call exclusive use of the " +
            "microphone, so nothing could be heard until it ends. Try again " +
            "after the call."
    "audio_service_killed" ->
        // v1.21.4 (audit B9): the kid's service was killed mid-recording.
        "The receiver's recording was cut short — its phone killed the " +
            "recording service. Try again."
    "audio_replaced_by_newer_command" ->
        // v1.21.5: a newer mic command (live audio / realtime call) took
        // over the receiver's microphone mid-recording; the partial
        // upload, if any, was kept.
        "Recording replaced — a newer microphone command took over the " +
            "receiver phone mid-recording; any partial audio was kept."
    "audio_launch_failed", "audio_service_start_failed", "audio_recording_failed" ->
        "Audio failed to record on the receiver phone. Try again."
    else ->
        "Audio recording failed on the receiver — check its microphone permission."
}

/** Live/realtime session failure reasons → owner-facing text. */
internal fun friendlyLiveFailure(reason: String): String = when (reason) {
    "camera_permission_missing" ->
        "Camera permission is missing on that phone — open the app there once and grant Camera."
    "microphone_permission_missing" ->
        "Microphone permission is missing on that phone — open the app there once and grant Microphone."
    "overlay_permission_missing" ->
        "Display over other apps is disabled on that phone — enable it in the app there."
    "screenshot_service_disabled" ->
        "The Accessibility service is not enabled on that phone (needed for screen view)."
    "screenshot_service_slow" ->
        // v1.23.7: enabled but never connected in time (cold start / ROM
        // bind delay) — retry, do not chase Settings.
        "The Accessibility service is enabled on that phone but did not start " +
            "in time — try again in a few seconds."
    "screenshot_requires_android_11" ->
        "That phone is too old for screen capture (needs Android 11)."
    "live_video_camera_init_failed" ->
        "The camera could not start on that phone (in use by another app?)."
    // v1.23.93 (the v1.23.92 round): the live lane's provider-init twin —
    // same honest verdict, stream wording.
    "camera_init_timeout", "live_video_camera_init_timeout" ->
        "The camera system on that phone did not start in time (a temporary " +
            "OS hiccup). Try again in a minute; if it keeps failing, restart " +
            "that phone."
    "live_video_capture_failed" ->
        "The camera stopped delivering frames on that phone — in use by another app, or frozen."
    "live_video_upload_failed", "live_audio_upload_failed", "live_screen_upload_failed" ->
        "The stream could not upload its data to the cloud from that phone (no internet / database refused the write). Check that phone's connection and try again."
    "live_audio_init_failed" ->
        "The microphone could not start on that phone."
    "live_audio_mic_failed" ->
        "The microphone produced no audio on that phone (blocked by another app or its battery manager?)."
    "live_audio_mic_muted" ->
        // v1.23.72: the kid's all-zero-silence guard (v1.23.52 LV-9) had no
        // owner-side text — the raw reason string leaked into this dialog.
        "The microphone on that phone is picking up pure silence (a mute switch, or a voice-assistant app holding it) — no sound was captured."
    "live_audio_mic_busy_call" ->
        // v1.25.04 (round-8, the "bar bar eita uthe" round): a call
        // (WhatsApp / phone) had the phone's microphone — Android gives the
        // in-call app exclusive use, so no background capture can be heard;
        // the stream did not touch the mic at all (the OS contention popup
        // the kid would see was the bug this round kills).
        "A call was active on that phone (WhatsApp or a phone call). " +
            "Android gives the call exclusive use of the microphone, so " +
            "nothing could be heard until it ends. Nothing was recorded — " +
            "try again after the call."
    "live_audio_stopped_early" ->
        "The microphone stopped mid-stream on that phone."
    "screen_capture_failed" ->
        "Screen capture failed repeatedly on that phone — its Accessibility service may have stopped; re-enable it in the app there."
    "live_service_start_failed", "live_video_launch_failed",
    "live_audio_launch_failed", "live_screen_launch_failed" ->
        "The stream could not be launched on that phone."
    // Round 2 fix (sendervm#5, second site): v1.23.92's original
    // camera_init_timeout branch — dead since the v1.23.93 entry above
    // shadowed it (first match wins); removed, same as its photoFailureText
    // twin. The top entry carries the behavior (test-pinned).
    else -> reason.ifBlank { "unknown reason" }
}

// =============================================================================
// v1.23.93 (the "gol meler por sob bondho" round) — the TOTAL-SILENCE
// LIVENESS suffix. The owner's 2026-11-21 field report: everything ran
// smooth, then after one messy incident the screenshot still arrived but
// the photo did not, then the audio did not, then even the screenshot
// stopped — a progressive cascade where each later command failed more,
// ending in a total blackout that only an app reinstall (a process
// restart + physically opening the app on that phone) cleared.
//
// That cascade is the kid phone's OS progressively freezing the app
// (EMUI-class battery management) or the process dying with FCM unable
// to cold-wake it — NOT a per-feature bug. The tell: the kid's LAST
// HEARTBEAT goes stale BEFORE the first failing command. When a capture
// verdict is total silence, reading that heartbeat age turns the
// generic guess ("may be offline or force-closed") into the precise
// diagnosis the owner actually needs: "the phone was already dead
// before your command — opening the app there revives it; the battery
// settings stop it recurring".
// =============================================================================

/** One missed ~15-min heartbeat can be a quiet network moment; two or
 *  more (25 min) means the phone is genuinely unreachable — the app is
 *  frozen/killed, not merely between beats. */
internal const val SILENCE_STALE_AFTER_MIN = 25L

/**
 * PURE — the liveness suffix for a total-silence capture verdict, given
 * the target's lastSeen heartbeat stamp. Returns null when the
 * heartbeat is fresh (age < [SILENCE_STALE_AFTER_MIN]), unknown
 * (null/zero) or unreadable (backwards clock) — in those cases the
 * caller keeps its existing generic verdict text, because a FRESH
 * heartbeat with a silent capture is a different failure class
 * (command reached a live phone; the capture/upload lane died).
 */
internal fun silenceLivenessSuffix(lastSeenMs: Long?, nowMs: Long): String? {
    if (lastSeenMs == null || lastSeenMs <= 0L) return null
    val ageMin = (nowMs - lastSeenMs) / 60_000L
    // Backwards clock (manual clock change, NTP snap): unreadable —
    // say nothing rather than a wrong age.
    if (ageMin < 0L) return null
    if (ageMin < SILENCE_STALE_AFTER_MIN) return null
    val ageLine = when {
        ageMin < 60L -> "$ageMin minutes"
        ageMin < 24 * 60L -> "${ageMin / 60} h ${ageMin % 60} min"
        else -> "over a day (${ageMin / (24 * 60)} d)"
    }
    return "That phone's last heartbeat was $ageLine ago — BEFORE this " +
        "command was even sent: the app on that phone is completely frozen " +
        "or killed (its phone's battery manager did it, not the network). " +
        "Opening the app once on that phone revives it immediately — that " +
        "is also why a reinstall/update appeared to fix it last time. To " +
        "stop it recurring, on that phone: Battery → App launch → this " +
        "app → Manage manually → all three toggles ON (Huawei/EMUI), or " +
        "'Unrestricted' battery on other brands."
}

/** Wire base64 (no line wraps) — the chunk-wire format. */
internal fun toPlainBase64(bytes: ByteArray): String =
    android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
