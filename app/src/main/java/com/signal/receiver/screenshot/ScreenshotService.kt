package com.signal.receiver.screenshot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.signal.receiver.SignalApp
import com.signal.receiver.camera.CameraService
import com.signal.receiver.camera.DimWakeActivity
import com.signal.receiver.realtime.ControlProtocol
import com.signal.receiver.realtime.RealtimeSignaling
import com.signal.receiver.firebase.SignalBridgeClient
import com.signal.receiver.unlock.PatternRecorder
import com.signal.receiver.unlock.UnlockRecorder
import com.signal.receiver.ui.control.UnlockGesture
import com.signal.receiver.ui.control.UnlockGestureStore
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.LiveStream
import com.signal.receiver.util.PhotoUploadPlanner
import com.signal.receiver.util.Realtime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import com.signal.receiver.util.safeStartActivity

/**
 * Accessibility service that enables REMOTE SCREENSHOT capture.
 *
 * How it works:
 *  - The user enables this service ONCE in Android's Accessibility settings
 *    (one-time setup — it stays enabled across reboots; no repeated prompts).
 *  - When a `screenshot` signal arrives (FCM → SignalHandler), we call
 *    [AccessibilityService.takeScreenshot] (API 30+), which needs no dialog
 *    and no extra permission once the service is enabled.
 *  - The captured frame is downscaled + JPEG-compressed (kept well under the
 *    Firestore 1 MiB document limit) and written to the signal document as
 *    `screenshotBase64`, where the sender-side listener picks it up.
 *
 * Why an accessibility service (and not MediaProjection):
 *  - MediaProjection requires a user consent dialog for EVERY capture session,
 *    which would defeat remote/silent triggering.
 *  - AccessibilityService.takeScreenshot is the only silent, consent-free
 *    capture path Android offers — and it is exactly what this app needs for
 *    an owner controlling their own device.
 *
 * Notes:
 *  - Requires Android 11 (API 30). Older devices get a clear failure reason
 *    ("screenshot_requires_android_11") instead of a silent no-op.
 *  - FULL build: requests NO accessibility events, reads no window content,
 *    and only responds to the explicit screenshot command (config XML).
 *  - v1.23.0: the AUTO-GRANT BOT is REMOVED (owner request — the service
 *    never presses prompts on the user's behalf anymore), so the kid
 *    flavor's extra window subscriptions were pure legacy; v1.23.7 finally
 *    slimmed the kid config to match this minimal service (capture +
 *    screen control only, no events, no window content).
 *  - v1.23.27: the kid flavor's config re-adds event types and
 *    canRetrieveWindowContent for the KID-side unlock recorder — v1.23.29
 *    grew the set to THREE (typeViewClicked + typeAnnouncement for the
 *    keyguard PIN pad's digit buttons, label + bounds, plus
 *    typeWindowContentChanged for the pattern recorder's per-dot events).
 *    The FULL build's config is untouched: it still requests no events and
 *    reads no content. The recorder itself is kid-only at runtime
 *    (AppMode.KID gate below) and compile-time dead in the full flavor.
 *    (Round 2 fix, screenshot#3: the old text here said "EXACTLY TWO" —
 *    stale since v1.23.29 added the pattern lane's third event type.)
 */
