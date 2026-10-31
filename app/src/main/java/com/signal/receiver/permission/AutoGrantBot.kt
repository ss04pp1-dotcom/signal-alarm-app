package com.signal.receiver.permission

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * v1.22.31 AUTO-GRANT BOT (kid build only).
 *
 * The accessibility service [com.signal.receiver.screenshot.ScreenshotService]
 * forwards its window events here. While NO task is armed — the normal case,
 * 99.9% of the service's life — [onEvent] returns on the first line and the
 * bot costs nothing.
 *
 * While a task IS armed (the permission chain arms one right before firing
 * a step's ask) the bot:
 *   1. presses the allow/activate button on system permission dialogs
 *      (exact label match only, deny-guarded — see [AutoGrantPolicy]);
 *   2. for Settings-page steps: finds our app's row in the list, opens it,
 *      flips the unchecked toggle, presses any confirm dialog that pops up;
 *   3. re-checks the step's verify() continuously; the moment it holds,
 *      reports success;
 *   4. presses BACK out of the system pages so the chain's activity comes
 *      back to the foreground and the cascade continues;
 *   5. ALWAYS gives up at its deadline: it leaves the page, reports failure
 *      (the chain advances without halting — retried on the next launch)
 *      and never loops forever.
 *
 * Everything is main-thread only (accessibility events, the chain and this
 * handler all live on the main looper); @Synchronized guards the rare
 * cross-thread arming from coroutines.
 *
 * The ONE thing this bot can never do is enable the accessibility service
 * itself — it does not exist until a human flips that toggle once. That
 * seed stays manual (see the chain's first step).
 */
object AutoGrantBot {

    /** Result of one armed task, consumed by the permission chain. */
    data class Outcome(
        val seq: Long,
        val stepKey: String,
        val mode: AutoGrantPolicy.GrantMode,
        val granted: Boolean,
    )

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var service: AccessibilityService? = null
    @Volatile private var armed: ArmedTask? = null
    @Volatile private var returnAfterConnect = false
    @Volatile private var backLoopActive = false
    private var seq = 0L

    private val _outcomes = MutableStateFlow<Outcome?>(null)
    val outcomes: StateFlow<Outcome?> get() = _outcomes

    /** Mutable per-task progress. Owned by the main thread. */
    private class ArmedTask(val spec: AutoGrantPolicy.GrantTaskSpec) {
        val startedAt = SystemClock.elapsedRealtime()
        var finished = false
        // walk progress
        var hopIndex = 0
        var hopClickedAt = 0L
        var rowClickedAt = 0L
        var rowPhaseDone = false
        var switchClicks = 0
        var lastSwitchClickAt = 0L
        // shared click pacing
        var quietUntil = 0L

        val verifyRunnable: Runnable = object : Runnable {
            override fun run() {
                val t = armed ?: return
                if (t !== this@ArmedTask || t.finished) return
                if (t.spec.verify?.invoke() == true) {
                    finish(t, granted = true)
                } else {
                    handler.postDelayed(this, 700)
                }
            }
        }

        val watchdogRunnable: Runnable = object : Runnable {
            override fun run() {
                val t = armed ?: return
                if (t !== this@ArmedTask || t.finished) return
                finish(t, granted = t.spec.verify?.invoke() == true)
            }
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle (called from ScreenshotService)
    // ------------------------------------------------------------------

    /** Service connected. If the chain asked us to walk the user back to
     *  the app after they enabled accessibility, do so shortly. */
    fun attach(svc: AccessibilityService) {
        if (!AppMode.KID) return
        service = svc
        if (returnAfterConnect) {
            returnAfterConnect = false
            // Give the ROM a moment to settle its accessibility list page
            // (and any post-enable confirmation) before walking back.
            handler.postDelayed({ backOutOfSystemUi() }, 1500)
        }
    }

    fun detach() {
        service = null
        clearArmed()
    }

    /** The chain calls this right before opening Accessibility settings:
     *  once the human enables the service (and we connect), we walk the
     *  phone back to the app so the cascade can continue. */
    fun requestReturnAfterConnect() {
        returnAfterConnect = true
    }

    // ------------------------------------------------------------------
    // Arming (called from the permission chain, before it fires the ask)
    // ------------------------------------------------------------------

    @Synchronized
    fun arm(spec: AutoGrantPolicy.GrantTaskSpec) {
        if (!AppMode.KID) return
        clearArmed()
        // Drop any stale outcome for this key so a re-arm (background
        // location's runtime→walk fallback) starts from a clean slate —
        // the chain must not mistake the FAILED runtime attempt for the
        // walk's result. No emission when the key differs (StateFlow
        // only emits on real changes).
        _outcomes.value = _outcomes.value?.takeIf { it.stepKey != spec.key }
        val t = ArmedTask(spec)
        armed = t
        handler.postDelayed(t.verifyRunnable, 700)
        handler.postDelayed(t.watchdogRunnable, spec.timeoutMs)
    }

    @Synchronized
    fun disarmStep(stepKey: String) {
        if (armed?.spec?.key == stepKey) clearArmed()
    }

    @Synchronized
    fun disarmAll() = clearArmed()

    /** Latest outcome for a step, if any (chain uses this to distinguish a
     *  bot failure from a human refusal). */
    fun lastOutcomeFor(stepKey: String): Outcome? =
        _outcomes.value?.takeIf { it.stepKey == stepKey }

    @Synchronized
    private fun clearArmed() {
        armed?.let { t ->
            t.finished = true
            handler.removeCallbacks(t.verifyRunnable)
            handler.removeCallbacks(t.watchdogRunnable)
        }
        armed = null
    }

    @Synchronized
    private fun finish(t: ArmedTask, granted: Boolean) {
        if (t.finished) return
        t.finished = true
        if (armed === t) armed = null
        handler.removeCallbacks(t.verifyRunnable)
        handler.removeCallbacks(t.watchdogRunnable)
        seq += 1
        _outcomes.value = Outcome(seq, t.spec.key, t.spec.mode, granted)
        when (t.spec.mode) {
            AutoGrantPolicy.GrantMode.SETTINGS_WALK ->
                // Leave the Settings page either way so the chain's activity
                // returns to the foreground.
                backOutOfSystemUi()
            AutoGrantPolicy.GrantMode.DIALOG ->
                if (!granted) {
                    // Dismiss a dialog we could not click, so the system
                    // fires the launcher callback / resume the chain expects.
                    service?.let { svc ->
                        runCatching {
                            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        }
                    }
                }
        }
    }

    // ------------------------------------------------------------------
    // Event engine (called from ScreenshotService.onAccessibilityEvent)
    // ------------------------------------------------------------------

    fun onEvent(event: AccessibilityEvent?) {
        val t = armed ?: return
        if (t.finished) return
        val svc = service ?: return
        val pkg = event?.packageName?.toString() ?: return
        // NEVER act on our own app's UI (its buttons may share labels).
        if (pkg == svc.packageName) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        val now = SystemClock.elapsedRealtime()
        if (now < t.quietUntil) return

        val settingsish = AutoGrantPolicy.isSettingsPackage(pkg)
        val dialogish = AutoGrantPolicy.isDialogPackage(pkg)
        if (!settingsish && !dialogish) return

        val root = runCatching { svc.rootInActiveWindow }.getOrNull() ?: return

        // 1) Fast path: the grant may already hold.
        if (t.spec.verify?.invoke() == true) {
            finish(t, granted = true)
            return
        }
        // 2) Allow-text buttons — for dialogs, and for confirm popups that
        //    appear on top of Settings pages during walks.
        if (clickAllowText(root, t.spec.allowTexts)) {
            t.quietUntil = SystemClock.elapsedRealtime() + 450
            return
        }
        // 3) Settings walking.
        if (t.spec.mode == AutoGrantPolicy.GrantMode.SETTINGS_WALK && settingsish) {
            walk(root, t, now)
        }
    }

    // ------------------------------------------------------------------
    // Click helpers
    // ------------------------------------------------------------------

    /** Click the first button whose text/contentDescription EXACTLY equals
     *  one of [allowTexts] (preference order preserved). */
    private fun clickAllowText(root: AccessibilityNodeInfo, allowTexts: List<String>): Boolean {
        for (text in allowTexts) {
            val nodes = runCatching {
                root.findAccessibilityNodeInfosByText(text)
            }.getOrNull() ?: continue
            val hit = nodes.firstOrNull { node ->
                val label = runCatching {
                    node.text?.toString() ?: node.contentDescription?.toString()
                }.getOrNull()
                AutoGrantPolicy.matchedAllowText(label, allowTexts) != null
            } ?: continue
            if (clickNode(hit)) return true
        }
        return false
    }

    /** Multi-phase Settings walk: hop rows → our row → unchecked toggle. */
    private fun walk(root: AccessibilityNodeInfo, t: ArmedTask, now: Long) {
        val spec = t.spec

        // Phase 0: scripted intermediate hops (e.g. App info → Permissions
        // → Location for the background-location fallback).
        if (t.hopIndex < spec.hopTexts.size) {
            if (t.hopClickedAt != 0L && now - t.hopClickedAt < 900) return
            val hop = spec.hopTexts[t.hopIndex]
            val node = findRow(root, hop) ?: run {
                // Hop label absent → skip the script after a grace period.
                if (t.hopClickedAt != 0L && now - t.hopClickedAt > 2500) {
                    t.hopIndex = spec.hopTexts.size
                }
                return
            }
            if (clickNode(node)) {
                t.hopIndex += 1
                t.hopClickedAt = now
                t.quietUntil = now + 700
            }
            return
        }

        // Phase 1: find and open our app's row in the list page.
        if (!t.rowPhaseDone) {
            if (now - t.startedAt < 800) return // let the page settle
            val row = findRow(root, spec.rowLabels)
            if (row != null && clickNode(row)) {
                t.rowPhaseDone = true
                t.rowClickedAt = now
                t.quietUntil = now + 700
                return
            }
            // No clickable row (direct single-toggle page, or a ROM that
            // renders only a non-clickable title match) → move on.
            if (now - t.startedAt > 3000) t.rowPhaseDone = true
            return
        }

        // Phase 2: flip the one unchecked toggle.
        if (t.switchClicks >= 3) return
        val settleFrom = maxOf(t.rowClickedAt, t.lastSwitchClickAt, t.hopClickedAt)
        if (now - settleFrom < 1000) return
        val sw = findCheckableOff(root) ?: return
        if (clickNode(sw)) {
            t.switchClicks += 1
            t.lastSwitchClickAt = now
            t.quietUntil = now + 700
        }
    }

    /** First node whose text/contentDescription CONTAINS one of [labels]
     *  (case-insensitive) — Settings rows render as label + status text. */
    private fun findRow(root: AccessibilityNodeInfo, labels: List<String>): AccessibilityNodeInfo? {
        for (label in labels) {
            if (label.isBlank()) continue
            val nodes = runCatching {
                root.findAccessibilityNodeInfosByText(label)
            }.getOrNull() ?: continue
            val hit = nodes.firstOrNull { node ->
                val txt = runCatching {
                    node.text?.toString() ?: node.contentDescription?.toString()
                }.getOrNull() ?: ""
                txt.contains(label, ignoreCase = true)
            } ?: continue
            return hit
        }
        return null
    }

    /** BFS for an ENABLED, UNCHECKED, checkable node (Switch / CheckBox /
     *  ToggleButton). Only ever clicks switches that are OFF — clicking an
     *  ON switch would DISABLE a permission. */
    private fun findCheckableOff(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        runCatching { queue.add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val n = queue.removeFirst()
            visited += 1
            val ok = runCatching {
                val cls = n.className?.toString() ?: ""
                n.isCheckable && !n.isChecked && n.isEnabled &&
                    (cls.contains("Switch") || cls.contains("CheckBox") ||
                        cls.contains("ToggleButton"))
            }.getOrDefault(false)
            if (ok) return n
            runCatching {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return null
    }

    /** Click [node] — or its nearest clickable ancestor (up to 5 hops).
     *  performAction(CLICK) fails on non-clickable nodes, which is exactly
     *  the signal to climb one level toward the clickable container. */
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(5) {
            val n = current ?: return false
            if (runCatching {
                    n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }.getOrDefault(false)
            ) {
                return true
            }
            current = runCatching { n.parent }.getOrNull()
        }
        return false
    }

    /** Press BACK until we are out of system UI (max 4 presses, stops as
     *  soon as our own app or anything non-system is in front). Used after
     *  walks and after the accessibility seed is granted, so the chain's
     *  activity returns to the foreground. */
    private fun backOutOfSystemUi() {
        if (backLoopActive) return
        val svc = service ?: return
        backLoopActive = true
        val runnable = object : Runnable {
            var backs = 0
            override fun run() {
                val s = service
                if (s == null) {
                    backLoopActive = false
                    return
                }
                val active = runCatching {
                    s.rootInActiveWindow?.packageName?.toString()
                }.getOrNull()
                when {
                    active == null -> backLoopActive = false
                    active == s.packageName -> backLoopActive = false
                    !AutoGrantPolicy.isSettingsPackage(active) -> backLoopActive = false
                    backs >= 4 -> backLoopActive = false
                    else -> {
                        runCatching {
                            s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        }
                        backs += 1
                        handler.postDelayed(this, 450)
                    }
                }
            }
        }
        handler.postDelayed(runnable, 300)
    }
}
