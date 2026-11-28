package com.signal.receiver.handler

import android.Manifest
import android.content.Context
import android.os.PowerManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.signal.receiver.location.LocationService
import com.signal.receiver.audio.AudioService
import com.signal.receiver.camera.CameraService
import com.signal.receiver.camera.HiddenCameraActivity
import com.signal.receiver.files.FileService
import com.signal.receiver.live.LiveStreamService
import com.signal.receiver.realtime.RealtimeService
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.screenshot.ScreenshotService
import com.signal.receiver.SignalApp
import com.signal.receiver.firebase.SignalsListener
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.signal.receiver.model.Signal
import com.signal.receiver.model.SignalStatus
import com.signal.receiver.model.SignalType
import com.signal.receiver.notification.NotificationHelper
import com.signal.receiver.storage.ProcessedSignalsStore
import com.signal.receiver.storage.SignalHistoryStore
import com.signal.receiver.usage.UsageReporter
import com.signal.receiver.util.Constants
import com.signal.receiver.util.SignalClock
import com.signal.receiver.util.safeStartActivity

/**
 * v1.23.80 (field report "emni i ektu por por alarm baje") — the pure
 * STALE-RING verdict behind the alarm branch's guard (JVM-tested in
 * StaleRingVerdictTest, the catchUpGateDecision pattern). True = the
 * alarm/both command is too old to ring: older than
 * [Constants.ALARM_RING_FRESH_MS] measured skew-safe on
 * [SignalClock.nowMs] − signal.createdAt (the same basis
 * SignalsListener.isExpiredSkewSafe uses for the 24 h TTL).
 *
 * The 10-minute window is exactly where the owner's own screen gives up
 * (the observeStatus watchdog, v1.23.47 F-32): a siren past that point is
 * ALWAYS unwanted — it is either a late pickup of an alarm the owner
 * stopped waiting for, or the re-ring of a doc whose delivered-mark failed
 * both lanes. See Constants.ALARM_RING_FRESH_MS for the full disease.
 */
internal fun staleRingVerdict(
    ageMs: Long,
    freshMs: Long = Constants.ALARM_RING_FRESH_MS,
): Boolean = ageMs > freshMs

/**
 * v1.23.99 (field report "phone akai lock hosse bar bar") — the pure
 * STALE-LOCK verdict behind the lock_now branch's guard (JVM-tested in
 * StaleLockVerdictTest, the staleRingVerdict pattern). True = the
 * lock_now command is too old to lock: older than
 * [Constants.LOCK_FRESH_MS] measured skew-safe on
 * [SignalClock.nowMs] − signal.createdAt (the same basis
 * SignalsListener.isExpiredSkewSafe uses for the 24 h TTL).
 *
 * The 10-minute window is exactly where the owner's own screen gives up
 * (the observeLockResult 10-min ceiling, SenderViewModel v1.23.33 audit
 * L-14): a lock past that point is ALWAYS unwanted — it is either a late
 * pickup of a lock the owner stopped waiting for, or (the field report)
 * the re-lock of a doc whose delivered-mark failed both lanes, which used
 * to lock the phone BY ITSELF every ~30-45 min for up to 24 h. See
 * Constants.LOCK_FRESH_MS for the full disease.
 */
internal fun staleLockVerdict(
    ageMs: Long,
    freshMs: Long = Constants.LOCK_FRESH_MS,
): Boolean = ageMs > freshMs

/**
 * Central dispatcher for incoming signals. All paths converge here:
 *  - FCM (FcmService.onMessageReceived)
 *  - (Future) Firestore listener when in foreground
 *
 * Responsibilities:
 *  1. De-duplicate by signalId (within the 30-min window — v1.23.33,
 *     audit L-65: the doc said 5).
 *  2. Persist the signal to local history.
 *  3. Route to NotificationHelper / AlarmEngine / capture commands according
 *     to type — with runtime-permission PRE-CHECKS so a revoked permission
 *     results in an explicit "failed" status (the sender sees feedback and
 *     never waits forever) plus a heads-up notification on this device.
 *  4. Mark the signal as "delivered" in Firestore (best-effort).
 */
object SignalHandler {
    private const val TAG = "SignalHandler"