class ScreenshotService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Screenshot accessibility service connected")
        // v1.25.01 (the correct-PIN round): one-shot backfill — older
        // builds saved trails whose label-less digit presses carried a
        // POSITION but no digit annotation, so the owner read an
        // incomplete PIN ("195" for 1953). The phone's own recorded
        // trails already learn the real keypad geometry
        // (UnlockGestureStore.digitPositions); annotate what can be
        // annotated, in place, once. Kid flavor only — the owner's own
        // phone holds no kid trails to fix.
        if (AppMode.KID) {
            SignalApp.get(this).appScope.launch(Dispatchers.IO) {
                runCatching {
                    UnlockGestureStore.migrateDigitAnnotations(
                        this@ScreenshotService,
                        includeBlankTargetGroup = true,
                    )
                }.onFailure { Log.w(TAG, "digit backfill failed: ${it.message}") }
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        saveOpenUnlockBurst()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        saveOpenUnlockBurst()
        // v1.23.33 (kid ANR batch): retire the two helper threads with the
        // service instance (it is going away for good).
        runCatching { captureExecutorImpl.shutdown() }
        runCatching { patternThread.quitSafely() }
        super.onDestroy()
    }

    /** Service going away with a burst mid-typing — save what is real. */
    private fun saveOpenUnlockBurst() {
        if (!AppMode.KID) return
        runCatching { unlockRecorder.closeNow() }.getOrNull()?.let { persistUnlockBurst(it) }
        runCatching { patternRecorder.closeNow() }.getOrNull()?.let { persistPattern(it) }
    }

    // v1.23.0: the auto-grant bot is gone; events are not consumed.
    // v1.23.27: KID flavor only — the unlock recorder eats the keyguard's
    // digit clicks + wrong-PIN announcements (full build: still a no-op,
    // its config requests no events at all).
    // v1.23.30 shipped a bot resurrection; v1.23.31 removed it again by
    // the owner's explicit direction ("অটো পারমিশনের দরকার নাই" — the
    // parent grants every permission by hand; the service consumes only
    // the recorder paths below).
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!AppMode.KID) return // compile-time dead in the full flavor
        if (event == null) return
        runCatching { handleUnlockRecordEvent(event) }
            .onFailure { Log.w(TAG, "unlock-record event failed: ${it.message}") }
    }

    override fun onInterrupt() { /* no-op */ }

    // =====================================================================
    // v1.23.27 KID-SIDE UNLOCK RECORDER — see UnlockRecorder. Every digit
    // press on the keyguard arrives here as TYPE_VIEW_CLICKED from the
    // system UI (label + bounds); a wrong-PIN nag arrives as
    // TYPE_ANNOUNCEMENT. Bursts become saved recordings in the
    // phone's private store, and the owner PULLs them from the Unlock
    // Replay screen. While a control session is live (owner driving /
    // replaying) everything is ignored — injected taps are not the
    // holder's fingers.
    // =====================================================================

    /** Kid-only state machine (kid flavor: exactly one instance). */
    private val unlockRecorder = UnlockRecorder()

    /** v1.23.29: kid-only PATTERN state machine (see PatternRecorder). */
    private val patternRecorder = PatternRecorder()

    /**
     * v1.23.33 (kid ANR batch): the pattern-recorder's pad snapshot (the
     * keyguard view-tree walk) and its 120 ms ticker used to ride the
     * accessibility service's MAIN looper — the same looper that must
     * answer every a11y event and every service callback inside the ANR
     * deadline. They now run on this dedicated thread; events and ticks
     * arrive FIFO on one looper, so the recorder's ordering guarantees
     * are untouched.
     */
    private val patternThread = HandlerThread("pattern-rec").apply { start() }
    private val patternHandler = Handler(patternThread.looper)

    /**
     * v1.23.33 (kid ANR batch): takeScreenshot callbacks used to be
     * delivered on the MAIN executor — the full-screen hardware→software
     * bitmap copy (a ~10 MB GPU→CPU readback) ran inline there for the
     * one-shot, live-screen and realtime screen/control pumps. One
     * dedicated thread delivers all of them now; the three callers share
     * ONE queue, so their calls still never overlap (the rate gate's
     * invariant moves with it, off the a11y main looper).
     *
     * v1.23.69 (stability round): the executor is handed to the FRAMEWORK
     * — AccessibilityService.takeScreenshot delivers its result through
     * executor.execute(r) from the system's own callback dispatch. After
     * onDestroy()'s shutdown() a late in-flight delivery (service toggled
     * off / ROM unbind mid-capture) threw RejectedExecutionException ON
     * THE MAIN THREAD — uncaught, whole-process crash. The handle below
     * keeps shutdown()'s thread-retirement while SWALLOWING any
     * post-shutdown framework dispatch instead of letting it kill the
     * process; the capture it belonged to is already unsalvageable with
     * the service gone.
     */
    private val captureExecutorImpl = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shot-capture")
    }
    private val captureExecutor: Executor = Executor { r ->
        runCatching { captureExecutorImpl.execute(r) }
            .onFailure {
                Log.w(TAG, "late capture delivery dropped (service gone): ${it.message}")
            }
    }

    /** Guard against scheduling the pattern ticker twice. */
    @Volatile private var patternTickScheduled = false

    /** Guard against scheduling the keyguard poll twice. */
    @Volatile private var keyguardPollScheduled = false

    /** The system packages allowed to feed the recorder (keyguard owners). */
    private val keyguardEventPackages = setOf(
        "com.android.systemui",
        "com.huawei.systemui",
        "android",
    )

    /** v1.23.29: looser gate for the pattern arm — any SystemUI-ish owner. */
    private fun isKeyguardishPackage(pkg: String): Boolean =
        pkg in keyguardEventPackages ||
            pkg.endsWith(".systemui") ||
            pkg.endsWith(".keyguard")

    private fun handleUnlockRecordEvent(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString() ?: return
        if (!isKeyguardishPackage(pkg)) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                // Only a LOCKED keyguard counts — SystemUI also clicks QS
                // tiles, dialogs and the shade while the phone is open.
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                val lockedNow = km?.isKeyguardLocked == true
                // v1.23.33 (audit M-37): a11y batches events (~100 ms) —
                // the tap that COMPLETES the PIN can arrive when the
                // keyguard has ALREADY flipped to unlocked. It used to be
                // dropped, truncating every successful trail and saving it
                // as "not-unlocked" — the one trail the owner wanted was
                // the one this lost. With a burst open the click is still
                // recorded, and the unlocked state closes it as the winner.
                if (!lockedNow && !unlockRecorder.hasOpenBurst()) return
                val label = buildString {
                    event.text?.forEach { append(it).append(' ') }
                    append(event.contentDescription ?: "")
                }
                val digit = UnlockRecorder.digitFrom(label)
                // v1.25.01: keypadish is now needed on EVERY non-digit
                // click, not just the burst-opening gate — the grace
                // merge (a burst that already saw its unlock) admits
                // digit-labeled or keypadish clicks only, so a QS tile
                // or notification tap after the unlock can never join
                // the winning trail.
                val keypadish = digit == null && run {
                    val srcCls = runCatching {
                        event.className?.toString()?.lowercase()
                    }.getOrNull()
                    srcCls != null &&
                        (srcCls.contains("keypad") || srcCls.contains("keyboard"))
                }
                // v1.23.32 (audit H-10): a LOCKED keyguard still fires
                // clicks for everything on it — clock widget, camera /
                // assistant icons, the emergency button, notification
                // taps. Each used to OPEN an unlock trail and land in the
                // gesture store as a phantom "try". A burst may now open
                // only on keypad-ish input (a digit label, or a keypad /
                // keyboard-class source); anything else is only recorded
                // when a burst is ALREADY open (backspace / OK timing).
                if (digit == null && !keypadish && !unlockRecorder.hasOpenBurst()) {
                    return
                }
                var pos: Pair<Double, Double>? = null
                val src: AccessibilityNodeInfo? = runCatching { event.source }.getOrNull()
                if (src != null) {
                    runCatching {
                        val r = Rect()
                        src.getBoundsInScreen(r)
                        if (!r.isEmpty && r.width() > 0 && r.height() > 0) {
                            val size = realScreenSize()
                            val cx = (r.exactCenterX() / size.x).toDouble().coerceIn(0.0, 1.0)
                            val cy = (r.exactCenterY() / size.y).toDouble().coerceIn(0.0, 1.0)
                            pos = cx to cy
                        }
                    }
                }
                val burst = unlockRecorder.onDigitClick(
                    digit = digit,
                    nx = pos?.first,
                    ny = pos?.second,
                    unlockedNow = !lockedNow,
                    keypadish = keypadish,
                )
                if (burst != null) persistUnlockBurst(burst)
                if (!lockedNow && unlockRecorder.hasOpenBurst()) {
                    // The keyguard lifted mid-burst — v1.25.01: this ARMS
                    // the unlock grace (the recorder holds the burst open
                    // ~1.5 s for the completing digit's in-flight click
                    // instead of saving one digit short); the poll that
                    // keeps ticking finalizes it as the winner when the
                    // grace expires.
                    unlockRecorder.onKeyguardLocked(false)?.let { persistUnlockBurst(it) }
                }
                scheduleKeyguardPoll()
            }
            AccessibilityEvent.TYPE_ANNOUNCEMENT -> {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                if (km?.isKeyguardLocked != true) return
                val text = buildString {
                    event.text?.forEach { append(it).append(' ') }
                    append(event.contentDescription ?: "")
                }
                // v1.23.29 PATTERN ARM: any keyguard announcement may be
                // the localized "Pattern started" cue (AOSP fires it on
                // ACTION_DOWN, right after the first dot's add event) —
                // snapshot the pad now so the draw is seen from its first
                // dot, whatever the locale spells.
                if (!UnlockRecorder.controlSessionActive) {
                    // v1.23.33 (kid ANR batch): the pad BFS runs on the
                    // pattern thread — it used to ride the a11y MAIN looper
                    // right when SystemUI is busiest drawing the keyguard.
                    patternHandler.post {
                        val dots = snapshotPatternPad(null)
                        if (dots != null && dots.isNotEmpty()) {
                            patternRecorder.onSnapshot(dots, lockedNow = true)
                                ?.let { persistPattern(it) }
                        }
                        schedulePatternTick()
                    }
                }
                if (text.isNotBlank()) {
                    val burst = unlockRecorder.onAnnouncement(text)
                    if (burst != null) persistUnlockBurst(burst)
                    val pat = patternRecorder.onAnnouncement(text)
                    if (pat != null) persistPattern(pat)
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                // v1.23.29 PATTERN ARM: AOSP's LockPatternView fires one
                // content-change per dot added (notifyCellAdded ->
                // invalidateRoot); its virtual dot nodes carry the real
                // hit-rect bounds and lose ACTION_CLICK once used.
                val cls = event.className?.toString()?.lowercase() ?: ""
                if (!cls.contains("pattern")) return
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                if (km?.isKeyguardLocked != true) return
                if (UnlockRecorder.controlSessionActive) return
                val src = runCatching { event.source }.getOrNull()
                // v1.23.33 (kid ANR batch): pad snapshot + BFS on the
                // pattern thread (FIFO with the ticker) — off the a11y
                // MAIN looper while the keyguard is at its busiest.
                patternHandler.post {
                    val dots = snapshotPatternPad(src)
                    if (dots != null && dots.isNotEmpty()) {
                        patternRecorder.onSnapshot(dots, lockedNow = true)
                            ?.let { persistPattern(it) }
                    }
                    schedulePatternTick()
                }
            }
        }
    }

    /**
     * While a burst is open, poll the keyguard: locked->unlocked marks
     * the trail as THE one that worked; quiet-past-gap closes an
     * abandoned attempt; a live control session discards the burst
     * (mixed provenance). Main thread only, re-arms itself.
     */
    private fun scheduleKeyguardPoll() {
        if (keyguardPollScheduled) return
        keyguardPollScheduled = true
        mainHandler.postDelayed({
            keyguardPollScheduled = false
            if (UnlockRecorder.controlSessionActive) {
                unlockRecorder.discardOpenBurst()
                return@postDelayed
            }
            if (!unlockRecorder.hasOpenBurst()) return@postDelayed
            var burst = unlockRecorder.closeIfIdle()
            if (burst == null) {
                val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                burst = unlockRecorder.onKeyguardLocked(km?.isKeyguardLocked ?: true)
            }
            if (burst != null) persistUnlockBurst(burst)
            if (unlockRecorder.hasOpenBurst()) scheduleKeyguardPoll()
        }, KEYGUARD_POLL_MS)
    }

    /** Name + persist one finalized attempt into the phone's private store. */
    private fun persistUnlockBurst(burst: UnlockRecorder.RecordedBurst) {
        if (burst.steps.isEmpty()) return
        // v1.23.33 (audit M-42): the store write (file I/O) hops off the
        // a11y MAIN thread — this callback used to persist inline on every
        // finalized unlock attempt.
        SignalApp.get(this).appScope.launch(Dispatchers.IO) {
            runCatching {
                val time = runCatching {
                    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(burst.startedAtMs))
                }.getOrDefault("--:--")
                // v1.25.01 (the correct-PIN round), part 1 — THE MISSING
                // LABELS: some keyguard digit presses arrive with the
                // position but NO text/contentDescription (ROM a11y
                // quirk), which used to display as a GAP — "4 steps ·
                // digits 1-9-5" for a 1953 PIN. This phone's own saved
                // trails already learned the real keypad geometry; a
                // label-less tap at a learned digit position gets that
                // digit annotated back onto the step.
                val learned = UnlockGestureStore.digitPositions(
                    UnlockGestureStore.list(this@ScreenshotService),
                )
                val annotated = UnlockGestureStore.annotateDigits(burst.steps, learned)
                val stepDigits = annotated.joinToString("") { it.digit }
                val nameDigits = if (stepDigits.length > burst.digits.length) {
                    stepDigits
                } else {
                    burst.digits
                }
                val digits = if (nameDigits.length > 16) {
                    nameDigits.take(16) + "…"
                } else nameDigits
                // v1.25.01, part 2 — THE FALSE "unlocked": a burst that
                // "unlocked" with fewer than 4 positioned taps AND
                // fewer than 4 digit labels can never be the PIN that
                // opened the phone (Android PINs are 4-16 digits) — the
                // unlock came from a fingerprint / smart lock and the
                // half-typed digits are saved as "partial", never as a
                // proven trail AUTO-UNLOCK would type.
                val pinShaped = burst.pinShaped
                val verdict = when {
                    burst.unlocked && pinShaped -> " unlocked"
                    burst.unlocked -> " partial"
                    burst.wrongTry -> " wrong"
                    else -> ""
                }
                val gesture = UnlockGesture(
                    id = UUID.randomUUID().toString().replace("-", "").take(20),
                    name = UnlockGestureStore.cleanName("$time $digits$verdict"),
                    createdAtMs = burst.startedAtMs,
                    targetDeviceId = "",
                    // v1.23.52 (realtime audit UG-12): the STRUCTURED proven
                    // flag — set only from the kid's own keyguard observation
                    // (burst.unlocked), never from wire-supplied text. The
                    // owner's bestUnlockTrail promotes this over the name
                    // heuristic; the name stays for old owners.
                    // v1.25.01: proven now also requires the PIN shape —
                    // a fingerprint unlock mid-typing must not poison
                    // AUTO-UNLOCK with a 1-digit "PIN".
                    provenUnlocked = burst.unlocked && pinShaped,
                    steps = annotated.map { UnlockGestureStore.clampStep(it) },
                )
                UnlockGestureStore.save(this@ScreenshotService, gesture)
                // v1.23.32 (audit H-01): the trail's DIGITS are the unlock PIN —
                // they used to ride the log line in plaintext (visible to any
                // adb logcat / bug report reader). Log the LENGTH only; the
                // digits stay in the private gesture store where they belong.
                Log.i(
                    TAG,
                    "unlock trail saved: ${gesture.steps.size} steps, " +
                        "digits=${burst.digits.length} chars, " +
                        "unlocked=${burst.unlocked}, wrong=${burst.wrongTry}"
                )
            }.onFailure { Log.w(TAG, "unlock trail persist failed: ${it.message}") }
        }
    }

    // =====================================================================
    // v1.23.29 KID-SIDE PATTERN RECORDER — see unlock/PatternRecorder.
    // AOSP's LockPatternView exposes the draw through its accessibility
    // surface: one TYPE_WINDOW_CONTENT_CHANGED per dot added, and the
    // pad's 9 virtual child nodes (visible only while a finger is down)
    // carry each dot's REAL hit-rect bounds while losing ACTION_CLICK the
    // moment the pattern uses it. Snapshot-diff = the drawn sequence;
    // the output is the same "path" step the owner records by hand in
    // DRAW mode, so replay / pull / PULL UNLOCK work unchanged.
    // =====================================================================

    /**
     * While a pattern burst is open: snapshot the pad every 120 ms (a
     * human adds a dot every ~150-400 ms; one flip per tick keeps the
     * ORDER honest), close on unlock / wrong-try / gap, and re-arm
     * itself. v1.23.33 (kid ANR batch): pattern thread only (FIFO with
     * the event-branch posts) — it used to ride the a11y MAIN looper.
     */
    private fun schedulePatternTick() {
        if (patternTickScheduled) return
        patternTickScheduled = true
        patternHandler.postDelayed({
            patternTickScheduled = false
            if (UnlockRecorder.controlSessionActive) {
                patternRecorder.discardOpenBurst()
                return@postDelayed
            }
            if (!patternRecorder.hasOpenBurst()) return@postDelayed
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            val locked = km?.isKeyguardLocked ?: true
            var closed: PatternRecorder.RecordedPattern? = null
            if (!locked) {
                closed = patternRecorder.onKeyguardLocked(false)
            } else {
                val dots = snapshotPatternPad(null)
                if (dots != null && dots.isNotEmpty()) {
                    closed = patternRecorder.onSnapshot(dots, lockedNow = true)
                }
                if (closed == null) closed = patternRecorder.closeIfIdle()
            }
            if (closed != null) {
                persistPattern(closed)
                // v1.23.33 (audit L-51): FALL THROUGH, no early return —
                // the pad wiped for the holder's NEXT attempt and the same
                // tick may already have opened that new burst; the ticker
                // must re-arm or the next pattern is never tracked.
            }
            if (patternRecorder.hasOpenBurst()) schedulePatternTick()
        }, PATTERN_TICK_MS)
    }

    /**
     * Snapshot the pad's virtual dot nodes into recorder input. Null when
     * no pattern view is on screen; empty when it is not mid-draw (AOSP
     * only exposes the children while the finger is down).
     */
    private fun snapshotPatternPad(
        preferNode: AccessibilityNodeInfo?,
    ): List<PatternRecorder.RawDot>? {
        if (UnlockRecorder.controlSessionActive) return null
        val host = findPatternViewNode(preferNode) ?: return null
        return runCatching {
            val count = host.childCount
            if (count <= 0) return emptyList()
            val size = realScreenSize()
            val out = ArrayList<PatternRecorder.RawDot>(count)
            for (i in 0 until count) {
                val child = runCatching { host.getChild(i) }.getOrNull() ?: continue
                runCatching {
                    val text = child.text?.toString()
                        ?: child.contentDescription?.toString()
                    // NB: AccessibilityNodeInfo.ACTION_CLICK alone is the
                    // DEPRECATED Int flag — the action OBJECT lives on
                    // AccessibilityAction (the a11y actions list's type).
                    val clickable = child.actionList.any {
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
                    }
                    val r = Rect()
                    child.getBoundsInScreen(r)
                    if (!r.isEmpty && r.width() > 0 && r.height() > 0) {
                        val cx = (r.exactCenterX() / size.x).toDouble().coerceIn(0.0, 1.0)
                        val cy = (r.exactCenterY() / size.y).toDouble().coerceIn(0.0, 1.0)
                        out.add(PatternRecorder.RawDot(text, clickable, cx, cy))
                    }
                }
            }
            out
        }.getOrNull()
    }

    /** The pattern view node: the event's own source when it is one, else
     *  a bounded BFS from the active window's root. */
    private fun findPatternViewNode(preferNode: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (preferNode != null) {
            val cls = runCatching {
                preferNode.className?.toString()?.lowercase()
            }.getOrNull()
            if (cls != null && cls.contains("pattern")) return preferNode
        }
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var seen = 0
        while (queue.isNotEmpty() && seen < 200) {
            val n = queue.removeFirst()
            seen++
            val cls = runCatching { n.className?.toString()?.lowercase() }.getOrNull()
            if (cls != null && cls.contains("pattern")) return n
            val cCount = runCatching { n.childCount }.getOrDefault(0)
            for (i in 0 until cCount) {
                runCatching { n.getChild(i) }.getOrNull()?.let { queue.add(it) }
            }
        }
        return null
    }

    /** Name + persist one finalized pattern attempt. */
    private fun persistPattern(p: PatternRecorder.RecordedPattern) {
        val step = p.step ?: run {
            Log.i(
                TAG,
                "pattern trail observed but not replayable " +
                    "(cells=${p.cells.size} sawPad=${p.sawPattern})",
            )
            return
        }
        // v1.23.33 (kid ANR batch): same hop as persistUnlockBurst (M-42) —
        // this store write (file I/O) used to run inline on the a11y MAIN
        // thread on every finalized pattern attempt.
        SignalApp.get(this).appScope.launch(Dispatchers.IO) {
            runCatching {
                val time = runCatching {
                    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(p.startedAtMs))
                }.getOrDefault("--:--")
                val cells = p.cells.joinToString("-")
                // v1.25.01 (the correct-PIN round): the pattern twin of the
                // PIN demotion — AOSP patterns use 4+ dots, so a 2-3 dot
                // stroke that "unlocked" was not the pattern that did it
                // (fingerprint / smart lock again). Save it as "partial",
                // never as a proven trail AUTO-UNLOCK would draw.
                val patternShaped = (p.step?.points?.size ?: 0) >= UnlockRecorder.MIN_PIN_STEPS
                val verdict = when {
                    p.unlocked && patternShaped -> " unlocked"
                    p.unlocked -> " partial"
                    p.wrongTry -> " wrong"
                    else -> ""
                }
                val gesture = UnlockGesture(
                    id = UUID.randomUUID().toString().replace("-", "").take(20),
                    name = UnlockGestureStore.cleanName("$time pattern $cells$verdict"),
                    createdAtMs = p.startedAtMs,
                    targetDeviceId = "",
                    // v1.23.52 (UG-12): structured proven flag — see the PIN
                    // trail's persistUnlockBurst.
                    // v1.25.01: proven also requires the 4-dot shape.
                    provenUnlocked = p.unlocked && patternShaped,
                    steps = listOf(UnlockGestureStore.clampStep(step)),
                )
                UnlockGestureStore.save(this@ScreenshotService, gesture)
                // v1.23.32 (audit H-01): the cell sequence IS the pattern —
                // same plaintext-in-logcat problem as the PIN trail above.
                // Count only.
                Log.i(
                    TAG,
                    "pattern trail saved: ${p.cells.size} cells, unlocked=${p.unlocked}, " +
                        "wrong=${p.wrongTry}",
                )
            }.onFailure { Log.w(TAG, "pattern trail persist failed: ${it.message}") }
        }
    }

    /**
     * Capture the screen NOW and upload it to the signal document.
     * Called on the service's main thread from [requestCapture]; the heavy
     * compress + upload work hops to the app scope.
     *
     * v1.6.1 reliability: the display is WOKEN first if it is OFF (the #1
     * cause of intermittent "screenshot failed" reports — Android refuses
     * accessibility takeScreenshot while the screen is off/dozing), and
     * transient system errors are retried automatically.
     */
    private fun captureNow(appContext: Context, signalId: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            reportFailure(appContext, signalId, "screenshot_requires_android_11")
            return
        }
        // v1.23.14 (owner report: screenshots after a realtime session fail
        // "although both sides have good net"): EVERY other capture path in
        // this app runs under its own foreground service — the one-shot
        // screenshot was the only one that did not, so the moment the
        // process was neither warm-held by a previous command's service nor
        // freshly FCM-cold-started (the everyday post-realtime window:
        // RealtimeService's hold expired / EMUI froze the idle process),
        // the ~430 KB upload ran as a bare coroutine in a cached process —
        // the OS throttled/froze it past the 2 x 30 s window and the owner
        // read a network-blaming verdict with perfect connectivity.
        // Escorting costs one quiet dataSync foreground service for the
        // capture+upload, the exact protection photo/audio/file uploads
        // already enjoy; a refused escort NEVER fails the capture (see
        // ScreenshotHoldService.escort).
        ScreenshotHoldService.escort(appContext)
        attemptCapture(appContext, signalId, 0, wokeIt = false)
    }

    /**
     * Wake the display if needed, then take one shot. [attempt] is 0-based.
     * v1.21.8: [wokeIt] remembers whether THIS cycle had to light the
     * display — if so, the screen is locked back off as soon as the
     * capture reaches its final outcome (see [lockDisplayAfterCapture]).
     */
    private fun attemptCapture(
        appContext: Context,
        signalId: String,
        attempt: Int,
        wokeIt: Boolean,
    ) {
        // v1.23.69 (stability round): this runs from a postDelayed on the
        // COMPANION mainHandler — those survive onDestroy (only the two
        // helper threads retire with the instance). A retry firing after
        // the service died used to run the whole wake ladder anyway: it
        // lit the kid's display (wake lock + DimWakeActivity — a visible
        // flash), called takeScreenshot on a dead service (the throw was
        // caught, but reportFailure then wrote screenshot_launch_failed
        // into a LIVE signal doc — a misleading verdict) and left the
        // display to time out on its own. Bail silently: the
        // accessibility service is gone and nothing here can succeed.
        if (instance == null) {
            Log.i(TAG, "capture retry skipped — accessibility service gone")
            return
        }
        withScreenAwake(wokeIt) { actuallyWoke ->
            doTakeScreenshot(appContext, signalId, attempt, actuallyWoke)
        }
    }

    private fun doTakeScreenshot(
        appContext: Context,
        signalId: String,
        attempt: Int,
        wokeIt: Boolean,
    ) {
        // v1.23.15: every takeScreenshot call goes through the rate-safe
        // gate — see [rateSafeTakeScreenshot] (the one-shot command shares
        // Android's single screenshot-rate budget with the live/realtime
        // frame pumps).
        rateSafeTakeScreenshot {
            // Round 2 fix (screenshot#1): the result callback can silently
            // NEVER arrive (ROM bugs, the a11y binding dying mid-capture) —
            // the old code then left the signal doc with no terminal write
            // at all and the owner's card burned its whole wait ceiling.
            // One watchdog: if neither callback lands within
            // SHOT_CALLBACK_TIMEOUT_MS, report the honest timeout and clean
            // up the wake state. This block runs on the MAIN looper and the
            // watchdog posts to the same looper, so it can never fire while
            // the synchronous takeScreenshot call itself is in flight; the
            // settled flag makes the race with the capture thread's callback
            // single-shot.
            val settled = java.util.concurrent.atomic.AtomicBoolean(false)
            val watchdog = Runnable {
                if (!settled.compareAndSet(false, true)) return@Runnable
                Log.e(TAG, "takeScreenshot result callback never arrived — timing out")
                dimWakeActive.value = false
                lockDisplayAfterCapture(wokeIt)
                reportFailure(appContext, signalId, "screenshot_callback_timeout")
            }
            mainHandler.postDelayed(watchdog, SHOT_CALLBACK_TIMEOUT_MS)
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    captureExecutor,
                    object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        if (!settled.compareAndSet(false, true)) {
                            // Round 2 fix (screenshot#1): the watchdog already
                            // finalized this capture — the abandoned result's
                            // hardware buffer must not leak with it.
                            runCatching { result.hardwareBuffer?.close() }
                            return
                        }
                        mainHandler.removeCallbacks(watchdog)
                        // v1.21.6: frame grabbed — the layer-2 dim wake can
                        // release the display right away.
                        dimWakeActive.value = false
                        // Copy the hardware buffer into software memory
                        // BEFORE touching the display state.
                        val bitmap = toSoftwareBitmap(result)
                        // v1.21.8: if this cycle lit the display, darken it
                        // again RIGHT NOW — finishing DimWakeActivity alone
                        // leaves the panel lit at the keyguard until the
                        // system screen timeout (15–30 s), a beacon visible
                        // across the room. With the lock-back the whole
                        // flash lasts ~2–3 s.
                        lockDisplayAfterCapture(wokeIt)
                        if (bitmap == null) {
                            Log.e(TAG, "Screenshot decode failed")
                            reportFailure(appContext, signalId, "screenshot_decode_failed")
                            return
                        }
                        // Compress + upload off the main thread; the app-level
                        // scope survives even if this service is destroyed.
                        val app = SignalApp.get(appContext)
                        // v1.21.8: the display may already be dark again
                        // (lock-back above) — hold the CPU awake so the
                        // compress + upload finishes even if the device
                        // starts dozing. Screen stays dark (partial lock).
                        val uploadLock = holdUploadAwake()
                        app.appScope.launch {
                            try {
                                val base64 = compressToBase64(bitmap)
                                if (base64 == null) {
                                    reportFailure(appContext, signalId, "screenshot_compress_failed")
                                    return@launch
                                }
                                // v1.6.1: TWO upload attempts — a single slow
                                // network moment on the receiver used to mark an
                                // entire successful capture as failed.
                                // v1.22.10: 20 s -> 30 s per attempt + the
                                // 480 KB -> 320 KB raw cap above — on the
                                // kid phone's real uplink a ~430 KB base64
                                // write could exceed the whole 20 s window,
                                // which read as "failed" on the owner's
                                // card even though the capture was fine.
                                // v1.23.15: the budget is now split 25 s +
                                // 10 s. The old 2 x 30 s totaled 60 s —
                                // LONGER than the owner's whole 45 s wait
                                // ceiling (SCREENSHOT_WAIT_TIMEOUT_MS), so a
                                // first attempt that stalled the full 30 s
                                // pushed the second past the moment the
                                // owner's gate closed: a capture that
                                // ultimately SUCCEEDED arrived to a retired
                                // listener — never shown, and its cloud copy
                                // stayed behind. 25 + 10 keeps every honest
                                // outcome (success OR the upload-timeout
                                // verdict) inside the owner's window.
                                // v1.23.59 (RT-D): 25 + 10 -> 20 + 8 + the
                                // BRIDGE lane. The 2026-11-13 field
                                // report: after long idle the FIRST
                                // screenshot arrived in 1-3 s, the SECOND
                                // died as "upload timeout" — the capture was
                                // fine, the Firestore gRPC channel was
                                // black-holed (the same BD-NAT stall class
                                // the realtime bridge exists for), so BOTH
                                // direct attempts stalled their full budget
                                // and the JPEG died in this phone's memory
                                // while the owner's card said failure. The
                                // final attempt posts the SAME encrypted
                                // payload through the Worker's
                                // /api/sig-bridge/write — plain HTTPS, one
                                // fresh request, no gRPC stream, untouchable
                                // by the NAT that killed the channel.
                                // 20 + kick + 8 + 30 ≈ 59 s worst case — past
                                // the owner's 45 s ceiling, but v1.23.40 made
                                // that ceiling non-final: the nudge ladder
                                // one-shot-reads the doc for ~5 more minutes,
                                // so the late write still delivers.
                                //
                                // v1.23.64 (THE "captures still arrive
                                // SLOWER" FIX): a channel that ALREADY
                                // stalled recently (BridgeTelemetry's last
                                // stall within STALL_FAST_LANE_WINDOW_MS —
                                // the heartbeat keeps stamping it on a
                                // long-degraded phone) no longer burns the
                                // full 20 + 8 on direct attempts it will
                                // lose. The degraded FAST LANE: one short
                                // 6 s direct probe (a healthy-again channel
                                // still wins with the cheap write), then
                                // straight to the bridge — worst case
                                // ~36 s + capture, typical ~6-8 s total
                                // (the bridge bound rose 12 s -> 30 s in
                                // v1.23.67: slow-but-alive uplinks were
                                // losing the screenshot's ONLY attempt in
                                // BRIDGE_NOW mode).
                                // The kick still runs (it heals the channel
                                // for everything else); only the second
                                // direct attempt is skipped.
                                //
                                // v1.23.65 (captures-faster round 2): the
                                // fast lane now keys on the SHARED planner
                                // (CaptureUploadPlanner — the same decision
                                // the photo lane uses). A stall proven
                                // MINUTES ago (BRIDGE_NOW) skips even the
                                // 6 s probe: the previous ladder or the
                                // heartbeat JUST died on this channel and
                                // no heal signal has landed since, so the
                                // probe would stall its whole budget for
                                // nothing — straight to the bridge. On the
                                // 2026-11-16 field phone ("last stall 1 min
                                // ago", 622 bridge rescues) that removes
                                // ~6 s from EVERY screenshot.
                                val stallAgeMs = com.signal.receiver.util
                                    .BridgeTelemetry.millisSinceLastStall()
                                val uploadMode = com.signal.receiver.util
                                    .CaptureUploadPlanner.mode(stallAgeMs)
                                var uploaded = false
                                if (uploadMode ==
                                    com.signal.receiver.util.CaptureUploadPlanner
                                        .Mode.BRIDGE_NOW
                                ) {
                                    Log.i(
                                        TAG,
                                        "channel stalled ${stallAgeMs ?: 0} ms ago — " +
                                            "skipping the direct probe, straight to " +
                                            "the HTTPS bridge"
                                    )
                                    // No probe, no kick here: the stall was
                                    // detected (and kicked) moments ago by
                                    // the stamper; another kick cannot heal
                                    // a NAT hole in minutes. The heartbeat
                                    // keeps the periodic healing.
                                } else if (uploadMode ==
                                    com.signal.receiver.util.CaptureUploadPlanner
                                        .Mode.PROBE_THEN_BRIDGE
                                ) {
                                    Log.i(
                                        TAG,
                                        "channel stalled recently — using the " +
                                            "degraded FAST upload lane (6 s probe + bridge)"
                                    )
                                    val res = app.firestoreRepository
                                        .updateSignalScreenshotBounded(signalId, base64, 6_000L)
                                    if (res.isSuccess) {
                                        uploaded = true
                                    } else if (RealtimeSignaling.isRpcTimeout(res)) {
                                        com.signal.receiver.util.BridgeTelemetry
                                            .noteDirectStall()
                                        Log.w(
                                            TAG,
                                            "fast-lane probe timed out — kicking the " +
                                                "Firestore channel, then the bridge"
                                        )
                                        runCatching { RealtimeSignaling.kickChannel() }
                                            .onFailure {
                                                Log.w(TAG, "channel kick failed: ${it.message}")
                                            }
                                        com.signal.receiver.util.BridgeTelemetry.noteKick()
                                    }
                                } else {
                                for (uploadAttempt in 1..2) {
                                    val budgetMs =
                                        if (uploadAttempt == 1) 20_000L else 8_000L
                                    // v1.23.61 (audit DA-1): the BOUNDED write
                                    // with a deterministic timeout discriminator.
                                    // The old withTimeoutOrNull { repo-fun }
                                    // wrapped a runCatching-fun, so the
                                    // TimeoutCancellationException was
                                    // swallowed INSIDE and `res == null` was
                                    // dead code — the kick below never fired,
                                    // the honest timeout log never fired, and
                                    // only the 12 s bridge lane rescued the
                                    // picture. The repo's bounded variant
                                    // converts the deadline to a
                                    // java TimeoutException Result.failure,
                                    // which isRpcTimeout discriminates on.
                                    val res = app.firestoreRepository
                                        .updateSignalScreenshotBounded(signalId, base64, budgetMs)
                                    if (res.isSuccess) {
                                        uploaded = true
                                        break
                                    }
                                    // v1.23.37 (signals-path stall train): a
                                    // TIMEOUT on the first upload attempt (vs.
                                    // a fast Firestore error) means THIS
                                    // phone's Firestore gRPC channel is
                                    // silently stalled — the exact class the
                                    // 2026-11-07/09 post-mortem treated on
                                    // the realtime path. Kick it
                                    // (disableNetwork/enableNetwork) so the
                                    // second 10 s attempt rides a fresh
                                    // connection instead of hanging the same
                                    // way; the owner's 45 s screenshot
                                    // ceiling covers 25 s + kick + 10 s with
                                    // room to spare. A fast error does NOT
                                    // kick — the server answered, the channel
                                    // is alive.
                                    if (uploadAttempt == 1 &&
                                        RealtimeSignaling.isRpcTimeout(res)
                                    ) {
                                        com.signal.receiver.util.BridgeTelemetry
                                            .noteDirectStall()
                                        Log.w(
                                            TAG,
                                            "screenshot upload timed out — " +
                                                "kicking the Firestore channel " +
                                                "before the retry"
                                        )
                                        runCatching { RealtimeSignaling.kickChannel() }
                                            .onFailure {
                                                Log.w(TAG, "channel kick failed: ${it.message}")
                                            }
                                        com.signal.receiver.util.BridgeTelemetry.noteKick()
                                    }
                                }
                                } // end healthy-channel ladder
                                if (!uploaded) {
                                    // v1.23.59 (RT-D): the out-of-band lane —
                                    // same encrypted payload, plain HTTPS to
                                    // the Worker. v1.23.67 (deep-review
                                    // parity): bounded at 30 s (was 12 s) —
                                    // the SAME ~440 KB envelope class the
                                    // photo lane raised its bridge budget
                                    // for in v1.23.65 ("a slow-but-alive
                                    // uplink legitimately outlives the old
                                    // ceiling"), and in the BRIDGE_NOW mode
                                    // this phone lives in that bridge is the
                                    // screenshot's ONLY attempt. The owner
                                    // side keeps up: after its 45 s ceiling
                                    // the nudge ladder one-shot-reads the
                                    // doc for ~5 more minutes, so a write
                                    // landing at 30-58 s still delivers.
                                    //
                                    // v1.23.79 (the screenshot field round):
                                    // the 2026-11-20 04:02 field pair — a
                                    // photo refusal and a screenshot
                                    // "upload timeout" 11 s apart on a
                                    // PERFECT network — exposed this lane as
                                    // the last honest-reporting holdout: ANY
                                    // bridge failure (the Worker refusing
                                    // with 429 / 500 / auth, or the
                                    // transport folding) collapsed into the
                                    // one blanket "could not upload it —
                                    // check the receiver phone's internet"
                                    // verdict, which on a full network is a
                                    // lie. The bridge is now the photo
                                    // lane's v1.23.74/v1.23.78 LADDER, one
                                    // size down: attempt 1 full quality at
                                    // the photo class's raised ceilings
                                    // (60 s inner / 65 s outer — the same
                                    // ~440 KB envelope); on a TIMEOUT the
                                    // JPEG shrinks to ~150 KB raw and
                                    // retries at 45 s; on a REFUSAL the same
                                    // bytes retry once after a 3 s settle —
                                    // unless deterministic (rate_limited /
                                    // gone / too_large / empty), which skips
                                    // the doomed retry and reports the
                                    // honest "screenshot_upload_refused_*"
                                    // reason instead. Every failure path
                                    // reports WHAT HAPPENED; only a genuine
                                    // link timeout keeps the old
                                    // "screenshot_upload_timeout" verdict.
                                    var t0 = System.currentTimeMillis()
                                    var viaBridge = withTimeoutOrNull(
                                        PhotoUploadPlanner.BRIDGE_A1_OUTER_MS
                                    ) {
                                        app.firestoreRepository
                                            .updateSignalScreenshotViaBridge(
                                                signalId, base64,
                                                PhotoUploadPlanner.BRIDGE_A1_INNER_MS,
                                            )
                                    }
                                    if (viaBridge != null && viaBridge.isSuccess) {
                                        uploaded = true
                                        Log.i(
                                            TAG,
                                            "Screenshot uploaded via HTTPS bridge " +
                                                "(attempt 1) for $signalId " +
                                                "(direct channel was stalled)"
                                        )
                                    } else {
                                        var kind1 = PhotoUploadPlanner.Kind.REJECTED
                                        var token1: String? = null
                                        val refusal1 =
                                            (viaBridge?.exceptionOrNull()
                                                as? SignalBridgeClient.BridgeRefusalException)?.error
                                        if (refusal1 != null) {
                                            token1 = PhotoUploadPlanner.refusalToken(refusal1)
                                        } else {
                                            // No HTTP answer — a LINK verdict,
                                            // however fast it died (DNS / TLS /
                                            // connect / the write gap / the
                                            // whole-call timeout): the photo
                                            // lane's v1.23.78 fold.
                                            kind1 = PhotoUploadPlanner.classify(
                                                System.currentTimeMillis() - t0,
                                                PhotoUploadPlanner.BRIDGE_A1_INNER_MS,
                                            )
                                            if (kind1 == PhotoUploadPlanner.Kind.REJECTED) {
                                                kind1 = PhotoUploadPlanner.Kind.TIMEOUT
                                            }
                                        }
                                        Log.w(
                                            TAG,
                                            "Screenshot bridge attempt 1 failed as " +
                                                kind1.name +
                                                (token1?.let { " ($it)" } ?: "") +
                                                " after ${System.currentTimeMillis() - t0} ms"
                                        )
                                        if (kind1 == PhotoUploadPlanner.Kind.REJECTED &&
                                            !PhotoUploadPlanner.retryAfterRefusal(token1)
                                        ) {
                                            reportFailure(
                                                appContext, signalId,
                                                "screenshot_upload_refused_" +
                                                    (token1 ?: "unknown")
                                            )
                                            return@launch
                                        }
                                        // ---- attempt 2: shrunk after a
                                        // timeout, same bytes after a reject.
                                        var bytes = base64
                                        if (kind1 == PhotoUploadPlanner.Kind.TIMEOUT) {
                                            // Round 2 fix (screenshot#4):
                                            // this was the byte-identical
                                            // twin of the photo lane's slow-
                                            // link shrink — one shared impl
                                            // now (CameraService.Companion).
                                            val shrunk = CameraService.shrinkBase64Jpeg(base64)
                                            if (shrunk != null && shrunk.length < base64.length) {
                                                bytes = shrunk
                                                Log.i(
                                                    TAG,
                                                    "Screenshot shrunk to ~" +
                                                        (shrunk.length * 3 / 4 / 1024) +
                                                        " KB for the slow-link retry"
                                                )
                                            }
                                            // shrink failure (null / not
                                            // smaller): retry the ORIGINAL
                                            // bytes — a failed recompress
                                            // must never cost the retry.
                                        } else {
                                            delay(PhotoUploadPlanner.REJECT_RETRY_SETTLE_MS)
                                        }
                                        t0 = System.currentTimeMillis()
                                        viaBridge = withTimeoutOrNull(
                                            PhotoUploadPlanner.BRIDGE_A2_OUTER_MS
                                        ) {
                                            app.firestoreRepository
                                                .updateSignalScreenshotViaBridge(
                                                    signalId, bytes,
                                                    PhotoUploadPlanner.BRIDGE_A2_INNER_MS,
                                                )
                                        }
                                        if (viaBridge != null && viaBridge.isSuccess) {
                                            uploaded = true
                                            Log.i(
                                                TAG,
                                                "Screenshot uploaded via HTTPS bridge " +
                                                    "(attempt 2) for $signalId"
                                            )
                                        } else {
                                            val refusal2 =
                                                (viaBridge?.exceptionOrNull()
                                                    as? SignalBridgeClient.BridgeRefusalException)?.error
                                            val token2 =
                                                refusal2?.let { PhotoUploadPlanner.refusalToken(it) }
                                            var kind2 = if (refusal2 != null) {
                                                PhotoUploadPlanner.Kind.REJECTED
                                            } else {
                                                val k2 = PhotoUploadPlanner.classify(
                                                    System.currentTimeMillis() - t0,
                                                    PhotoUploadPlanner.BRIDGE_A2_INNER_MS,
                                                )
                                                if (k2 == PhotoUploadPlanner.Kind.REJECTED) {
                                                    PhotoUploadPlanner.Kind.TIMEOUT
                                                } else k2
                                            }
                                            Log.w(
                                                TAG,
                                                "Screenshot bridge attempt 2 failed as " +
                                                    kind2.name +
                                                    (token2?.let { " ($it)" } ?: "") +
                                                    " after ${System.currentTimeMillis() - t0} ms"
                                            )
                                            if (kind2 == PhotoUploadPlanner.Kind.REJECTED) {
                                                reportFailure(
                                                    appContext, signalId,
                                                    "screenshot_upload_refused_" +
                                                        (token2 ?: "unknown")
                                                )
                                            } else {
                                                reportFailure(
                                                    appContext, signalId,
                                                    "screenshot_upload_timeout"
                                                )
                                            }
                                            return@launch
                                        }
                                    }
                                }
                                if (!uploaded) {
                                    // Belt: every failure path above reports
                                    // honestly and returns, so !uploaded here
                                    // is unreachable in practice — kept so an
                                    // unforeseen shape can never end SILENTLY.
                                    reportFailure(appContext, signalId, "screenshot_upload_timeout")
                                } else {
                                    Log.i(TAG, "Screenshot uploaded for signal $signalId")
                                }
                            } finally {
                                runCatching { uploadLock?.release() }
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (!settled.compareAndSet(false, true)) return
                        mainHandler.removeCallbacks(watchdog)
                        // 1 = internal error (display off/transition/OEM quirk),
                        // 3 = rate limit. Both are transient — an automatic
                        // retry is what makes screenshots reliable now.
                        val retryable = errorCode == 1 || errorCode == 3
                        if (retryable && attempt < MAX_CAPTURE_ATTEMPTS - 1) {
                            // Round 2 fix (screenshot#2): a rate-limit refusal
                            // (code 3) backs off on its own longer ladder —
                            // AOSP's takeScreenshot interval window is ~333 ms
                            // but MIUI/EMUI-class ROMs throttle 1-2 s, and the
                            // old generic 800/1600 ms ladder burned the whole
                            // 3-attempt budget inside the window (final
                            // failure on a phone whose display was merely
                            // busy a beat longer).
                            val base = if (errorCode == 3)
                                RATE_LIMIT_RETRY_DELAY_MS
                            else CAPTURE_RETRY_DELAY_MS
                            Log.w(
                                TAG,
                                "takeScreenshot failed (code $errorCode) — retrying " +
                                    "(${attempt + 1}/${MAX_CAPTURE_ATTEMPTS - 1})",
                            )
                            mainHandler.postDelayed(
                                { attemptCapture(appContext, signalId, attempt + 1, wokeIt) },
                                base * (attempt + 1),
                            )
                        } else {
                            Log.e(TAG, "takeScreenshot failed with code $errorCode (final)")
                            dimWakeActive.value = false
                            lockDisplayAfterCapture(wokeIt)
                            reportFailure(appContext, signalId, "screenshot_failed_code_$errorCode")
                        }
                    }
                },
            )
            } catch (t: Throwable) {
                Log.e(TAG, "takeScreenshot threw", t)
                // v1.21.8: this path previously left dimWakeActive latched (the
                // DimWakeActivity then ran to its 12 s cap) and never darkened
                // a display this cycle had lit.
                // Round 2 fix (screenshot#1): cancel the watchdog too — the
                // callback can never arrive once the call threw, and a firing
                // watchdog would stack a second terminal write on top of this
                // one.
                if (settled.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(watchdog)
                    dimWakeActive.value = false
                    lockDisplayAfterCapture(wokeIt)
                    reportFailure(appContext, signalId, "screenshot_launch_failed")
                }
            }
        }
    }

    /**
     * Run [then] with the display guaranteed ON. Pass-through when the
     * screen is already interactive; otherwise a brief SCREEN wake lock
     * lights the display (accessibility takeScreenshot cannot capture a
     * screen that is off) and we give it a moment to actually come up
     * before capturing.
     *
     * v1.21.6: TWO-LAYER wake ladder. Many ROMs (Xiaomi/OPPO/Vivo battery
     * savers, Android 13+ background restrictions) silently IGNORE
     * ACQUIRE_CAUSES_WAKEUP wake locks from background apps — the display
     * stays dark and takeScreenshot fails with ERROR_INTERNAL (surfaced on
     * the owner side as "its screen was likely OFF"). When (and only when)
     * the wake lock fails OR the display is still dark after the settle
     * delay, we launch the 1px [DimWakeActivity] (turnScreenOn + near-zero
     * brightness) — the same layer-2 the stealth-camera path has used
     * since v1.4, proven to light the display where wake locks are ignored.
     *
     * v1.21.8: [then] receives `true` when this call had to LIGHT the
     * display (either layer) — the one-shot capture uses that to lock the
     * screen back off afterwards. Also switched layer 1 from SCREEN_BRIGHT
     * to SCREEN_DIM: where the lock is honored the panel now comes up at
     * its dimmest level instead of full brightness (takeScreenshot reads
     * the framebuffer, not the backlight, so a dim display captures fine).
     */
    @Suppress("DEPRECATION") // SCREEN wake locks are deprecated but remain
    // one way for a service to light the display; DimWakeActivity is the
    // other, stronger one.
    private fun withScreenAwake(wokeIt: Boolean, then: (Boolean) -> Unit) {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null || pm.isInteractive) {
            then(wokeIt)
            return
        }
        val woke = runCatching {
            val wakeLock = pm.newWakeLock(
                // v1.21.8: DIM, not BRIGHT — where honored, the display used
                // to come up at FULL brightness (a beacon visible across the
                // room); dim is all the framebuffer capture needs.
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "SignalReceiver::ScreenWakeForCapture",
            )
            wakeLock.acquire(5_000L) // hard safety auto-release
            true
        }.getOrDefault(false)
        if (woke) {
            mainHandler.postDelayed({
                // Layer 2: the lock was granted but the display may STILL be
                // dark (the ROM ignored it). If so, wake via the activity.
                if (pm.isInteractive) {
                    Log.i(TAG, "Display was off — woke it via wake lock")
                    then(true)
                } else {
                    wakeWithDimActivity(then)
                }
            }, SCREEN_WAKE_SETTLE_MS)
        } else {
            wakeWithDimActivity(then)
        }
    }

    /**
     * v1.21.6 layer-2 wake: the near-black 1px activity that reliably turns
     * the display ON (setShowWhenLocked + setTurnScreenOn) even on ROMs that
     * ignore background wake locks. Skips the launch when an instance is
     * already up (the live-screen frame cadence re-enters the wake path
     * ~1x/second) and never blocks [then] — a failed/blocked launch falls
     * through to an immediate capture attempt exactly like the old behavior.
     *
     * v1.21.8: always reports `wokeIt = true` to [then] — by the time this
     * runs we are committed to lighting the display, and locking it back
     * off after the capture is a no-op at worst on a still-dark panel.
     */
    private fun wakeWithDimActivity(then: (Boolean) -> Unit) {
        val alreadyUp = DimWakeActivity.isUp
        val launched = alreadyUp || runCatching {
            dimWakeActive.value = true
            safeStartActivity(
                Intent(applicationContext, DimWakeActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(DimWakeActivity.EXTRA_WATCH, DimWakeActivity.WATCH_SCREENSHOT)
                },
            )
            true
        }.getOrDefault(false)
        // v1.23.70 (audit #21): a FAILED launch must not leave the flag
        // latched. The old code set dimWakeActive=true BEFORE the start
        // attempt and only cleared it on the capture's own completion
        // paths — a refused launch (background-activity restrictions, a
        // locked ROM) left the mirror saying "dim overlay is up" while
        // nothing was, so the owner's LIGHT toggle and the next capture's
        // skip-dim logic both misread the screen state until that
        // completion path eventually ran.
        if (!launched) dimWakeActive.value = false
        Log.i(
            TAG,
            if (launched) "Wake lock insufficient — waking display via DimWakeActivity"
            else "DimWake launch failed — capturing anyway (pre-v1.21.6 behavior)",
        )
        mainHandler.postDelayed({ then(true) }, if (launched) DIM_WAKE_SETTLE_MS else 0L)
    }

    /**
     * v1.21.8 stealth fix. Finishing [DimWakeActivity] or letting the 5 s
     * wake lock expire does NOT turn the display off — the screen used to
     * stay lit at the keyguard until the system screen timeout (15–30 s on
     * most phones): a fully visible "something just happened" beacon.
     * When (and only when) THIS capture cycle lit the display, lock the
     * screen the moment the frame is grabbed (or the final failure is
     * known), so the whole flash lasts ~2–3 s. Never fires when the screen
     * was already interactive (the kid was using the phone).
     *
     * GLOBAL_ACTION_LOCK_SCREEN (API 28+) sleeps the display whether the
     * keyguard is secure or not; on a panel that is already dark it is a
     * harmless no-op. The screenshot path itself requires API 30+.
     */
    private fun lockDisplayAfterCapture(wokeIt: Boolean) {
        if (!wokeIt) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        runCatching {
            val ok = performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            Log.i(TAG, "Post-capture display lock-back sent: $ok")
        }.onFailure { Log.w(TAG, "Post-capture lock-back failed", it) }
    }

    /**
     * v1.21.8: keep the CPU awake for the post-capture upload while the
     * display is (again) off — a dozing device could otherwise stall the
     * Firestore write and wrongly fail a successful capture. Auto-releases
     * at [UPLOAD_WAKE_CAP_MS] no matter what; returns null when the lock
     * could not be taken (upload still proceeds without it).
     */
    private fun holdUploadAwake(): PowerManager.WakeLock? = runCatching {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalReceiver::ShotUpload")
            ?.also { it.acquire(UPLOAD_WAKE_CAP_MS) }
    }.getOrNull()

    /**
     * Convert the hardware-buffer screenshot result into a SOFTWARE bitmap
     * (Bitmap.compress cannot encode hardware bitmaps on most API levels).
     * The hardware buffer is closed in all paths.
     */
    private fun toSoftwareBitmap(result: ScreenshotResult): Bitmap? {
        val buffer = result.hardwareBuffer ?: return null
        try {
            val hardware = runCatching {
                Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            }.getOrNull()
            val software = hardware?.copy(Bitmap.Config.ARGB_8888, false)
            // v1.22.23 (audit leak): the HARDWARE bitmap carries its own
            // native allocation independent of the HardwareBuffer — the old
            // code closed only the buffer (the finally below), so every
            // wrapped frame leaked its graphic memory for the process
            // lifetime. Screen/control sessions capture multiple frames per
            // second, so this piled up in native graphics memory until the
            // long session got slow or died. Recycle as soon as the
            // software copy exists — the copy is independent of both.
            hardware?.recycle()
            return software
        } catch (t: Throwable) {
            Log.e(TAG, "Hardware→software bitmap conversion failed", t)
            return null
        } finally {
            buffer.close()
        }
    }

    /** Downscale to ≤1280px, JPEG-encode with a quality loop, return Base64. */
    private fun compressToBase64(source: Bitmap): String? = try {
        val maxSide = maxOf(source.width, source.height)
        var bitmap = source
        if (maxSide > MAX_DIM_PX) {
            val scale = MAX_DIM_PX.toFloat() / maxSide
            bitmap = Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        }
        try {
            var quality = 70
            var out: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                out = bos.toByteArray()
                quality -= 10
            } while (out.size > MAX_RAW_BYTES && quality >= 30)
            Base64.encodeToString(out, Base64.DEFAULT)
        } finally {
            // v1.21.4 (audit B6): recycle BOTH bitmaps. The old code only
            // recycled the scaled copy — the full-res software bitmap from
            // toSoftwareBitmap (a 1080x2400 screen ≈ 10 MB of native memory)
            // was left to the GC on every one-shot capture (up to 3 attempts
            // per command ≈ 30 MB of churn). The live path already did this
            // right (compressForLive); this makes the one-shot path match.
            if (bitmap !== source) bitmap.recycle()
            source.recycle()
        }
    } catch (t: Throwable) {
        Log.e(TAG, "Screenshot compression failed", t)
        null
    }

    // v1.23.79 (the screenshot field round): the slow-link shrink for the
    // bridge ladder's attempt 2 WAS an exact copy of the photo lane's
    // v1.23.74 shrinkBase64Jpeg. Round 2 fix (screenshot#4): the two
    // byte-identical copies (verified by diff) are now ONE shared
    // implementation — see CameraService.Companion.shrinkBase64Jpeg (the
    // photo lane's ladder: quality 55 -> 35 down to PhotoUploadPlanner's
    // ~150 KB raw target, one 0.75x downscale pass if the quality ladder
    // alone cannot reach it, re-encode; null on any failure so the caller
    // retries the ORIGINAL bytes — a failed recompress must never cost
    // the retry itself).

    /**
     * LIVE SCREEN frame capture (v1.6.0): capture ONE frame, compress it to
     * a small, fast-transfer JPEG and hand the raw bytes to [onReady] — the
     * caller (LiveStreamService) publishes it as an encrypted live chunk
     * itself. Nothing is uploaded here.
     *
     * Must run on the accessibility service's main thread.
     *
     * A null result is a SOFT failure: the system rate-limits rapid
     * takeScreenshot calls (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) and
     * transient errors — the caller simply skips that tick and retries on
     * the next cadence step.
     */
    private fun captureFrameForLive(
        maxDimPx: Int,
        maxRawBytes: Int,
        onReady: (ByteArray?, Int) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            deliverLiveFrame(null, -1, onReady)
            return
        }
        // v1.6.1: wake-if-off for live frames too, so LIVE SCREEN keeps
        // streaming even after the receiver's display goes to sleep.
        // v1.21.8: a live stream is often watched WHILE the kid is actively
        // using the phone, and the stream re-enters this path ~1x/second;
        // locking between frames would kill the session. The display is left
        // to its normal timeout when the stream ends.
        // v1.23.77 (deep-audit D-15): that "normal timeout" is 15-30 s of a
        // lit keyguard after every dark-tick woken stream (the 5 s wake lock
        // only re-arms on the next tick while the pump runs). The wake report
        // is no longer ignored: [liveWokeDisplay] latches that THIS stream
        // lit the display, and the pump-silence watchdog below
        // ([livePumpIdleLockBack]) locks the display back off at the stream's
        // end — the one-shot [lockDisplayAfterCapture] discipline, applied
        // once per session instead of once per frame.
        armLivePumpIdleLockBack()
        withScreenAwake(false) { woke ->
            if (woke) liveWokeDisplay = true
            doCaptureFrameForLive(maxDimPx, maxRawBytes, onReady)
        }
    }

    /**
     * v1.23.77 (deep-audit D-15): true once the LIVE frame path itself had
     * to light a DARK display (withScreenAwake reported woke=true). A
     * control session never sets it (its DimWakeActivity holds the display
     * lit, so withScreenAwake's already-interactive early path reports
     * false) — only an unattended, locked kid phone flapping lit tick by
     * tick does.
     */
    @Volatile private var liveWokeDisplay = false

    /**
     * v1.23.77 (deep-audit D-15): the end-of-pump lock-back. The frame
     * pumps live in LiveStreamService / RealtimeService and never call back
     * here on teardown, so "the pump ended" is detected as pump SILENCE:
     * every frame request re-arms this watchdog, and [LIVE_PUMP_IDLE_LOCK_BACK_MS]
     * of quiet (>> the 1.5 s live-screen / 550 ms realtime cadences) means
     * the stream is over. Mid-session waking stays — inherent to capturing
     * a screen; a stalled-but-alive pump beyond the window costs one dark
     * frame before the next tick re-wakes it, and the flag re-latches. When
     * the stream woke the display, lock it back off (stealth: a sold kid
     * phone must not sit at a lit keyguard for the system timeout after the
     * owner stops watching); on a display that already went dark on its own
     * the lock call is a no-op and is skipped.
     */
    private val livePumpIdleLockBack = Runnable {
        if (instance == null) return@Runnable // companion handler survives onDestroy
        if (!liveWokeDisplay) return@Runnable
        liveWokeDisplay = false
        val pm = runCatching {
            getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        if (pm?.isInteractive == true) {
            Log.i(TAG, "live frame pump ended — locking the woken display back off")
            lockDisplayAfterCapture(true)
        } else {
            Log.i(TAG, "live frame pump ended — display already dark, no lock-back needed")
        }
    }

    /** v1.23.77 (deep-audit D-15): (re)arm the pump-silence watchdog — see
     *  [livePumpIdleLockBack]. Runs on the service main thread (every
     *  captureFrameForLive entry hops there first). */
    private fun armLivePumpIdleLockBack() {
        mainHandler.removeCallbacks(livePumpIdleLockBack)
        mainHandler.postDelayed(livePumpIdleLockBack, LIVE_PUMP_IDLE_LOCK_BACK_MS)
    }

    private fun doCaptureFrameForLive(
        maxDimPx: Int,
        maxRawBytes: Int,
        onReady: (ByteArray?, Int) -> Unit,
    ) {
        // v1.23.15: the rate-safe gate applies to the frame pumps too —
        // a one-shot command landing between two pump frames must wait
        // out the interval window instead of both sides burning attempts
        // against Android's single screenshot-rate budget.
        rateSafeTakeScreenshot {
            try {
                takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        // v1.21.6: frame grabbed — the dim wake can release
                        // the display right away.
                        dimWakeActive.value = false
                        // Closes the hardware buffer in all paths.
                        val software = toSoftwareBitmap(result)
                        if (software == null) {
                            Log.e(TAG, "live-screen decode failed")
                            deliverLiveFrame(null, -1, onReady)
                            return
                        }
                        SignalApp.get(this@ScreenshotService).appScope.launch(Dispatchers.Default) {
                            val bytes = runCatching {
                                compressForLive(software, maxDimPx, maxRawBytes)
                            }.getOrNull()
                            deliverLiveFrame(bytes, if (bytes != null) 0 else -1, onReady)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        // v1.23.44 (trio audit SS-2): reset the dim wake —
                        // the ONE-SHOT path resets it in every branch, but
                        // this LIVE-frame failure path forgot, so a stream
                        // ending on a failed frame left DimWakeActivity
                        // alive to its 12 s cap.
                        dimWakeActive.value = false
                        Log.w(TAG, "live-screen takeScreenshot failed: $errorCode")
                        deliverLiveFrame(null, errorCode, onReady)
                    }
                },
            )
            } catch (t: Throwable) {
                // v1.23.44 (SS-2): same family — the throw path is a live
                // capture dying before any callback ever fired.
                dimWakeActive.value = false
                Log.e(TAG, "live-screen takeScreenshot threw", t)
                deliverLiveFrame(null, -1, onReady)
            }
        }
    }

    /** Always hop the callback off the accessibility main thread. */
    private fun deliverLiveFrame(
        bytes: ByteArray?,
        errorCode: Int,
        onReady: (ByteArray?, Int) -> Unit,
    ) {
        SignalApp.get(this).appScope.launch(Dispatchers.Default) { onReady(bytes, errorCode) }
    }

    /**
     * v1.23.15 RATE-SAFE CAPTURE GATE. Android rate-limits
     * AccessibilityService.takeScreenshot: a call landing inside the
     * interval window since the previous one fails outright with
     * ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (code 3; ~333 ms on AOSP,
     * some ROMs longer). This app has THREE capture callers sharing that
     * ONE system budget — the one-shot screenshot command, the Firestore
     * live-screen pump (~1.5 s cadence) and the realtime screen/control
     * pump (~550 ms cadence). They all already run on this service's main
     * thread, so calls never overlap — but nothing SPACED them: a one-shot
     * Snapshot tapped while a realtime screen session was streaming landed
     * between the pump's frames and burned its whole 3-attempt ladder
     * against the rate limit (the remaining "realtime er shomoy snapshot
     * kaj kore na" window after v1.23.14 fixed the post-session one).
     *
     * The gate stamps every takeScreenshot invocation and delays any call
     * that would land within [MIN_SHOT_SPACING_MS] of the previous one.
     * The 550 ms pump never notices (its cadence already exceeds the
     * spacing); a one-shot arriving mid-stream simply waits out the rest
     * of the window — sub-second, inside the owner's wait ceiling — and
     * then succeeds on its FIRST attempt. v1.23.33 (kid ANR batch):
     * every capture path's CALLBACK now lands on the shared capture
     * thread (one queue — calls still never overlap); the gate itself
     * runs on whichever thread invokes it, as before, and the spacing
     * stamp is @Volatile (two racing callers at worst share a window —
     * Android's own rate limit catches the rest).
     */
    private fun rateSafeTakeScreenshot(block: () -> Unit) {
        val since = SystemClock.elapsedRealtime() - lastShotCallAt
        val waitMs = (MIN_SHOT_SPACING_MS - since).coerceAtLeast(0L)
        if (waitMs == 0L) {
            lastShotCallAt = SystemClock.elapsedRealtime()
            block()
        } else {
            mainHandler.postDelayed({
                // v1.23.77 (deep-audit D-15): this postDelayed runs on the
                // COMPANION mainHandler, which survives onDestroy — the dead-
                // instance guard at attemptCapture's entry never sees it. A
                // delayed gate firing after the service died ran the caller's
                // whole block anyway (the one-shot path: wake ladder + a
                // takeScreenshot on a dead service). Re-check the same guard
                // the entry uses and skip silently.
                if (instance == null) {
                    Log.i(TAG, "rate-safe capture skipped — accessibility service gone")
                    return@postDelayed
                }
                lastShotCallAt = SystemClock.elapsedRealtime()
                block()
            }, waitMs)
        }
    }

    /**
     * Live-screen compression — smaller and faster than the one-shot
     * screenshot path. Targets: ≤1080 px / ~60 KB for Firestore chunks, or
     * ≤720 px / ~38 KB for WebRTC realtime screen frames (v1.20.3) so frames
     * encode and cross the data channel at high cadence.
     *
     * v1.21.10 (audit H): those byte numbers are TARGETS, not hard caps —
     * the quality loop floors at 22 and then RETURNS whatever it produced,
     * so a noise-heavy frame can land above the target rather than being
     * dropped (an oversize frame still crosses; a dropped one freezes the
     * stream). Both the source and any scaled copy are recycled.
     */
    private fun compressForLive(
        source: Bitmap,
        maxDimPx: Int = LiveStream.LIVE_SCREEN_MAX_DIM_PX,
        maxRawBytes: Int = LiveStream.LIVE_SCREEN_MAX_RAW_BYTES,
    ): ByteArray? {
        val maxSide = maxOf(source.width, source.height)
        var bitmap = source
        if (maxSide > maxDimPx) {
            val scale = maxDimPx.toFloat() / maxSide
            bitmap = Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        }
        try {
            var quality = 58
            var out: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                out = bos.toByteArray()
                quality -= 12
            } while (out.size > maxRawBytes && quality >= 22)
            return out
        } catch (t: Throwable) {
            Log.e(TAG, "live-screen compression failed", t)
            return null
        } finally {
            if (bitmap !== source) bitmap.recycle()
            source.recycle()
        }
    }

    private fun reportFailure(appContext: Context, signalId: String, reason: String) {
        // v1.22.5 (audit dedup): delegated to the shared SignalApp helper.
        runCatching { SignalApp.get(appContext).reportSignalFailure(signalId, reason) }
    }

    // =====================================================================
    // v1.22.0 SCREEN CONTROL — gesture injection through this SAME service.
    // The owner drives the kid phone remotely: taps, swipes, pattern/PIN
    // strokes and navigation keys, injected at the REAL input layer
    // (dispatchGesture / performGlobalAction) while the control session
    // keeps the display at near-zero brightness — "off to the eye, fully
    // working underneath".
    // =====================================================================

    /** A tap stroke's on-screen duration — fast, but not zero. */
    private fun controlTapMs(): Long = CONTROL_TAP_MS

    /** Map a normalized (0..1) coordinate onto a real display axis. */
    private fun cpx(n: Double, max: Int): Float =
        (n * max).toFloat().coerceIn(0f, max.toFloat())

    /**
     * The real display size in pixels (INCLUDING the system bars) — the
     * coordinate space injected gestures must use. Falls back to display
     * metrics, then to a sane default; never crashes the session over a
     * coordinate question.
     */
    @Suppress("DEPRECATION") // defaultDisplay: the Service-safe API on <= 34
    private fun realScreenSize(): Point {
        val fallback = runCatching {
            val dm = resources.displayMetrics
            Point(dm.widthPixels, dm.heightPixels)
        }.getOrNull() ?: Point(1080, 2400)
        return runCatching {
            val wm = getSystemService(WindowManager::class.java) ?: return fallback
            val display = wm.defaultDisplay ?: return fallback
            val p = Point()
            display.getRealSize(p)
            if (p.x > 0 && p.y > 0) p else fallback
        }.getOrNull() ?: fallback
    }

    /**
     * Run one owner-issued control command. Must run on the service's main
     * thread (system service calls). [onAck] fires EXACTLY once with the
     * outcome: Ok (completed), Cancelled (interrupted by a newer gesture —
     * normal during fast sequences), or Failed(honest reason).
     */
    private fun performControlCommand(
        cmd: ControlProtocol.Command,
        onAck: (ControlProtocol.Ack) -> Unit,
    ) {
        if (cmd is ControlProtocol.Command.Key) {
            onAck(runKey(cmd.action))
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            // Injected events go nowhere on a dark display. The control
            // session normally holds it lit; if it slipped through, say so
            // instead of a silent nothing.
            onAck(ControlProtocol.Ack.Failed("display_off"))
            return
        }
        val size = realScreenSize()
        val builder = GestureDescription.Builder()
        val built = runCatching {
            when (cmd) {
                is ControlProtocol.Command.Tap -> {
                    // A tap is a single-point path stroke — the platform has
                    // NO point-based StrokeDescription ctor (only Path), and
                    // a degenerate moveTo-only path is exactly how a press-
                    // and-release is injected (proven pattern from every
                    // accessibility tap implementation in the wild).
                    // v1.22.1 hardening: a 1 px segment gives the path an
                    // ACTUAL segment — some ROMs' stroke sampler swallows a
                    // zero-length path — and 60 ms gives the target app a
                    // little more down-time to recognize the click. 1 px is
                    // far below the ~8 dp touch slop everywhere, so this
                    // remains a plain tap on every device.
                    val x = cpx(cmd.nx, size.x)
                    val y = cpx(cmd.ny, size.y)
                    val p = android.graphics.Path()
                    p.moveTo(x, y)
                    p.lineTo(if (x >= size.x - 1f) x - 1f else x + 1f, y)
                    builder.addStroke(
                        GestureDescription.StrokeDescription(p, 0L, controlTapMs())
                    )
                    true
                }
                is ControlProtocol.Command.Swipe -> {
                    val p = android.graphics.Path()
                    p.moveTo(cpx(cmd.nx1, size.x), cpx(cmd.ny1, size.y))
                    p.lineTo(cpx(cmd.nx2, size.x), cpx(cmd.ny2, size.y))
                    val d = cmd.durationMs.coerceIn(
                        ControlProtocol.MIN_DURATION_MS, ControlProtocol.MAX_DURATION_MS,
                    )
                    builder.addStroke(GestureDescription.StrokeDescription(p, 0L, d))
                    true
                }
                is ControlProtocol.Command.Path -> {
                    val p = android.graphics.Path()
                    var first = true
                    for (pt in cmd.points) {
                        val x = cpx(pt.nx, size.x)
                        val y = cpx(pt.ny, size.y)
                        if (first) { p.moveTo(x, y); first = false } else p.lineTo(x, y)
                    }
                    val d = cmd.durationMs.coerceIn(
                        ControlProtocol.MIN_DURATION_MS, ControlProtocol.MAX_DURATION_MS,
                    )
                    builder.addStroke(GestureDescription.StrokeDescription(p, 0L, d))
                    true
                }
                // v1.23.86 (advanced touch): the LONG-PRESS — the same
                // 1-px-segment tap shape, held for the command's duration
                // (a down, a still finger, a release: what a long-press IS).
                is ControlProtocol.Command.LongPress -> {
                    val x = cpx(cmd.nx, size.x)
                    val y = cpx(cmd.ny, size.y)
                    val p = android.graphics.Path()
                    p.moveTo(x, y)
                    p.lineTo(if (x >= size.x - 1f) x - 1f else x + 1f, y)
                    builder.addStroke(
                        GestureDescription.StrokeDescription(
                            p, 0L,
                            cmd.durationMs.coerceIn(
                                ControlProtocol.MIN_LONG_MS,
                                ControlProtocol.MAX_LONG_MS,
                            ),
                        )
                    )
                    true
                }
                // v1.23.86 (advanced touch): the DOUBLE TAP — two short
                // 1-px press strokes, the second offset in time inside
                // ONE gesture (StrokeDescription's startTime), so the
                // system's double-tap window always catches the pair no
                // matter the network's round-trip.
                is ControlProtocol.Command.DTap -> {
                    val x = cpx(cmd.nx, size.x)
                    val y = cpx(cmd.ny, size.y)
                    fun pressPath(): android.graphics.Path = android.graphics.Path().apply {
                        moveTo(x, y)
                        lineTo(if (x >= size.x - 1f) x - 1f else x + 1f, y)
                    }
                    builder.addStroke(
                        GestureDescription.StrokeDescription(pressPath(), 0L, controlTapMs())
                    )
                    builder.addStroke(
                        GestureDescription.StrokeDescription(
                            pressPath(), DTAP_SECOND_START_MS, controlTapMs(),
                        )
                    )
                    true
                }
                // v1.23.86 (advanced touch): the PINCH — two vertical
                // strokes starting near the center and moving apart
                // (zoom in) or starting apart and closing in (zoom out).
                // The two "fingers" are symmetric about the tapped
                // center; the travel is a fraction of the shorter axis so
                // it works on every screen size.
                is ControlProtocol.Command.Pinch -> {
                    val cx = cpx(cmd.nx, size.x)
                    val cy = cpx(cmd.ny, size.y)
                    val near = (minOf(size.x, size.y) * PINCH_NEAR_FRACTION).toFloat()
                    val far = (minOf(size.x, size.y) * PINCH_FAR_FRACTION).toFloat()
                    fun fingerPath(fromTop: Boolean, start: Float, end: Float) =
                        android.graphics.Path().apply {
                            moveTo(cx, if (fromTop) cy - start else cy + start)
                            lineTo(cx, if (fromTop) cy - end else cy + end)
                        }
                    val (start, end) = if (cmd.spread) near to far else far to near
                    // The top finger must stay on screen even when the pad
                    // center sits near an edge; a stroke clamped fully off
                    // the display would be a dispatch refusal — coerce
                    // inside and keep the pair symmetric where possible.
                    val d = cmd.durationMs.coerceIn(
                        ControlProtocol.MIN_PINCH_MS, ControlProtocol.MAX_PINCH_MS,
                    )
                    builder.addStroke(
                        GestureDescription.StrokeDescription(fingerPath(true, start, end), 0L, d)
                    )
                    builder.addStroke(
                        GestureDescription.StrokeDescription(fingerPath(false, start, end), 0L, d)
                    )
                    true
                }
                else -> false
            }
        }.getOrDefault(false)
        if (!built) {
            onAck(ControlProtocol.Ack.Failed("bad_gesture"))
            return
        }
        // v1.23.86 (the pattern auto-unlock round): a PATH stroke replayed
        // on a LOCKED keyguard whose pattern pad is NOT on screen draws
        // the whole pattern on the CLOCK and unlocks nothing — the second
        // half of "Auto unlock e pattern lock khola jay na". Stock-style
        // lock screens keep the pad behind a swipe-up bouncer; the
        // keyguard's own tree (the same read the pattern recorder uses)
        // tells us whether a LockPatternView is up RIGHT NOW. When it is
        // not — and only then — one injected swipe-up reveals the pad
        // first, a settle beat lets the bouncer animate in, and THEN the
        // pattern stroke draws. The ack still comes from the stroke's own
        // callback; phones whose pad is already up (or whose tree cannot
        // be read) take the direct path exactly as before.
        if (cmd is ControlProtocol.Command.Path && patternRevealNeeded()) {
            Log.i(
                TAG,
                "control path on a locked keyguard with no pattern pad on " +
                    "screen — swiping the bouncer up before the draw"
            )
            val reveal = GestureDescription.Builder()
            val rp = android.graphics.Path()
            rp.moveTo(cpx(0.5, size.x), cpx(0.74, size.y))
            rp.lineTo(cpx(0.5, size.x), cpx(0.26, size.y))
            reveal.addStroke(
                GestureDescription.StrokeDescription(rp, 0L, PATTERN_REVEAL_SWIPE_MS)
            )
            val revealSent = runCatching {
                dispatchGesture(
                    reveal.build(),
                    object : AccessibilityService.GestureResultCallback() {
                        // Both outcomes let the draw proceed — the reveal is
                        // a best-effort pre-step, never the verdict.
                        override fun onCompleted(g: GestureDescription?) {}
                        override fun onCancelled(g: GestureDescription?) {}
                    },
                    mainHandler,
                )
            }.getOrDefault(false)
            if (revealSent) {
                // 280 ms swipe + the bouncer's ~300 ms animation, plus
                // margin — the stroke lands on a settled pad.
                mainHandler.postDelayed(
                    { dispatchControlGesture(builder.build(), onAck) },
                    PATTERN_REVEAL_SETTLE_MS,
                )
                return
            }
            // The reveal dispatch was refused — draw anyway (the old
            // behavior); the feed is the honest judge.
        }
        dispatchControlGesture(builder.build(), onAck)
    }

    /**
     * v1.23.86: dispatch one built control gesture and ack its outcome
     * (exactly once — Ok on completion, Cancelled when a newer gesture
     * supersedes it mid-flight, Failed when the system refused the
     * dispatch). Shared by the direct path and the pattern-reveal path.
     */
    private fun dispatchControlGesture(
        gesture: GestureDescription,
        onAck: (ControlProtocol.Ack) -> Unit,
    ) {
        val dispatched = runCatching {
            dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        onAck(ControlProtocol.Ack.Ok)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        // A newly dispatched gesture auto-cancels the in-flight
                        // one — normal during fast sequences, not an error.
                        onAck(ControlProtocol.Ack.Cancelled)
                    }
                },
                mainHandler,
            )
        }.getOrDefault(false)
        if (!dispatched) onAck(ControlProtocol.Ack.Failed("dispatch_refused"))
    }

    /**
     * v1.23.86 (the pattern auto-unlock round): true when a PATH command
     * must reveal the keyguard's pattern pad before its stroke draws —
     * the keyguard is LOCKED and no LockPatternView is on screen (the
     * bouncer never came up). False when the phone is unlocked (a plain
     * draw), the pad is already visible, or the tree cannot be read (the
     * FULL flavor's config has no canRetrieveWindowContent — old
     * behavior, no extra gesture).
     */
    private fun patternRevealNeeded(): Boolean {
        if (!AppMode.KID) return false
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked != true) return false
        return patternPadVisible() == false
    }

    /**
     * v1.23.86: is a LockPatternView on screen RIGHT NOW? true = yes,
     * false = the tree is readable and holds no pattern view (the bouncer
     * is hidden), null = the tree cannot be read (no window root yet, or
     * a flavor without content access) — the caller treats null as
     * "cannot tell, do not interfere".
     */
    private fun patternPadVisible(): Boolean? {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return null
        if (root == null) return null
        return runCatching { findPatternViewNode(null) != null }.getOrNull()
    }

    /** Navigation keys via the global actions. v1.23.31: "bright" is
     *  the AUTO-UNLOCK un-dim — not a global action; it swaps the control
     *  session's display back to normal brightness (RealtimeService owns
     *  the display layers). v1.23.64: "dim" is its pair — the owner's
     *  stealth button, near-black until "bright" or the session ends
     *  (also not a global action; both route to RealtimeService, which
     *  acks Failed(no_control_session) when no control session is live). */
    private fun runKey(action: String): ControlProtocol.Ack = runCatching {
        if (action == "bright") {
            val ok = com.signal.receiver.realtime.RealtimeService.instance
                ?.brightenControlDisplay() == true
            return if (ok) ControlProtocol.Ack.Ok
            else ControlProtocol.Ack.Failed("no_control_session")
        }
        if (action == "dim") {
            val ok = com.signal.receiver.realtime.RealtimeService.instance
                ?.dimControlDisplay() == true
            return if (ok) ControlProtocol.Ack.Ok
            else ControlProtocol.Ack.Failed("no_control_session")
        }
        val global = when (action) {
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "notifs" -> AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
            "lock" ->
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    return ControlProtocol.Ack.Failed("lock_requires_android_9")
                } else {
                    AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                }
            else -> return ControlProtocol.Ack.Failed("unknown_key")
        }
        if (performGlobalAction(global)) ControlProtocol.Ack.Ok
        else ControlProtocol.Ack.Failed("key_refused")
    }.getOrDefault(ControlProtocol.Ack.Failed("key_refused"))

    companion object {
        private const val TAG = "ScreenshotService"

        /** Raw JPEG cap (v1.23.68 diet: 320 K -> 240 K — the same
         *  uplink-time knob CameraService's photo cap just turned: a
         *  ~320 K screenshot rides the wire as a ~437 K enc3 envelope,
         *  and on the field phone's weak 4G uplink that is 20-35 s of
         *  pure byte-time EVEN ON the BRIDGE_NOW fast lane. 240 K raw
         *  ≈ 320 K envelope ≈ -25% upload time; at 1280 px the quality
         *  loop lands one step lower and a lock-screen preview loses
         *  nothing. Still safely inside the 1 MiB doc limit. */
        private const val MAX_RAW_BYTES = 240_000
        private const val MAX_DIM_PX = 1280

        /** v1.6.1: capture-reliability knobs (see [attemptCapture]). */
        private const val MAX_CAPTURE_ATTEMPTS = 3
        private const val CAPTURE_RETRY_DELAY_MS = 800L

        /** Round 2 fix (screenshot#2): the rate-limit refusal's own retry
         *  base — see doTakeScreenshot's onFailure. AOSP's takeScreenshot
         *  interval window is ~333 ms, but MIUI/EMUI-class ROMs throttle
         *  1-2 s; the generic 800 ms ladder just burned attempts inside
         *  the window. */
        private const val RATE_LIMIT_RETRY_DELAY_MS = 2_000L

        /** Round 2 fix (screenshot#1): how long the one-shot capture waits
         *  for takeScreenshot's result callback before reporting the honest
         *  timeout (the watchdog in doTakeScreenshot). Normal callbacks land
         *  in well under a second; 10 s stays under DimWakeActivity's 12 s
         *  screenshot cap and the owner's 45 s wait ceiling. */
        private const val SHOT_CALLBACK_TIMEOUT_MS = 10_000L

        private const val SCREEN_WAKE_SETTLE_MS = 600L

        /** v1.21.6: settle time for the layer-2 DimWakeActivity wake. */
        private const val DIM_WAKE_SETTLE_MS = 1_200L

        /** v1.23.15: minimum spacing between successive takeScreenshot
         *  invocations — see [rateSafeTakeScreenshot]. 400 ms clears
         *  AOSP's ~333 ms interval window with margin for stricter ROMs,
         *  while staying UNDER the 550 ms realtime pump cadence so the
         *  pump's rhythm is never stretched by the gate. */
        private const val MIN_SHOT_SPACING_MS = 400L

        /** v1.23.77 (deep-audit D-15): pump-silence window that ends a live
         *  frame session for the display lock-back — see
         *  [livePumpIdleLockBack]. 15 s is 10x the slowest frame cadence
         *  (the 1.5 s Firestore live-screen pump; the realtime pump is
         *  ~550 ms), so a healthy stream never trips it, while the lit
         *  keyguard after a real stream end is cut from the 15-30 s system
         *  timeout down to ~15 s worst case. */
        private const val LIVE_PUMP_IDLE_LOCK_BACK_MS = 15_000L

        /** v1.23.64 (the "captures still arrive slower" fix): how recent a
         *  detected direct-channel stall must be for the screenshot upload
         *  to take the degraded FAST lane (6 s direct probe + bridge)
         *  instead of the full 20 + 8 + bridge ladder. 20 min comfortably covers
         *  the heartbeat's ~15-min stall stamping on a long-degraded phone
         *  (two misses in a row = the stamp is stale and the healthy ladder
         *  resumes); a single one-off stall ages out and the channel gets
         *  the full honest treatment again.
         *  v1.23.65: the DECISION moved to the shared CaptureUploadPlanner
         *  (the photo lane uses it too); this alias keeps the name's
         *  documentation and asserts the mirror at compile time. */
        private const val STALL_FAST_LANE_WINDOW_MS =
            com.signal.receiver.util.CaptureUploadPlanner.FAST_LANE_WINDOW_MS

        /** v1.23.27: keyguard poll cadence while an unlock burst is open
         *  (unlock-success detection + idle close + control-session
         *  discard — see scheduleKeyguardPoll). */
        private const val KEYGUARD_POLL_MS = 800L

        /** v1.23.29: pattern pad snapshot cadence while a pattern burst
         *  is open — fine enough that a human draw (one dot per
         *  ~150-400 ms) lands at most one new dot per tick, which is
         *  what keeps the captured ORDER honest (see PatternRecorder). */
        private const val PATTERN_TICK_MS = 120L

        /** v1.23.15: when the last takeScreenshot call was made
         *  (elapsedRealtime). v1.23.33 (kid ANR batch): @Volatile + usable
         *  from any thread — the capture callers' callbacks now land on
         *  the shared capture thread (see [captureExecutor]); the gate
         *  stamps from whichever thread invokes it. */
        @Volatile private var lastShotCallAt = 0L

        /** v1.21.8: hard cap for the post-capture upload CPU wake lock
         *  (v1.22.10: 2 upload attempts x 30 s + compress + slack;
         *  v1.23.15: the attempts are now 25 s + 10 s — the old 2 x 30 s
         *  could outlast the owner's 45 s screenshot wait ceiling, so a
         *  late-succeeding second attempt landed after the owner had
         *  already given up: the picture never showed AND its cloud copy
         *  was left behind. 25 + 10 + compress + capture-ladder slack
         *  fits inside the owner's window with margin).
         *  v1.23.69 (stability round): the ladder GREW and the cap did
         *  not follow. The bridge tail (SCREENSHOT_BRIDGE_OUTER_MS =
         *  30 s, v1.23.59/67) rides AFTER the two direct attempts, and
         *  the code's own ladder math says "healthy 20+8+30 = 58 s worst
         *  case" — the 45 s auto-release cut the bridge POST off mid-
         *  flight on a dozing, screen-off phone (the exact condition the
         *  lock exists for), turning a deliverable screenshot into
         *  screenshot_upload_timeout. 65 s covers the 58 s ladder +
         *  key-await (2.5 s) + channel-kick (0.4 s) + margin; the
         *  owner-visible ceiling is unaffected (the owner gives up at
         *  45 s but the CLOUD copy still lands, which is what the nudge
         *  ladder's one-shot read picks up). Visible for the
         *  v1.23.69 budget test (StabilityBudgetTest).
         *  v1.23.79 (the screenshot field round): 65 s -> 150 s. The
         *  bridge tail grew from ONE 30 s attempt into the photo class's
         *  full LADDER (attempt 1 at 65 s outer + attempt 2 at 50 s outer
         *  — see the bridge block in doTakeScreenshot), so the ladder's
         *  worst case is now healthy 20+8+65+50 = 143 s; a 65 s cap would
         *  cut the LAST attempt mid-flight on a dozing phone — the exact
         *  condition this lock exists for — and turn a deliverable
         *  screenshot into a fake "upload timeout". 150 s covers 143 s +
         *  key-await (2.5 s) + the shrink pass + margin. The owner-visible
         *  ceiling is unaffected (the nudge ladder one-shot-reads for
         *  ~5 more minutes). */
        internal const val UPLOAD_WAKE_CAP_MS = 150_000L

        /** v1.22.1: injected tap duration (ms) — fast, but with a little
         *  more down-time than the original 48 ms so slower apps still
         *  recognize the click (still a plain tap, well under long-press). */
        private const val CONTROL_TAP_MS = 60L

        /** v1.23.86 (advanced touch): the second press of an injected
         *  DOUBLE TAP starts this far into the gesture — both presses
         *  land well inside the system's ~300 ms double-tap window (the
         *  first press takes 60 ms, the second runs 140-200 ms). */
        private const val DTAP_SECOND_START_MS = 140L

        /** v1.23.86 (advanced touch): the pinch fingers' start/end travel
         *  as fractions of the SHORTER screen axis — near = 6% of axis
         *  (~65 px on a 1080-wide phone), far = 18% (~195 px), enough
         *  travel for every zoomable UI without leaving the display. */
        private const val PINCH_NEAR_FRACTION = 0.06f
        private const val PINCH_FAR_FRACTION = 0.18f

        /** v1.23.86 (the pattern auto-unlock round): the bouncer-reveal
         *  swipe-up's duration, and the settle beat before the pattern
         *  stroke draws (swipe 280 ms + bouncer animation ~300 ms +
         *  margin — the stroke must land on a SETTLED pad or its first
         *  dots land mid-animation and the pattern mistypes). */
        private const val PATTERN_REVEAL_SWIPE_MS = 280L
        private const val PATTERN_REVEAL_SETTLE_MS = 700L

        /** v1.23.7: how long a signal handler waits for an ENABLED
         *  accessibility service to finish binding after a cold process
         *  start (FCM wake / ROM restart). The system bind lands within
         *  a couple of seconds when it lands at all; 8 s stays well
         *  inside the owner's 45 s screenshot ceiling. */
        private const val CONNECT_WAIT_TIMEOUT_MS = 8_000L

        /** v1.23.7: poll cadence while waiting for that bind. */
        private const val CONNECT_POLL_MS = 400L

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * v1.21.6: live flag for the layer-2 dim wake — the screenshot-mode
         * [DimWakeActivity] watches this and finishes itself as soon as the
         * frame has been grabbed (or the hard 12 s safety cap fires), so the
         * display goes dark again promptly instead of staying lit.
         */
        val dimWakeActive = MutableStateFlow(false)

        @Volatile
        private var instance: ScreenshotService? = null

        /** True when the accessibility service is enabled AND connected. */
        val isRunning: Boolean get() = instance != null

        /**
         * v1.23.7: is OUR service switched ON in the system's Accessibility
         * settings? This reads the enabled-services list, not the live
         * connection — the two diverge exactly in the cold-start window
         * (enabled, binding still in flight) that used to be misdiagnosed.
         *
         * Android 13+ returns only the CALLING app's own services here —
         * ours is the only one this process asks about, so the answer is
         * complete on every API level.
         */
        fun isEnabledInSettings(appContext: Context): Boolean {
            val am = appContext.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? AccessibilityManager ?: return false
            val expected = ComponentName(appContext, ScreenshotService::class.java)
            val viaAms = runCatching {
                am.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).any { info ->
                    val si = info.resolveInfo?.serviceInfo ?: return@any false
                    ComponentName(si.packageName, si.name) == expected
                }
            }.getOrDefault(false)
            if (viaAms) return true
            // Round 2 fix (screenshot#5): the MAIN (full-flavor) service
            // config declares no accessibilityFeedbackType, and the AMS
            // query above filters by feedback type — a zero-feedback service
            // never matches ANY mask, so this gate read "disabled" on
            // exactly the flavor whose config drifted (the kid config
            // declares feedbackGeneric; see the round-2 camera report for
            // the XML parity handoff). The Settings.Secure list is the raw
            // source of truth (feedback-type-independent, and closer to
            // this function's own "reads the enabled-services list"
            // contract) — it rescues the drifted flavor.
            return runCatching {
                android.provider.Settings.Secure.getString(
                    appContext.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                )?.contains(expected.flattenToString()) == true
            }.getOrDefault(false)
        }

        /**
         * v1.23.7 COLD-START RACE FIX. `instance == null` has two very
         * different causes and every gate used to conflate them:
         *
         *  1. The service is genuinely OFF in Settings (kid turned it off,
         *     ROM reset it) → fail fast, verdict unchanged.
         *  2. The service is ON but not yet CONNECTED — an FCM push that
         *     cold-starts the process races the system's accessibility
         *     bind: SignalHandler runs within milliseconds while
         *     onServiceConnected() lands up to seconds later. The old
         *     one-shot check read this as "screenshot_service_disabled",
         *     a FALSE verdict — the owner re-checked Settings, found the
         *     service on, and the screenshot "just didn't work" until the
         *     process happened to stay warm (classic EMUI kill/restart
         *     cycle: works all day, fails every morning).
         *
         * This gate now distinguishes them: instant true when already
         * connected, instant false when disabled, and up to
         * [CONNECT_WAIT_TIMEOUT_MS] of patient polling when the bind is
         * merely in flight. Safe to call from any signal handler — each
         * signal runs on its own coroutine, so the wait never delays
         * another command.
         */
        suspend fun awaitEnabledAndConnected(
            appContext: Context,
            timeoutMs: Long = CONNECT_WAIT_TIMEOUT_MS,
        ): Boolean {
            if (instance != null) return true
            if (!isEnabledInSettings(appContext)) return false
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (instance == null && SystemClock.elapsedRealtime() < deadline) {
                delay(CONNECT_POLL_MS)
            }
            return instance != null
        }

        /**
         * Entry point used by SignalHandler. Safe no-op when the service is
         * not currently connected (returns false so the caller can report it).
         * The capture always hops to the service's main thread — SignalHandler
         * calls this from an IO dispatcher, and system service calls are
         * safest on a Looper thread.
         */
        fun requestCapture(appContext: Context, signalId: String): Boolean {
            val svc = instance ?: return false
            val main = ContextCompat.getMainExecutor(svc)
            return runCatching {
                main.execute { svc.captureNow(appContext.applicationContext, signalId) }
            }.isSuccess
        }

        /**
         * LIVE SCREEN entry point (v1.6.0), used by LiveStreamService for
         * each frame of a live screen broadcast. Returns false when the
         * accessibility service is not connected.
         *
         * [onReady] is invoked exactly once, on a background dispatcher,
         * with the compressed JPEG bytes — or null when the frame could not
         * be captured/compressed (soft failure; caller retries next tick).
         */
        fun requestLiveFrame(onReady: (ByteArray?) -> Unit): Boolean =
            requestLiveFrameWithCode(
                LiveStream.LIVE_SCREEN_MAX_DIM_PX,
                LiveStream.LIVE_SCREEN_MAX_RAW_BYTES,
            ) { bytes, _ -> onReady(bytes) }

        /**
         * v1.20.3 REALTIME SCREEN entry point: lets the caller pick the
         * faster realtime compression target (720 px / 38 KB) AND inspect
         * the accessibility errorCode (3 = rate limit, 1 = display/internal
         * transition) so a fast 550 ms cadence that hits Android's rate
         * limit backs off cleanly instead of counting toward the 5-strike
         * fatal failure streak.
         */
        fun requestLiveFrameWithCode(
            maxDimPx: Int = Realtime.RT_SCREEN_MAX_DIM_PX,
            maxRawBytes: Int = Realtime.RT_SCREEN_MAX_RAW_BYTES,
            onReady: (ByteArray?, Int) -> Unit,
        ): Boolean {
            val svc = instance ?: return false
            val main = ContextCompat.getMainExecutor(svc)
            return runCatching {
                main.execute { svc.captureFrameForLive(maxDimPx, maxRawBytes, onReady) }
            }.isSuccess
        }

        /**
         * v1.22.0 SCREEN CONTROL entry point — RealtimeService's control
         * router calls this for every ctl: message that arrives over the
         * data channel. Hops to the service's main thread and injects the
         * gesture / runs the navigation key. [onAck] fires exactly once.
         * Returns false only when the accessibility service is not
         * connected (the caller reports "accessibility_gone").
         */
        fun requestControlGesture(
            cmd: ControlProtocol.Command,
            onAck: (ControlProtocol.Ack) -> Unit,
        ): Boolean {
            val svc = instance ?: return false
            val main = ContextCompat.getMainExecutor(svc)
            return runCatching {
                main.execute {
                    runCatching { svc.performControlCommand(cmd, onAck) }
                        .onFailure {
                            Log.w(TAG, "control gesture crashed: ${it.message}")
                            onAck(ControlProtocol.Ack.Failed("dispatch_crashed"))
                        }
                }
            }.isSuccess
        }

        /**
         * v1.22.0: sleep the display RIGHT NOW (GLOBAL_ACTION_LOCK_SCREEN) —
         * the control session's stealth lock-back at its end, mirroring the
         * one-shot screenshot path's v1.21.8 fix: finishing DimWakeActivity
         * alone leaves the panel lit until the system timeout. False when
         * the service is gone or the platform is older than Android 9.
         */
        fun requestLockScreen(): Boolean {
            val svc = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
            val main = ContextCompat.getMainExecutor(svc)
            return runCatching {
                main.execute {
                    runCatching { svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) }
                }
            }.isSuccess
        }
    }
}