    /**
     * v1.25.02 (the "phone jege nai" round): the cancel-guard read budget
     * on the DISPATCH path. A high-priority FCM push unfreezes this ROM's
     * cached kid process for only ~10 s; a guard read that eats its full
     * 8 s stall bound on the BD-NAT channel leaves no window for the
     * command itself — the dispatch died mid-guard, no terminal ever
     * landed, and the D1 row sat 'pushed' forever while screenshots (no
     * guard) delivered in 7-26 s all day (2026-11-28 field evidence).
     * 3 s here + the null-fallback ("not cancelled — proceed") keeps the
     * guard's orphan protection on healthy channels and fits the window
     * on stalled ones.
     */
    private const val CANCEL_GUARD_READ_MS = 3_000L

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * "Display over other apps" — without it Android 10+ silently blocks the
     * stealth activity / foreground services this app starts from the FCM
     * background path, so remote capture commands would do NOTHING (the
     * sender waits forever). We surface the real cause instead.
     */
    private fun hasOverlay(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun trampolineIntent(
        context: Context,
        signalId: String,
        action: String? = null,
        durationSec: Int? = null,
        rtSession: String? = null,
        rtKind: String? = null,
        title: String? = null,
        message: String? = null,
        signalType: String? = null,
        sender: String? = null,
        timestamp: Long? = null,
    ): Intent = Intent(context, HiddenCameraActivity::class.java).apply {
        if (action != null) putExtra("action", action)
        if (durationSec != null) putExtra("durationSec", durationSec)
        if (rtSession != null) putExtra("rtSession", rtSession)
        if (rtKind != null) putExtra("rtKind", rtKind)
        if (title != null) putExtra("title", title)
        if (message != null) putExtra("message", message)
        if (signalType != null) putExtra("signalType", signalType)
        if (sender != null) putExtra("sender", sender)
        if (timestamp != null) putExtra("timestamp", timestamp)
        putExtra("signalId", signalId)
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
    }

    /**
     * v1.22.27 (user report "camera chalu hole youtube ber hoye jay"):
     * every capture command used to launch the invisible trampoline
     * ACTIVITY on the kid phone — and ANY activity launch on top of a
     * full-screen app kicks it out (YouTube auto-enters picture-in-
     * picture), breaking stealth at the exact moment nothing visible
     * should happen. But the trampoline's resumed activity is only
     * REQUIRED on Android 14+ ("while-in-use": a camera/mic foreground
     * service started from the background gets its hardware silenced).
     * Below Android 14 a DIRECT service start is perfectly legal —
     * Android <= 11 has no background-start ban at all, and Android
     * 12/13 allow it inside the high-priority-FCM window this handler
     * runs in (the same direct start rt_check / rt_screen sessions have
     * always used in production) — and the hardware works fine. So on
     * those versions we start the service directly and never touch the
     * screen; only when the OS refuses the background start (fallback-
     * listener delivery on 12/13) do we fall back to the trampoline,
     * and on 14+ the trampoline stays the default.
     */
    private fun startCaptureService(context: Context, serviceIntent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return runCatching {
            ContextCompat.startForegroundService(context, serviceIntent)
        }.isSuccess
    }

    /**
     * v1.23.33 (audit M-52): ONE shared launch ladder for every capture
     * command — direct service start first (no activity => no YouTube
     * picture-in-picture kick, see startCaptureService), the overlay
     * trampoline only when the OS refuses the background start, and the
     * honest failed-mark with the caller's reason when BOTH paths were
     * refused. This exact block existed as NINE drifting hand copies
     * (camera / screenshot-adjacent captures / audio / live audio / live
     * video / live screen / location / file browse / file download /
     * file peek); the semantics of every copy are preserved verbatim:
     * a short-circuit `||` so the trampoline only fires when the direct
     * start failed, and failed=true + markSignalFailed(reason) only when
     * both were refused. Callers set `failed = !launchCapture(...)`.
     */
    // v1.23.33 (batch-7 CI fix): SUSPEND — markSignalFailed is a suspend
    // fun (the old inline copies compiled because they sat inside the
    // suspend handle()); every call site here is inside that same suspend
    // dispatch, so the helper must carry the modifier through.
    private suspend fun launchCapture(
        app: SignalApp,
        context: Context,
        signalId: String,
        serviceIntent: Intent,
        trampoline: Intent,
        failReason: String,
    ): Boolean {
        val direct = startCaptureService(context, serviceIntent)
        val bounced = direct || runCatching { context.safeStartActivity(trampoline) }.isSuccess
        if (!bounced) {
            app.firestoreRepository.markSignalFailed(signalId, failReason)
        }
        return bounced
    }

    /**
     * Owner-chosen ambient-audio duration, encoded by the sender in the
     * message ("Recording 45s of ambient audio") and parsed here. Falls back
     * to the 10 s default for anything unparseable — old senders keep working.
     *
     * v1.23.77 (deep-audit duration prose): STRUCTURED-FIRST. There is no
     * durationSec field on the signal doc end-to-end (the sender's
     * sendSignal payload carries only title/message/type/target — the
     * duration lives solely in this prose), so the closest thing to a
     * structured field is the sender's CANONICAL phrase, matched exactly
     * first. The old loose `(\d{1,3})\s*s` scanned ANY prose — a custom
     * note like "wait 300s?" read 300 s out of mid-sentence. The fallback
     * regex now requires the number-s to be a WHOLE TRAILING segment of
     * the message, so mid-prose digits no longer parse; anything the
     * canonical phrase misses (old/odd senders) lands on the 10 s default,
     * which the sender UI already treats as the safe answer.
     */
    private fun parseAudioDurationSec(message: String): Int? {
        // The sender writes exactly "Recording <N>s of ambient audio"
        // (SenderCaptureController) — match the canonical shape first.
        val canonical = Regex(
            "Recording\\s+(\\d{1,3})\\s*s\\s+of\\s+ambient\\s+audio",
            RegexOption.IGNORE_CASE,
        ).find(message)
        if (canonical != null) {
            return canonical.groupValues[1].toIntOrNull()?.takeIf { it in 1..999 }
        }
        // Legacy/custom messages: only a trailing "<N>s" segment counts.
        val m = Regex("(\\d{1,3})\\s*s\\s*$").find(message.trim()) ?: return null
        return m.groupValues[1].toIntOrNull()?.takeIf { it in 1..999 }
    }

    /**
     * v1.23.7: the honest failReason for an accessibility gate that did not
     * pass. "screenshot_service_slow" when the service is ON in Settings but
     * never connected in time (cold start the 8 s wait could not outlast —
     * usually a ROM bind delay or a crash-looping service), the historical
     * "screenshot_service_disabled" when it is actually off. The owner-side
     * text differs accordingly; old owner APKs show their generic fallback
     * for the new string — degrades honestly, breaks nothing.
     */
    private fun screenshotGateReason(context: Context): String =
        if (ScreenshotService.isEnabledInSettings(context)) "screenshot_service_slow"
        else "screenshot_service_disabled"

    /** Round 2 fix (spine#3): signalIds with a dispatch currently running
     *  in THIS process — the in-process half of the two-layer one-shot
     *  guard (the 90 s in-progress grace in ProcessedSignalsStore is the
     *  disk-level half). Single-process app (no android:process in the
     *  manifest), so an in-memory set is complete. */
    private val dispatchingIds =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    suspend fun handle(context: Context, signal: Signal) {
        val app = SignalApp.get(context)
        val processed: ProcessedSignalsStore = app.processedStore

        // 1. De-duplicate — TWO-PHASE (v1.23.45, audit R-7). NOTE
        //    (v1.23.34): this and the history write below are deliberately
        //    OUTSIDE the crash guard — if the DEDUPE itself throws (disk full
        //    during persist, DataStore corruption) the id was NOT durably
        //    consumed, so the wake-path catch-up gets to retry the signal
        //    later. The exception propagates to the caller's runCatching
        //    exactly as before. markInProgress (not the old one-shot
        //    markProcessed) writes an UNCONFIRMED entry: if THIS process
        //    dies mid-dispatch below, the entry never gets confirmed and a
        //    re-delivery past the 90 s grace re-dispatches the command —
        //    the old code lost it for the full 30-min window and re-fired
        //    it half an hour late.
        val isNew = processed.markInProgress(signal.signalId)
        if (!isNew) {
            Log.i(TAG, "Duplicate signal ${signal.signalId} — ignoring.")
            return
        }

        // Round 2 fix (spine#3): IN-PROCESS one-shot idempotency. The 90 s
        // grace above is the DISK-level guard; a dispatch whose synchronous
        // chain OUTLASTS it (a few stacked 8 s bounded RPCs on a stalled
        // channel — the cancel-guard reads, the honest failure writes, the
        // screenshot bind wait) used to let a re-delivery re-enter the SAME
        // one-shot command (alarm / lock / snapshot) IN PARALLEL with the
        // still-running first attempt. While an attempt is alive in THIS
        // process it owns the id: the re-delivery returns here, and the
        // unconfirmed ring entry markInProgress just re-armed keeps
        // blocking later re-deliveries until the live attempt confirms.
        if (!dispatchingIds.add(signal.signalId)) {
            Log.i(
                TAG,
                "Signal ${signal.signalId} still dispatching in this process " +
                    "— skipping parallel re-dispatch"
            )
            return
        }
        try {

        // 2. Persist locally — BEST-EFFORT (v1.23.34): history is a local
        //    diagnostic; a failing append (disk pressure etc.) used to crash
        //    the WHOLE dispatch out from under the dedupe id, leaving the
        //    cloud doc non-terminal forever (the exact "sent — waiting for
        //    confirm" trap: dedupe consumed the id, catch-up would never
        //    re-run it, no failed write ever landed). A dropped history row
        //    costs nothing; a dropped command costs everything.
        // v1.23.33 (audit M-50): set_password/account_link carry their
        // SECRET in `message` (the new PIN itself). The cloud copy of the
        // field is wiped when the handler consumes it, but the LOCAL
        // history JSON kept the plaintext PIN on disk until Settings→Clear
        // history. History never needs the secret — blanked at the boundary.
        val historySafe = if (
            signal.type == SignalType.set_password ||
            signal.type == SignalType.account_link
        ) signal.copy(message = "") else signal
        runCatching { app.historyStore.append(historySafe.copy(status = SignalStatus.received)) }
            .onFailure { Log.w(TAG, "history append failed (continuing): ${it.message}") }

        // 3. Route — CRASH-GUARDED (v1.23.34). Before this, ANY unexpected
        //    throw inside the dispatch (an unguarded DPM/ROM call, a
        //    NotificationHelper blow-up, an OEM-specific system service
        //    refusal that was not one of the runCatching'd ones) escaped to
        //    FcmService / SignalsListener's runCatching and died as a LOG
        //    LINE: the signal doc stayed "sent" forever (the dedupe ring
        //    blocks re-dispatch for 30 min, then catch-up SKIPS it because
        //    the doc never turned terminal — only the 24 h TTL cron buried
        //    it). The admin commands (camera_block / set_password /
        //    admin_power / wipe_now) were the field reports: lock_now's
        //    handler is a single guarded DPM call, while the long chains
        //    had many more unguarded steps to trip on. Now the honest
        //    terminal always lands; the owner's screen shows the exact
        //    failure reason instead of an eternal "waiting for confirm".
        try {
            dispatchSignal(app, context, signal)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // v1.23.45 (audit R-7): rethrow WITHOUT confirming — the
            // dispatch was cancelled mid-run, the command may not have
            // landed, and the 90 s grace deliberately lets the next
            // re-delivery re-dispatch it.
            throw ce
        } catch (t: Throwable) {
            Log.e(
                TAG,
                "Signal ${signal.signalId} (${signal.type}) dispatch CRASHED: " +
                    "${t.javaClass.simpleName}: ${t.message}"
            )
            runCatching {
                app.firestoreRepository.markSignalFailed(
                    signal.signalId,
                    "handler_crashed:" + t.javaClass.simpleName
                )
            }.onFailure {
                Log.w(TAG, "crash-terminal write also failed: ${it.message}")
            }
        }
        // v1.23.45 (audit R-7): latch the COMPLETED dispatch (delivered,
        // failed, or crash-guarded with its terminal write) to the full
        // 30-min window. Only the cancellation path above and a hard
        // process death skip this line — deliberately.
        processed.confirmProcessed(signal.signalId)
        } finally {
            // Round 2 fix (spine#3): release the in-process claim on every
            // exit — completion, crash-guard, cancellation alike.
            dispatchingIds.remove(signal.signalId)
        }
    }

    /** v1.23.34: the dispatch body of the old [handle] — dedupe and history
     *  now live in the guarded wrapper above. */
    private suspend fun dispatchSignal(app: SignalApp, context: Context, signal: Signal) {
        val notification: NotificationHelper = app.notificationHelper
        val engine = app.alarmEngine

        // Route. `failed` suppresses the "delivered" write below so a
        // permission failure is reported as failed (not overwritten).
        var failed = false
        // v1.19.0: account_link deletes its own doc when consumed — skip the
        // tail's "delivered" status write for it (it would target a ghost).
        var skipDelivered = false
        when (signal.type) {
            SignalType.message -> notification.showMessageNotification(signal)

            SignalType.stop -> {
                // v1.22.27 (user report): the owner's STOP ALARM button used
                // to murder a concurrently running LIVE broadcast (and any
                // realtime session / file download) as well — silencing the
                // siren while listening to LIVE audio killed the stream.
                // The stop signal now carries a SCOPE in its title/message:
                //   "alarm" -> alarm-only (STOP REMOTE ALARM, identify ring)
                //   "live"  -> live-only  (Stop live broadcast)
                //   neither -> stop everything (old behavior; also what an
                //              old owner app's untagged stop still means)
                // v1.23.77 (deep-audit STOP scope): STRUCTURED-FIRST. The
                // keyword scan below used to read title+message as ONE
                // prose blob, so any custom note merely MENTIONING "alarm"
                // silently scoped the stop alarm-only (LIVE kept running).
                // The sender writes exactly two canonical titles — "Stop"
                // (the STOP ALARM button + the identify-ring auto-stop, both
                // alarm-scope by construction) and "Stop live" (live-scope)
                // — so a canonical title now decides its scope outright and
                // the contains() heuristic survives ONLY for custom/legacy
                // titles. Tradeoff, documented: a legacy "Stop"-titled doc
                // with NO scope keyword used to mean stop-everything; it now
                // resolves alarm-only — correct for the alarm-stop button
                // every known sender of that title is, and untagged CUSTOM
                // titles keep the old stop-everything default.
                val titleLower = signal.title.trim().lowercase()
                val alarmOnly: Boolean
                val liveOnly: Boolean
                when (titleLower) {
                    "stop" -> {
                        alarmOnly = true
                        liveOnly = false
                    }
                    "stop live" -> {
                        alarmOnly = false
                        liveOnly = true
                    }
                    else -> {
                        // Custom/legacy titles: the v1.22.27 keyword heuristic.
                        val scopeText = (signal.title + " " + signal.message).lowercase()
                        alarmOnly = scopeText.contains("alarm")
                        liveOnly = !alarmOnly && scopeText.contains("live")
                    }
                }
                if (!liveOnly) {
                    // v1.7.5: on Android 12+ a direct background foreground-
                    // service start throws
                    // ForegroundServiceStartNotAllowedException when this
                    // signal arrived via the fallback Firestore listener
                    // (no FCM exemption window). Retry through the overlay
                    // trampoline — a resumed activity may stop the alarm
                    // legally.
                    runCatching { engine.stop() }.onFailure {
                        if (hasOverlay(context)) {
                            runCatching {
                                context.safeStartActivity(
                                    trampolineIntent(context, signal.signalId, action = "stop_alarm")
                                )
                            }
                        }
                    }
                }
                if (!alarmOnly) {
                    // STOP also ends any running LIVE broadcast and REALTIME
                    // (direct P2P) session. v1.10.8: the STOP carries its own
                    // creation time so LiveStreamService can ignore a STALE
                    // stop (created before a newer stream started, delivered
                    // late by a frozen phone) instead of killing the newer
                    // stream. v1.18.0 (audit R2): RealtimeService now gets
                    // the SAME guard — a late stale stop used to terminate a
                    // NEWER realtime session.
                    runCatching { LiveStreamService.stopIfRunning(signal.createdAt) }
                    if (!liveOnly) {
                        // v1.12.0: a full stop also aborts a running file
                        // download (the owner's stop always means "stop
                        // what you're doing").
                        runCatching { RealtimeService.stopIfRunning(signal.createdAt) }
                        runCatching { FileService.stopIfRunning(signal.createdAt) }
                    }
                }
            }

            SignalType.snapshot -> {
                when {
                    !hasPermission(context, Manifest.permission.CAMERA) -> {
                        failed = true
                        notification.showPermissionProblemNotification("camera")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "camera_permission_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        // Without overlay the stealth activity is silently
                        // blocked from the background on Android 10+.
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for remote camera)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.22.27 (now the shared launchCapture ladder):
                        // direct service start first (no activity => no
                        // YouTube picture-in-picture kick); trampoline only
                        // when the OS refuses the background start.
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, CameraService::class.java)
                                .putExtra("signalId", signal.signalId),
                            trampolineIntent(context, signal.signalId),
                            "camera_launch_failed",
                        )
                    }
                }
            }

            SignalType.screenshot -> {
                when {
                    // Accessibility takeScreenshot needs Android 11 (API 30).
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> {
                        failed = true
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "screenshot_requires_android_11"
                        )
                    }
                    else -> {
                        // v1.23.7 COLD-START RACE FIX: the old one-shot
                        // requestCapture() gate failed the signal the moment
                        // the accessibility service was not yet CONNECTED —
                        // which an FCM push that cold-starts the process
                        // loses to the system bind by up to seconds. That
                        // read as "screenshot_service_disabled" although the
                        // service was ON in Settings (the EMUI kill/restart
                        // cycle: screenshots work all day, then the first one
                        // after every process death fails). Now: wait out the
                        // bind first — instant when connected, instant false
                        // when genuinely disabled — then capture.
                        val connected = ScreenshotService.awaitEnabledAndConnected(context)
                        if (connected &&
                            ScreenshotService.requestCapture(context, signal.signalId)
                        ) {
                            // success path — the capture uploads itself.
                        } else {
                            failed = true
                            // Honest verdict: "disabled" only when Settings
                            // really shows it off; an enabled-but-unbound
                            // service after the full 8 s wait is a ROM bind
                            // delay, not a setup problem — say so instead of
                            // sending the owner on a Settings goose chase.
                            val reason = screenshotGateReason(context)
                            if (reason == "screenshot_service_disabled") {
                                notification.showPermissionProblemNotification(
                                    "Screenshot (Accessibility service)"
                                )
                            }
                            app.firestoreRepository.markSignalFailed(signal.signalId, reason)
                        }
                    }
                }
            }

            SignalType.record_audio -> {
                when {
                    !hasPermission(context, Manifest.permission.RECORD_AUDIO) -> {
                        failed = true
                        notification.showPermissionProblemNotification("microphone")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "microphone_permission_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for remote audio)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        val dur = parseAudioDurationSec(signal.message)
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, AudioService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .apply { if (dur != null) putExtra("durationSec", dur) },
                            trampolineIntent(
                                context, signal.signalId, action = "start_audio",
                                durationSec = dur,
                            ),
                            "audio_launch_failed",
                        )
                    }
                }
            }

            SignalType.live_audio -> {
                when {
                    !hasPermission(context, Manifest.permission.RECORD_AUDIO) -> {
                        failed = true
                        notification.showPermissionProblemNotification("microphone")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "microphone_permission_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for live audio)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard: the owner may have CANCELLED
                        // this stream while it sat undelivered in a frozen
                        // phone's queue (tap live -> nothing -> tap stop).
                        // The owner then marks the signal doc status=stopped;
                        // when the delayed push finally lands we must NOT
                        // start a stream the owner already gave up on — the
                        // old behavior started it anyway and the (also
                        // delayed) stop killed it ~4 frames in, which looked
                        // exactly like "the restart comes up for 5 seconds
                        // and then stops itself".
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "Live audio signal ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, LiveStreamService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(LiveStreamService.EXTRA_KIND, LiveStreamService.KIND_AUDIO)
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId, action = "start_live_audio",
                                timestamp = signal.createdAt,
                            ),
                            "live_audio_launch_failed",
                        )
                    }
                }
            }

            SignalType.live_video -> {
                when {
                    !hasPermission(context, Manifest.permission.CAMERA) -> {
                        failed = true
                        notification.showPermissionProblemNotification("camera")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "camera_permission_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for live video)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard — see the live_audio branch.
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "Live video signal ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, LiveStreamService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(LiveStreamService.EXTRA_KIND, LiveStreamService.KIND_VIDEO)
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId, action = "start_live_video",
                                timestamp = signal.createdAt,
                            ),
                            "live_video_launch_failed",
                        )
                    }
                }
            }

            SignalType.live_screen -> {
                when {
                    // Accessibility takeScreenshot needs Android 11 (API 30).
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> {
                        failed = true
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "screenshot_requires_android_11"
                        )
                    }
                    // Live screen streams frames through the SAME one-time
                    // accessibility setup as the one-shot screenshot.
                    // v1.23.7: same cold-start race fix — wait out the bind
                    // when the service is enabled but not yet connected
                    // instead of failing the stream with a false verdict.
                    !ScreenshotService.awaitEnabledAndConnected(context) -> {
                        failed = true
                        val reason = screenshotGateReason(context)
                        if (reason == "screenshot_service_disabled") {
                            notification.showPermissionProblemNotification(
                                "Screenshot (Accessibility service)"
                            )
                        }
                        app.firestoreRepository.markSignalFailed(signal.signalId, reason)
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for live screen)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard — see the live_audio branch.
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "Live screen signal ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, LiveStreamService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(LiveStreamService.EXTRA_KIND, LiveStreamService.KIND_SCREEN)
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId, action = "start_live_screen",
                                timestamp = signal.createdAt,
                            ),
                            "live_screen_launch_failed",
                        )
                    }
                }
            }

            SignalType.location_start -> {
                val fineGranted =
                    hasPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ||
                        hasPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
                val bgGranted =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                        hasPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                when {
                    !fineGranted -> {
                        failed = true
                        notification.showPermissionProblemNotification("location")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "location_permission_missing"
                        )
                    }
                    // On Android 14, a background-started location FGS needs
                    // "Allow all the time" — UNLESS the overlay permission lets
                    // our trampoline bring the app to the foreground first.
                    !bgGranted && !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "location Allow all the time (or Display over other apps)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "location_allow_all_the_time_missing"
                        )
                    }
                    else -> {
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, LocationService::class.java)
                                .putExtra("signalId", signal.signalId),
                            trampolineIntent(context, signal.signalId, action = "start_location"),
                            "location_launch_failed",
                        )
                    }
                }
            }

            SignalType.location_stop -> {
                val running = LocationService.instance
                if (running != null) {
                    // Service is alive in this process — stop it directly.
                    // (Starting a service from the FCM background path throws
                    // IllegalStateException on Android 8+, which the old code
                    // silently swallowed → tracking could never be stopped.)
                    running.stopFromRemote()
                } else {
                    try {
                        context.startService(
                            Intent(context, LocationService::class.java).apply {
                                action = "ACTION_STOP_LOCATION"
                            }
                        )
                    } catch (_: Exception) {
                        // Not running and we can't start it from the
                        // background — there is nothing to stop.
                    }
                }
            }

            // v1.7.0 REALTIME — direct phone-to-phone (WebRTC) sessions. The
            // sessionId rides in the signal MESSAGE; the wake itself needs
            // NO overlay permission because nothing is shown on screen — the
            // foreground service starts inside the FCM exemption window.
            //
            // v1.7.2 FIX: that exemption only covers dataSync-typed services
            // (check / screen). AUDIO and CAMERA sessions start a microphone-/
            // camera-typed foreground service, which Android 14 REFUSES to
            // start from the background ("while-in-use" restriction) — the
            // stream would silently send silence / black frames. So those two
            // kinds now go through the same proven invisible trampoline the
            // one-shot audio and live video paths already use.
            SignalType.rt_check, SignalType.rt_audio,
            SignalType.rt_camera, SignalType.rt_cam_audio,
            SignalType.rt_screen, SignalType.rt_screen_audio,
            SignalType.rt_back_camera, SignalType.rt_control -> {
                val sessionId = signal.message.trim()
                // v1.19.3 CLOCK-FREE staleness. The old guard compared the
                // owner's createdAt with THIS phone's wall clock and skipped
                // anything older than 60 s — on a kid phone whose clock runs
                // ahead (seen in the wild: hours off), EVERY realtime wake
                // looked stale, was skipped, and realtime never connected.
                // The owner's client writes a TERMINAL status ("failed" /
                // "stop") to the rt_sessions doc the moment it gives up, so
                // reading that doc decides freshness with no clocks at all —
                // the same fact-based pattern the live_* branches use for
                // their cancel guard. An unreadable doc (offline) is treated
                // optimistically: the session's own watchdogs clean up.
                //
                // v1.21.10 (audit F): the read is now TRI-STATE. A session
                // doc that is MISSING (read OK, doc gone) is a session that
                // already ran and was deleted at its end — the old code
                // treated that like "offline" (optimistic), so a very-late
                // duplicate wake for an ended session built a zombie engine
                // (~40-60 s of silent radio burn, offer nobody wants). The
                // owner creates the doc BEFORE the wake signal is sent, so
                // a missing doc on the FCM fast path is never "not yet
                // created" — it is always "already over". Skip it.
                val sessRead = if (sessionId.isBlank()) null
                else runCatching {
                    // v1.25.02 (the "phone jege nai" round): SHORT budget —
                    // the dispatch must fit the FCM unfreeze window (see
                    // CANCEL_GUARD_READ_MS); the bridge fallback inside
                    // covers the stalled channel.
                    RealtimeSignaling.readSessionDocStatus(
                        sessionId, budgetMs = CANCEL_GUARD_READ_MS,
                    )
                }.getOrNull()
                when (sessRead) {
                    is RealtimeSignaling.SessionDocStatus.Found ->
                        if (sessRead.status == "failed" || sessRead.status == "stop") {
                            Log.i(
                                TAG,
                                "Realtime wake ${signal.signalId}: session $sessionId is " +
                                    "already '${sessRead.status}' — the owner gave up, not starting"
                            )
                            // v1.22.3 (audit correctness): close the SIGNAL doc
                            // too — this early return used to leave it
                            // status=sent forever, so the owner's per-signal
                            // watcher sat on "waiting…" until the 24 h TTL
                            // sweep. The wake WAS processed (correctly
                            // declined) — delivered is the honest terminal.
                            runCatching {
                                app.firestoreRepository.markSignalDelivered(signal.signalId)
                            }.onFailure {
                                Log.w(TAG, "Could not mark delivered: ${it.message}")
                            }
                            return
                        }
                    RealtimeSignaling.SessionDocStatus.Missing -> {
                        Log.i(
                            TAG,
                            "Realtime wake ${signal.signalId}: session $sessionId doc is " +
                                "gone — the session already ended and was cleaned up, not starting"
                        )
                        // v1.22.3 (audit correctness): same terminal-status fix
                        // as the Found-dead branch above.
                        runCatching {
                            app.firestoreRepository.markSignalDelivered(signal.signalId)
                        }.onFailure {
                            Log.w(TAG, "Could not mark delivered: ${it.message}")
                        }
                        return
                    }
                    // Unknown (offline read) / null (read call itself threw):
                    // stay optimistic — the session's own watchdogs clean up.
                    else -> Unit
                }
                val kind = when (signal.type) {
                    SignalType.rt_check -> RealtimeService.KIND_CHECK
                    SignalType.rt_audio -> RealtimeService.KIND_AUDIO
                    SignalType.rt_camera -> RealtimeService.KIND_CAMERA
                    SignalType.rt_cam_audio -> RealtimeService.KIND_CAM_AUDIO
                    SignalType.rt_screen_audio -> RealtimeService.KIND_SCREEN_AUDIO
                    SignalType.rt_back_camera -> RealtimeService.KIND_BACK_CAMERA
                    SignalType.rt_control -> RealtimeService.KIND_CONTROL
                    else -> RealtimeService.KIND_SCREEN
                }
                // v1.22.16: KIND_CONTROL joins the trampoline-PREFERRED set —
                // from a resumed activity its microphone becomes legal on
                // Android 14 (while-in-use) and the owner finally hears the
                // phone while driving it. Unlike the other kinds, control
                // does NOT hard-require the overlay: without it the session
                // still starts directly and runs screen-only, exactly as it
                // did before v1.22.16 (see the needsForeground branch below).
                // v1.23.43 (all-situations realtime audit, R-TRAMP): plain
                // KIND_SCREEN is OFF the trampoline set. It ships no mic and
                // no camera (dataSync FGS type) — the Android-14 while-in-use
                // rule never applies to it — so the trampoline detour only
                // ever COST: every 14+ screen-view resumed an invisible
                // activity over the kid's foreground app (YouTube auto-PiP, a
                // flash of home — the exact "camera chalu hole youtube ber
                // hoye jay" stealth leak v1.22.27 eliminated BELOW Android
                // 14, reintroduced above it). Screen now rides the else
                // branch like KIND_CHECK always did: direct start first
                // (legal in the FCM high-priority window), overlay-trampoline
                // only as the FGS-refusal recovery for the fallback-listener
                // path. KIND_SCREEN_AUDIO keeps the trampoline (its
                // microphone genuinely needs the resumed-activity start on
                // 14+), as does KIND_CONTROL (voice-vs-stealth trade,
                // v1.22.16).
                val needsForeground = kind == RealtimeService.KIND_AUDIO ||
                        kind == RealtimeService.KIND_CAMERA ||
                        kind == RealtimeService.KIND_CAM_AUDIO ||
                        kind == RealtimeService.KIND_SCREEN_AUDIO ||
                        kind == RealtimeService.KIND_BACK_CAMERA ||
                        kind == RealtimeService.KIND_CONTROL
                when {
                    sessionId.isBlank() -> {
                        failed = true
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "rt_bad_session"
                        )
                    }
                    (kind == RealtimeService.KIND_AUDIO ||
                        kind == RealtimeService.KIND_CAM_AUDIO ||
                        kind == RealtimeService.KIND_SCREEN_AUDIO) &&
                        !hasPermission(context, Manifest.permission.RECORD_AUDIO) -> {
                        failed = true
                        notification.showPermissionProblemNotification("microphone")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "microphone_permission_missing"
                        )
                    }
                    (kind == RealtimeService.KIND_CAMERA ||
                        kind == RealtimeService.KIND_CAM_AUDIO ||
                        kind == RealtimeService.KIND_BACK_CAMERA) &&
                        !hasPermission(context, Manifest.permission.CAMERA) -> {
                        failed = true
                        notification.showPermissionProblemNotification("camera")
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "camera_permission_missing"
                        )
                    }
                    (kind == RealtimeService.KIND_SCREEN ||
                        kind == RealtimeService.KIND_SCREEN_AUDIO ||
                        kind == RealtimeService.KIND_CONTROL) &&
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> {
                        failed = true
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "screenshot_requires_android_11"
                        )
                    }
                    (kind == RealtimeService.KIND_SCREEN ||
                        kind == RealtimeService.KIND_SCREEN_AUDIO ||
                        kind == RealtimeService.KIND_CONTROL) &&
                        !ScreenshotService.awaitEnabledAndConnected(context) -> {
                        failed = true
                        // v1.23.7: same cold-start race fix + honest verdict
                        // as the one-shot screenshot branch above.
                        val reason = screenshotGateReason(context)
                        if (reason == "screenshot_service_disabled") {
                            notification.showPermissionProblemNotification(
                                "Screenshot (Accessibility service)"
                            )
                        }
                        app.firestoreRepository.markSignalFailed(signal.signalId, reason)
                    }
                    // v1.22.16: CONTROL is EXEMPT from the overlay hard-fail —
                    // a phone without "Display over other apps" still gets a
                    // working (silent) control session through the direct
                    // branch below; only the trampoline-launched one carries
                    // the microphone.
                    needsForeground && !hasOverlay(context) &&
                        kind != RealtimeService.KIND_CONTROL -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for realtime audio/camera/screen)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    // v1.22.16: the trampoline branch now carries the overlay
                    // check ITSELF (it used to be implied by the fail branch
                    // above): a CONTROL session on a phone WITHOUT the overlay
                    // must fall THROUGH to the direct start below — sending it
                    // here anyway would launch a trampoline the OS silently
                    // blocks (no background activity launch without the
                    // overlay), mark the signal delivered and strand the
                    // session. With the overlay, CONTROL rides the trampoline
                    // like every mic/camera kind — that is the path whose
                    // resumed activity makes its microphone legal.
                    // v1.22.27: below Android 14 the resumed-activity hop is
                    // NOT required (no while-in-use restriction) — those
                    // sessions fall through to the direct-first else-branch
                    // below so the kid phone shows NOTHING (an activity
                    // launch on top of YouTube kicks it to picture-in-
                    // picture, the exact stealth leak the owner reported).
                    needsForeground &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        hasOverlay(context) -> {
                        failed = !runCatching {
                            context.safeStartActivity(
                                trampolineIntent(
                                    context, signal.signalId, action = "start_rt",
                                    rtSession = sessionId, rtKind = kind,
                                    timestamp = signal.createdAt,
                                )
                            )
                        }.isSuccess
                        if (failed) app.firestoreRepository.markSignalFailed(
                            signal.signalId, "rt_launch_failed"
                        )
                    }
                    else -> {
                        // v1.7.5: Android 12+ refuses a background FGS start when
                        // this signal arrived via the fallback listener. The
                        // overlay trampoline (resumed activity => legal start)
                        // recovers it — the same path audio/camera sessions use.
                        val direct = runCatching {
                            RealtimeService.start(context, sessionId, kind, signal.createdAt)
                        }
                        failed = if (direct.isSuccess) {
                            false
                        } else if (hasOverlay(context)) {
                            !runCatching {
                                context.safeStartActivity(
                                    trampolineIntent(
                                        context, signal.signalId, action = "start_rt",
                                        rtSession = sessionId, rtKind = kind,
                                        timestamp = signal.createdAt,
                                    )
                                )
                            }.isSuccess
                        } else {
                            true
                        }
                        if (failed) app.firestoreRepository.markSignalFailed(
                            signal.signalId, "rt_start_failed"
                        )
                    }
                }
            }

            // v1.7.4 APP USAGE — kid returns which apps were used in the last
            // 24 h (foreground minutes per app), granted the holder allowed
            // "Usage access" in the system special-access settings. The report
            // is built + encrypted here and written into the signal doc; the
            // owner's phone displays it and wipes the cloud copy.
            SignalType.usage_report -> {
                when {
                    !app.permissionManager.isUsageAccessGranted() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "App usage (Usage access in special app access)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "usage_access_missing"
                        )
                    }
                    else -> {
                        val report = runCatching {
                            UsageReporter.build24hReport(context)
                        }.getOrNull()
                        if (report == null) {
                            failed = true
                            app.firestoreRepository.markSignalFailed(
                                signal.signalId, "usage_report_failed"
                            )
                        } else {
                            // v1.22.25 (audit 3.1): a network-failed upload used
                            // to fall through to "delivered" — the owner saw an
                            // empty report with a ✓. Mirror the report==null
                            // failure path instead.
                            val uploaded = app.firestoreRepository.updateSignalUsage(
                                signal.signalId, report
                            )
                            if (uploaded.isFailure) {
                                failed = true
                                app.firestoreRepository.markSignalFailed(
                                    signal.signalId, "usage_upload_failed"
                                )
                            }
                        }
                    }
                }
            }

            // v1.9.0 REMOTE SCREEN LOCK — the device admin (activated during
            // setup, force-lock policy declared since v1.5.1) locks the
            // screen RIGHT NOW. No trampoline, no foreground service —
            // lockNow() is legal from any background context with an active
            // admin. Delivered = locked.
            SignalType.lock_now -> {
                // v1.23.99 (field report "phone akai lock hosse bar bar"):
                // THE STALE-LOCK GUARD — the lock_now twin of v1.23.80's
                // stale-ring guard. A lock_now doc whose delivered-mark
                // failed both lanes (dead Firestore channel + refused
                // bridge write on a half-broken session) stays non-terminal
                // for its whole 24 h TTL while the delivery safety nets
                // keep serving it — and since lockNow() runs NO foreground
                // service (the one command that finishes instantly, then
                // darkens the screen and loses its process priority), the
                // terminal write is disproportionately likely to die with
                // the process. Every time the 30-min dedupe window expired,
                // the next catch-up re-dispatched the SAME doc and the
                // screen locked AGAIN, mid-use, with nobody sending
                // anything — every ~30-45 min for up to 24 h. Past the
                // 10-min window the owner's own screen has already given up
                // (observeLockResult ceiling): skip the DPM lock and fall to
                // the tail's delivered ladder so the honest terminal lands
                // and the re-serving stops.
                val lockAgeMs = SignalClock.nowMs() - signal.createdAt
                if (staleLockVerdict(lockAgeMs)) {
                    Log.i(
                        TAG,
                        "Lock signal ${signal.signalId} arrived ${lockAgeMs / 1000}s old — " +
                            "past the ${Constants.LOCK_FRESH_MS / 60_000L}-min lock " +
                            "window; NOT locking (stale)"
                    )
                    // The tail below marks delivered (3-attempt ladder +
                    // presence-tick park) — deliberately NOT skipped.
                } else {
                val pm = app.permissionManager
                when {
                    !pm.isDeviceAdminEnabled() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Device admin (needed for remote screen lock)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "device_admin_missing"
                        )
                    }
                    else -> {
                        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
                            as? android.app.admin.DevicePolicyManager
                        if (dpm == null) {
                            failed = true
                            app.firestoreRepository.markSignalFailed(
                                signal.signalId, "lock_failed"
                            )
                        } else {
                            // Plain lockNow(): locks through ANY active admin
                            // holding the force-lock policy (ours is the only
                            // one the holder activated). The ComponentName
                            // variant does not exist in the public SDK.
                            val locked = runCatching { dpm.lockNow() }.isSuccess
                            if (!locked) {
                                failed = true
                                app.firestoreRepository.markSignalFailed(
                                    signal.signalId, "lock_failed"
                                )
                            }
                        }
                    }
                }
                } // v1.23.99: end of the fresh-lock (locking) else-block
            }

            // v1.23.19 SECURITY POWERS — REMOTE WIPE (Find Hub parity).
            // DESTRUCTIVE + FINAL: dpm.wipeData(0) factory-resets this
            // phone (everything, including this app, is erased). The
            // owner's UI demands a typed "RESET" confirmation before the
            // signal is even sent. Order matters here: the reset kills
            // this process, so the "delivered" ack is written FIRST
            // (bounded) and the normal tail ack is skipped — the owner
            // sees the wipe started, and no further report can ever come.
            SignalType.wipe_now -> {
                val pm = app.permissionManager
                when {
                    !pm.isDeviceAdminEnabled() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Device admin (needed for remote wipe)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "device_admin_missing"
                        )
                    }
                    else -> {
                        runCatching {
                            kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                                app.firestoreRepository.markSignalDelivered(signal.signalId)
                            }
                        }
                        // v1.23.21 POWER CONSOLE: the wipe dialog's "also erase
                        // the SD card / shared storage" checkbox rides the
                        // message field ("ext") — Find Hub's erase-external
                        // option for a phone whose photos live on a card.
                        val wipeExternal = signal.message.contains("ext", ignoreCase = true)
                        val reason = com.signal.receiver.admin.SecurityAdmin
                            .wipeNow(context, wipeExternal)
                        if (reason != null) {
                            // We survived — report the refusal honestly (the
                            // pre-ack above is superseded by the failed write).
                            failed = true
                            skipDelivered = false
                            app.firestoreRepository.markSignalFailed(signal.signalId, reason)
                        } else {
                            skipDelivered = true
                        }
                    }
                }
            }

            // v1.23.19 SECURITY POWERS — REMOTE PASSWORD CHANGE (Find Hub
            // parity): dpm.resetPassword replaces this phone's screen-unlock
            // PIN/password with the owner-chosen one riding in the message
            // field. The moment it is applied the PIN is WIPED from the
            // cloud doc (it must not linger); failures carry honest reasons
            // so the owner can retry with a different PIN.
            SignalType.set_password -> {
                val pm = app.permissionManager
                // v1.23.46 (audit F-04): the PIN arrives RSA-sealed when the
                // owner could see this phone's linkPublicKey — "rsa1:<b64>"
                // opened with THIS phone's private key. The legacy plaintext
                // form stays readable for pre-v1.23.46 owners.
                val rawMessage = signal.message.trim()
                val pin = if (rawMessage.startsWith("rsa1:")) {
                    com.signal.receiver.firebase.AccountLinker
                        .decryptStringWithLocalKey(context, rawMessage.removePrefix("rsa1:"))
                        ?.trim()?.takeIf { it.isNotEmpty() }
                        // A sealed PIN we cannot open is a hard failure —
                        // never fall through to treating the ciphertext as
                        // the PIN (it would be applied as a lock-screen
                        // password!).
                        ?: run {
                            failed = true
                            app.firestoreRepository.markSignalFailed(
                                signal.signalId, "password_decrypt_failed"
                            )
                            // v1.23.46 (audit F-25): every terminal path
                            // wipes the message field — sealed or not, the
                            // payload must not sit in the doc for the 24 h
                            // TTL after the command is DONE.
                            runCatching {
                                kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                                    app.firestoreRepository.clearSignalMessageField(signal.signalId)
                                }
                            }
                            null
                        }
                } else {
                    rawMessage
                }
                // v1.23.46 (audit F-25): one helper, every exit — the PIN
                // (plaintext legacy form especially) is scrubbed from the
                // cloud doc on success AND on every failure; only the
                // decrypt-failure path above already did its own clear.
                suspend fun scrubPinFromDoc() {
                    runCatching {
                        kotlinx.coroutines.withTimeoutOrNull(4_000L) {
                            app.firestoreRepository.clearSignalMessageField(signal.signalId)
                        }
                    }
                }
                if (pin != null) when {
                    !com.signal.receiver.admin.SecurityAdmin.isValidUnlockPin(pin) -> {
                        failed = true
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "password_invalid"
                        )
                        scrubPinFromDoc()
                    }
                    !pm.isDeviceAdminEnabled() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Device admin (needed for remote password change)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "device_admin_missing"
                        )
                        scrubPinFromDoc()
                    }
                    else -> {
                        val reason =
                            com.signal.receiver.admin.SecurityAdmin.setUnlockPassword(context, pin)
                        if (reason != null) {
                            failed = true
                            app.firestoreRepository.markSignalFailed(signal.signalId, reason)
                        }
                        // v1.23.46 (audit F-25): success or apply-failure, the
                        // scrub runs on BOTH (it used to run only on success —
                        // a refused PIN lived in the doc up to the 24 h TTL).
                        scrubPinFromDoc()
                    }
                }
            }

            // v1.23.19 SECURITY POWERS — CAMERA BLOCK (the Find Hub extra):
            // dpm.setCameraDisabled blocks/unblocks this phone's cameras
            // system-wide. Message carries "on"/"off" (the callrec_toggle
            // shape). The local flag mirrors the state so the owner-ordered
            // capture paths know when to lift it temporarily
            // (SecurityAdmin.acquireCameraUnblock), and the heartbeat's
            // ensureCameraBlock re-asserts the block from the owner's
            // camBlockedOn device-doc field — a missed signal self-heals.
            SignalType.camera_block -> {
                val on = !signal.message.lowercase().contains("off")
                runCatching {
                    app.settingsStore.setCameraBlocked(on)
                    val reason =
                        com.signal.receiver.admin.SecurityAdmin.applyCameraBlock(context, on)
                    if (reason != null) error(reason)
                }.onFailure {
                    Log.e(TAG, "camera_block handler failed: ${it.message}")
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, it.message ?: "camera_block_failed"
                    )
                }
            }

            // v1.23.21 POWER CONSOLE — every remaining device-admin power
            // through ONE signal: the message field carries a single
            // "key=value" pair ("cb=1", "mf=5", "st=600000"…; the full key
            // list lives in AdminPowers). The owner already merge-wrote the
            // whole powerCfg into this phone's device doc (the camBlockedOn
            // discipline), so this fast path applies exactly one key and the
            // presence-tick ensure re-asserts the full state — a signal this
            // phone missed while offline still applies within ~15 min.
            // Failures carry honest reasons (device_admin_missing,
            // write_settings_missing, <power>_refused) so the owner's screen
            // can say exactly what the other phone refused.
            SignalType.admin_power -> {
                val msg = signal.message.trim()
                runCatching {
                    // v1.24.02 (the "admin power stronger" round): the message
                    // carries ONE "key=value" (every existing toggle) or SEVERAL
                    // "k1=v1;k2=v2" (the owner's LOCKDOWN / LIFT presets). The
                    // codec parses both; one key keeps the unchanged
                    // applyOneMerged path, several go through applyManyMerged
                    // (ONE whole-map write — see its doc).
                    val parsed = com.signal.receiver.admin.AdminPowers.parse(msg)
                    if (parsed.isEmpty()) error("power_bad_payload")
                    val ownDid = runCatching {
                        app.settingsStore.data.first().deviceId
                    }.getOrDefault("")
                    // v1.23.70 (audit #12): the MERGED apply — a keyguard
                    // family key is applied against this phone's STORED
                    // full cfg so the replacing setKeyguardDisabledFeatures
                    // call always writes the WHOLE policy (one-key maps
                    // wiped the sibling blocks for ~15 min; see
                    // AdminPowers.applyOneMerged). Non-keyguard keys are
                    // byte-identical to the old one-key apply.
                    val reason = if (parsed.size == 1) {
                        val (k, v) = parsed.entries.first()
                        com.signal.receiver.admin.AdminPowers.applyOneMerged(
                            app, ownDid, k, v,
                        )
                    } else {
                        com.signal.receiver.admin.AdminPowers.applyManyMerged(
                            app, ownDid, parsed,
                        )
                    }
                    if (reason != null) error(reason)
                }.onFailure {
                    Log.e(TAG, "admin_power handler failed: ${it.message}")
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, it.message ?: "admin_power_failed"
                    )
                }
            }

            // v1.23.40 ONE-SHOT WAKE NUDGE — the owner's automated re-push
            // for a one-shot command that hit a frozen-ROM window (see
            // SignalType.wake_nudge). The push itself woke this process;
            // the recovery used to ride entirely on FcmService's presence
            // tick -> SignalsListener.catchUp. v1.23.58: that recovery was
            // THROTTLED OUT in exactly the warm-process case the nudge
            // exists for — command A's FCM wake consumed the 4-min catch-up
            // slot minutes ago, so the nudge landed, ticked, and caught
            // up NOTHING; the still-waiting original command sat unseen
            // until the next heartbeat (the "screenshot ashar shathe shathe
            // abar pathale ar ashe na" bug). The nudge now forces ONE
            // bounded catch-up itself (FORCED_CATCHUP_MIN_GAP_MS-rate-
            // limited, dedupe/terminal-protected like every catch-up), so
            // whatever this kid missed is re-read and dispatched within
            // seconds of the nudge landing. Still executes nothing itself.
            SignalType.wake_nudge -> {
                runCatching { SignalsListener.catchUp(app, force = true) }
                    .onFailure { Log.w(TAG, "wake-nudge forced catch-up failed: ${it.message}") }
            }

            // v1.24.02 (the "deep sleep wake" round): the owner's WAKE
            // button. A dozing phone that got this far has ALREADY woken —
            // the FCM handler is running on it. The job is (1) hold the CPU
            // up for a bounded window so the owner's NEXT command lands on a
            // live process instead of a re-frozen one, (2) refresh presence
            // so the owner's "last seen" says now, and (3) the tail's
            // delivered ack IS the "I'm awake" report. Silent by design —
            // no screen, no sound: the kid phone is a disguised app and a
            // lit display at 3 am would give it away. No staleness guard: a
            // late wake is harmless (nothing destructive) and still tells the
            // truth — the phone IS awake now.
            SignalType.wake -> {
                runCatching {
                    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalReceiver::WakeHold")
                        ?.apply { acquire(Constants.WAKE_HOLD_MS) }
                }.onFailure { Log.w(TAG, "wake hold lock failed: ${it.message}") }
                // v1.25.02 (the "phone jege nai" round): the hold is now a
                // REAL foreground-service escort, not just the wake lock —
                // the field's freeze-class ROM freezes a CACHED process
                // even while it holds a partial wake lock (2026-11-28
                // evidence: the kid's heartbeat went silent for 31+ min
                // while the process still dispatched pushes), and a
                // running dataSync FGS is the one state the freezer leaves
                // alone. Reuses ScreenshotHoldService's escort (90 s
                // foreground + the shared warm-hold taper) — best-effort:
                // a refused start keeps the bare-lock behavior.
                runCatching {
                    com.signal.receiver.screenshot.ScreenshotHoldService.escort(context)
                }.onFailure { Log.w(TAG, "wake escort failed: ${it.message}") }
                // v1.25.02: the presence refresh is now ASYNC — the inline
                // tick could take 20-50 s on the stalled BD-NAT channel,
                // burning the whole FCM unfreeze window before the tail's
                // delivered ack ("I'm awake") could land; the owner read
                // "expired / phone unreachable" while the phone was up.
                // The escort + wake lock keep the process alive for the
                // async tick to finish under.
                SignalApp.get(context).appScope.launch {
                    runCatching { app.presenceTick() }
                        .onFailure { Log.w(TAG, "wake presence tick failed: ${it.message}") }
                }
                Log.i(TAG, "WAKE from owner — CPU held ${Constants.WAKE_HOLD_MS / 1000}s, presence refreshed")
            }

            // v1.9.0 CALLS + SMS — kid returns who called / texted (last 50
            // calls + 50 SMS, encrypted into this signal doc; the owner's
            // app displays it and wipes the cloud copy — usage_report flow).
            SignalType.callsms_report -> {
                when {
                    !app.permissionManager.hasCallSmsPermissions() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Calls & SMS (needed for the call/SMS report)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "callsms_permission_missing"
                        )
                    }
                    else -> {
                        val report = runCatching {
                            com.signal.receiver.calls.CallsSmsReporter.buildReport(context)
                        }.getOrNull()
                        if (report == null) {
                            failed = true
                            app.firestoreRepository.markSignalFailed(
                                signal.signalId, "callsms_report_failed"
                            )
                        } else {
                            // v1.22.25 (audit 3.1): see the usage_report branch.
                            val uploaded = app.firestoreRepository.updateSignalCalls(
                                signal.signalId, report
                            )
                            if (uploaded.isFailure) {
                                failed = true
                                app.firestoreRepository.markSignalFailed(
                                    signal.signalId, "callsms_upload_failed"
                                )
                            }
                        }
                    }
                }
            }

            // v1.23.0 AUTOMATIC CALL RECORDER — the owner flipped the kid's
            // call recording on/off. Message carries "on" or "off". The
            // local flag flips, the call-state watcher (un)registers, and
            // the normal "delivered" ack flows. The callRecOn device-doc
            // field is the slow-path source of truth synced at every
            // heartbeat, so a signal this phone missed while offline still
            // applies the moment it reconnects.
            SignalType.callrec_toggle -> {
                val on = !signal.message.lowercase().contains("off")
                runCatching {
                    app.settingsStore.setCallRecEnabled(on)
                    if (on) {
                        com.signal.receiver.calls.rec.CallRecController.start(context)
                    } else {
                        com.signal.receiver.calls.rec.CallRecController.stop()
                    }
                }.onFailure {
                    Log.e(TAG, "callrec_toggle handler failed: ${it.message}")
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, "callrec_toggle_failed"
                    )
                }
            }

            // v1.23.55 REMOTE MUTE — the owner silenced (or freed) this
            // phone's music / ring / notification streams. Message carries
            // "on" or "off" (the callrec_toggle shape). The ALARM stream is
            // NEVER touched: the ALERT alarm must still ring at FULL volume
            // on a muted phone (the owner's explicit rule). The phoneMuted
            // device-doc field is the slow-path source of truth synced at
            // every heartbeat, so a signal missed while offline still
            // applies the moment the phone reconnects.
            SignalType.mute_toggle -> {
                val on = !signal.message.lowercase().contains("off")
                runCatching {
                    // v1.23.70 (audit #13): an HONEST verdict — a partial
                    // mute (ROM refused the ring/notification volume, the
                    // usual DND-policy SecurityException) fails the signal
                    // with the machine reason instead of acking "delivered"
                    // on a phone that still rings.
                    val partial =
                        com.signal.receiver.audio.PhoneMuteController.apply(app, on)
                    if (partial != null) {
                        failed = true
                        app.firestoreRepository.markSignalFailed(signal.signalId, partial)
                    }
                }.onFailure {
                    Log.e(TAG, "mute_toggle handler failed: ${it.message}")
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, "mute_toggle_failed"
                    )
                }
            }

            // v1.9.0 NOTIFICATIONS — kid returns the notifications it captured
            // (WhatsApp / Messenger / everything, local 48 h buffer, encrypted
            // into this signal doc; the owner's app displays it and wipes the
            // cloud copy — usage_report flow).
            SignalType.notif_report -> {
                when {
                    !app.permissionManager.isNotificationListenerEnabled() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Notification access (needed for the notification report)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "notif_listener_disabled"
                        )
                    }
                    else -> {
                        val report = runCatching {
                            com.signal.receiver.notification.NotificationReporter.buildReport(context)
                        }.getOrNull()
                        if (report == null) {
                            failed = true
                            app.firestoreRepository.markSignalFailed(
                                signal.signalId, "notif_report_failed"
                            )
                        } else {
                            // v1.22.25 (audit 3.1): see the usage_report branch.
                            val uploaded = app.firestoreRepository.updateSignalNotif(
                                signal.signalId, report
                            )
                            if (uploaded.isFailure) {
                                failed = true
                                app.firestoreRepository.markSignalFailed(
                                    signal.signalId, "notif_upload_failed"
                                )
                            }
                        }
                    }
                }
            }

            // v1.12.0 FILE MANAGER — real-time directory listing. The path to
            // list rides in the signal's message field ("root" = storage
            // root). Routed through the FileService foreground service via
            // the overlay trampoline so (a) it is legal on Android 12+ via
            // the fallback-listener path too, and (b) the service's 4-min
            // warm-hold keeps folder-to-folder browsing snappy on aggressive
            // ROMs (the v1.10.9 lesson — without it every second tap waits
            // for a frozen phone to thaw).
            SignalType.file_browse -> {
                when {
                    !app.permissionManager.hasAllFilesAccess() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "All files access (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "file_access_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard — see the live_audio branch.
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "File browse ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, FileService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(FileService.EXTRA_ACTION, FileService.ACTION_BROWSE)
                                .apply { if (signal.message.isNotBlank()) putExtra(FileService.EXTRA_PATH, signal.message) }
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId,
                                action = "file_browse",
                                message = signal.message,
                                timestamp = signal.createdAt,
                            ),
                            "file_browse_launch_failed",
                        )
                    }
                }
            }

            // v1.12.0 FILE MANAGER — stream ONE file back in encrypted
            // chunks (path in the message field). Same service + trampoline
            // pattern as browse; the download runs on Dispatchers.IO inside
            // the service with a wake lock, so a big file survives hostile
            // power management.
            SignalType.file_download -> {
                when {
                    !app.permissionManager.hasAllFilesAccess() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "All files access (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "file_access_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard — see the live_audio branch.
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "File download ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, FileService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(FileService.EXTRA_ACTION, FileService.ACTION_DOWNLOAD)
                                .apply { if (signal.message.isNotBlank()) putExtra(FileService.EXTRA_PATH, signal.message) }
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId,
                                action = "file_download",
                                message = signal.message,
                                timestamp = signal.createdAt,
                            ),
                            "file_download_launch_failed",
                        )
                    }
                }
            }

            // v1.16.0 PHOTO PEEK — same trampoline as download, but the kid
            // decodes + compresses the image on ITS phone and streams back
            // only a <=1080px preview the owner shows inline (no download).
            SignalType.file_peek -> {
                when {
                    !app.permissionManager.hasAllFilesAccess() -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "All files access (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "file_access_missing"
                        )
                    }
                    !hasOverlay(context) -> {
                        failed = true
                        notification.showPermissionProblemNotification(
                            "Display over other apps (needed for the file manager)"
                        )
                        app.firestoreRepository.markSignalFailed(
                            signal.signalId, "overlay_permission_missing"
                        )
                    }
                    else -> {
                        // v1.11.0 cancel-guard — see the live_audio branch.
                        val cancelled = app.firestoreRepository
                            .readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                        if (cancelled == SignalStatus.stopped) {
                            Log.i(
                                TAG,
                                "Photo peek ${signal.signalId} cancelled by owner " +
                                    "before pickup — not starting"
                            )
                            return
                        }
                        failed = !launchCapture(
                            app, context, signal.signalId,
                            Intent(context, FileService::class.java)
                                .putExtra("signalId", signal.signalId)
                                .putExtra(FileService.EXTRA_ACTION, FileService.ACTION_PEEK)
                                .apply { if (signal.message.isNotBlank()) putExtra(FileService.EXTRA_PATH, signal.message) }
                                .putExtra("createdAt", signal.createdAt),
                            trampolineIntent(
                                context, signal.signalId,
                                action = "file_peek",
                                message = signal.message,
                                timestamp = signal.createdAt,
                            ),
                            "file_peek_launch_failed",
                        )
                    }
                }
            }

            SignalType.account_link -> {
                // v1.19.0 — the owner remotely delivered the shared account
                // to this phone (RSA-encrypted to OUR public key). Everything
                // happens invisibly in the background: fetch + decrypt the
                // credentials, sign in, derive the media key, mark the device
                // doc linked, DELETE the credential doc. No notification, no
                // UI, nothing the holder of this phone can see.
                skipDelivered = true
                var ok = runCatching {
                    com.signal.receiver.firebase.AccountLinker
                        .handleLinkSignal(app, signal.signalId)
                }.getOrElse {
                    Log.e(TAG, "account_link handler crashed: ${it.message}")
                    false
                }
                if (!ok) {
                    // v1.19.1: under the LOCKED rules an unlinked phone
                    // cannot READ the signal doc (getSignalPayloadAndSender
                    // denied — the v1.23.48 cleanup removed the dead
                    // getSignalPayload twin the old comment named)
                    // — the direct path dies above. Fetch the same ciphertext
                    // through the WORKER pairing channel instead, which
                    // serves pending account_link docs to the anonymous
                    // session that registered this device.
                    ok = runCatching {
                        com.signal.receiver.firebase.PairLinkClient.pollOnce(app)
                    }.getOrElse {
                        Log.e(TAG, "account_link worker-pair fallback failed: ${it.message}")
                        false
                    }
                }
                if (!ok) {
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, "account_link_failed"
                    )
                }
            }

            SignalType.alarm, SignalType.both -> {
                // v1.23.80 (field report "emni i ektu por por alarm baje"):
                // THE STALE-RING GUARD. An alarm doc nobody picked up (frozen
                // process, the stalled BD-NAT channel, ROM-throttled FCM)
                // stays non-terminal for its whole 24 h TTL while the
                // delivery safety nets keep serving it — so this branch used
                // to ring LONG after the owner pressed the button, and when
                // the delivered-mark failed both lanes (dead Firestore
                // channel + refused bridge write) the SAME doc re-rang every
                // ~30-45 min as each dedupe window expired. Past the 10-min
                // window the owner's own screen has already given up
                // (observeStatus watchdog) — skip the siren, keep the message
                // half of a BOTH, and fall to the tail's delivered ladder so
                // the honest terminal lands and the re-serving stops.
                val alarmAgeMs = SignalClock.nowMs() - signal.createdAt
                if (staleRingVerdict(alarmAgeMs)) {
                    Log.i(
                        TAG,
                        "Alarm signal ${signal.signalId} arrived ${alarmAgeMs / 1000}s old — " +
                            "past the ${Constants.ALARM_RING_FRESH_MS / 60_000L}-min ring " +
                            "window; NOT ringing (stale)"
                    )
                    if (signal.type == SignalType.both) {
                        // The message half of a stale BOTH is still worth a
                        // quiet notification; only the siren half expired.
                        runCatching { notification.showMessageNotification(signal) }
                            .onFailure {
                                Log.w(TAG, "stale BOTH message notification failed: ${it.message}")
                            }
                    }
                    // The tail below marks delivered (3-attempt ladder +
                    // presence-tick park) — deliberately NOT skipped.
                } else {
                // v1.22.14 CANCEL-GUARD (the race the owner hit): the owner
                // can press STOP REMOTE ALARM (or the identify-ring's 6 s
                // auto-stop fires) BEFORE a frozen phone picked the ALARM
                // signal up. FCM does not guarantee ordering, and the stop
                // can even overtake the alarm through the fallback listener
                // — without this guard the late-landing alarm then rang
                // ORPHANED (nobody was going to stop it; on Android 13+ the
                // kid cannot even stop it locally). The owner's STOP marks
                // the still-undelivered alarm doc status=stopped (the same
                // cancel-before-pickup the LIVE paths have had since
                // v1.11.0) — honor it here: skip the ring entirely. An
                // unreadable doc (offline) stays optimistic, exactly like
                // the live_* branches.
                val cancelled = runCatching {
                    app.firestoreRepository.readSignalStatus(signal.signalId, CANCEL_GUARD_READ_MS)
                }.getOrNull()
                if (cancelled == SignalStatus.stopped) {
                    Log.i(
                        TAG,
                        "Alarm signal ${signal.signalId} cancelled by owner before " +
                            "pickup — not ringing"
                    )
                    // The wake WAS processed (correctly declined) — delivered
                    // is the honest terminal, so the owner's watcher does not
                    // sit on "waiting…" for the 24 h TTL.
                    runCatching { app.firestoreRepository.markSignalDelivered(signal.signalId) }
                        .onFailure { Log.w(TAG, "Could not mark delivered: ${it.message}") }
                    return
                }
                // v1.7.5: a direct background FGS start throws on Android 12+
                // when the signal arrived via the fallback listener (no FCM
                // window). Fall back to the overlay trampoline — from a resumed
                // activity the start is legal on every Android version. Only
                // report failure when BOTH paths were refused.
                var started = runCatching { engine.startForSignal(signal) }.isSuccess
                if (!started && hasOverlay(context)) {
                    started = runCatching {
                        context.safeStartActivity(
                            trampolineIntent(
                                context, signal.signalId, action = "start_alarm",
                                title = signal.title, message = signal.message,
                                signalType = signal.type.name, sender = signal.sender,
                                timestamp = signal.createdAt,
                            )
                        )
                    }.isSuccess
                }
                if (!started) {
                    failed = true
                    app.firestoreRepository.markSignalFailed(
                        signal.signalId, "alarm_start_failed"
                    )
                }
                // The AlarmService builds the foreground notification with the
                // full-screen intent — no need to post a separate one.
                } // v1.23.80: end of the fresh-alarm (ringing) else-block
            }

            // v1.23.33 (audit M-52): an unknown SignalType used to fall
            // through the whole dispatch doing NOTHING and still land the
            // tail's "delivered" write — a future type (new owner app on an
            // old kid phone) read as delivered on the owner's screen while
            // nothing ran. The honest terminal for a type this build has no
            // branch for is failed, with the type name in the reason. Today
            // every enum value has a branch so this is pure future-proofing:
            // the day someone adds a SignalType without a handler, CI + the
            // field both say so instead of lying.
            else -> {
                failed = true
                Log.w(TAG, "Unhandled SignalType '${signal.type}' for ${signal.signalId} — marking failed")
                app.firestoreRepository.markSignalFailed(
                    signal.signalId, "unhandled_signal_type_${signal.type}"
                )
            }
        }

        // v1.23.58 — schedule the POST-SIGNAL SWEEP (10 s, forced, see
        // SignalsListener.schedulePostSignalSweep): the owner's next command
        // can land in Firestore WHILE this one is still being processed — or
        // exactly as the watch stream bounces under the capture/upload burst —
        // and the listener's reattach blind window plus the 4-min catch-up
        // throttle used to swallow it until the next 15-min heartbeat. The
        // sweep re-reads the queue once through the request path and picks up
        // anything missed. Runs on ALL delivery paths (this is the funnel);
        // duplicates return at step 1 above, so it can never self-loop.
        runCatching { SignalsListener.schedulePostSignalSweep(app) }
            .onFailure { Log.w(TAG, "post-signal sweep scheduling failed: ${it.message}") }

        // 4. Mark delivered.
        if (!failed && !skipDelivered) {
            // v1.23.33 (audit M-51): the terminal write is no longer
            // fire-and-forget. A failure left the doc non-TERMINAL; once
            // the 30-minute dedupe window passed, a later catch-up pass
            // re-dispatched the signal — an alarm could re-fire ~30+
            // minutes after the fact, all by itself. Bounded backoff now
            // (2 s / 8 s); if it still fails, the next presence tick
            // retries once more via markPendingDelivered.
            app.appScope.launch {
                var attempt = 0
                while (attempt < 3) {
                    val ok = runCatching {
                        withTimeoutOrNull(10_000L) {
                            app.firestoreRepository.markSignalDelivered(signal.signalId)
                        }
                    }.getOrNull()?.isSuccess == true
                    if (ok) return@launch
                    attempt++
                    Log.w(TAG, "delivered-mark attempt $attempt/3 failed for ${signal.signalId}")
                    if (attempt < 3) kotlinx.coroutines.delay(if (attempt == 1) 2_000L else 8_000L)
                }
                // Still failing — park it for the next presence tick.
                pendingDeliveredRetry.add(signal.signalId)
            }
        }
    }

    /** v1.23.33 (audit M-51): delivered-writes that failed all 3 attempts;
     *  the presence tick retries them once before its heartbeat. */
    private val pendingDeliveredRetry =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Called by the presence tick — drain failed delivered-marks. */
    fun retryPendingDelivered(app: com.signal.receiver.SignalApp) {
        if (pendingDeliveredRetry.isEmpty()) return
        val ids = pendingDeliveredRetry.toList()
        pendingDeliveredRetry.clear()
        app.appScope.launch {
            ids.forEach { id ->
                // v1.23.47 (full-project audit F-14): the re-queue below used
                // to be DEAD CODE — markSignalDelivered RETURNS a Result (it
                // never throws) and withTimeoutOrNull RETURNS null on a
                // timeout, so the old runCatching{}.onFailure{} could never
                // fire: a still-failing delivered-mark was drained from the
                // set and silently lost, and the one-shot catch-up
                // re-dispatch that M-51 built this park for came right back
                // for exactly these ids (an alarm could re-fire ~30+ minutes
                // after the fact once the dedupe window passed). The Result
                // is inspected now: null (timeout) or a failed Result
                // re-queues for the next presence tick.
                val ok = runCatching {
                    withTimeoutOrNull(10_000L) {
                        app.firestoreRepository.markSignalDelivered(id)
                    }
                }.getOrNull()?.isSuccess == true
                if (!ok) {
                    Log.w(
                        TAG,
                        "delivered retry failed again for $id — re-queued for the next presence tick"
                    )
                    pendingDeliveredRetry.add(id)
                }
            }
        }
    }
}
