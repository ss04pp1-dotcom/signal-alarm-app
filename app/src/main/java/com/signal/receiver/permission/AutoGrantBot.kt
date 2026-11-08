package com.signal.receiver.permission

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.signal.receiver.util.AppMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * v1.23.30 AUTO-GRANT BOT (kid build only) — RESURRECTED from v1.22.35
 * (removed in v1.23.0 at the owner's then request, brought back by the
 * v1.23.30 mandate: every permission taken from the phone alone, however
 * long it takes — "joto permission lage shob neuya jabe… shudhu phone
 * theke… akdom top max level power"). Identical hardened engine, plus the
 * EMUI App Launch master-switch walk the 99%-reachability fix needs.
 *
 * The accessibility service [com.signal.receiver.screenshot.ScreenshotService]
 * forwards its window events here. While NO task is armed — the normal case,
 * 99.9% of the service's life — [onEvent] returns on the first line and the
 * bot costs nothing (the unlock/pattern recorders sharing the event stream
 * never notice it).
 *
 * While a task IS armed (the permission chain arms one right before firing
 * a step's ask) the bot:
 *   1. presses the allow/activate button on system permission dialogs
 *      (exact label match only, deny-guarded — see [AutoGrantPolicy]);
 *   2. for Settings-page steps: finds our app's row in the list — SCROLLING
 *      the list when our row is off-screen (v1.22.32: EMUI ignores the
 *      package URI on "Display over other apps" and shows a 67-app list;
 *      our row must be scrolled to), opens it, flips the unchecked toggle,
 *      presses any confirm dialog that pops up;
 *   3. v1.23.30: on EMUI App Launch pages, turns the checked "Manage
 *      automatically" master OFF (the one sanctioned OFF-flip — see
 *      [AutoGrantPolicy.EMUI_MANAGE_AUTO_OFF_TEXTS]) so the three
 *      keep-alive toggles (Auto-launch / Secondary launch / Run in
 *      background) become settable;
 *   4. re-checks the step's verify() continuously; the moment it holds,
 *      reports success;
 *   5. presses BACK out of the system pages so the chain's activity comes
 *      back to the foreground and the cascade continues;
 *   6. ALWAYS gives up at its deadline (or earlier, when it has searched
 *      everything it can reach): it leaves the page, reports failure
 *      (the chain advances without halting — retried on the next launch)
 *      and never loops forever.
 *
 * v1.22.32 field-report fixes (kid CLK-LX2, EMUI 10, English system locale)
 * carried forward verbatim:
 *   - "Allow" as a STATUS TEXT in Settings lists was clicked as if it were
 *     a dialog button, opening a foreign app's page (Albums). Allow-text
 *     clicks are now restricted to DIALOG-package windows only, and the
 *     poll path additionally requires a button-CLASS node.
 *   - runtime dialogs could be missed when their window event carried an
 *     unexpected package or arrived before the tree was readable: a 220 ms
 *     poll now re-reads the active window (plus the window list) and
 *     presses the allow button itself — package-agnostic.
 *   - the walk never scrolled lazy Settings lists, so our row ("Google
 *     Play service" — the kid decoy label — ~20th of 67) was never found;
 *     it also blindly flipped the first unchecked switch it saw. The walk
 *     now scrolls to our row and flips toggles ONLY on a page that
 *     identifies as ours.
 *
 * Everything is main-thread only (accessibility events, the chain and this
 * handler all live on the main looper); @Synchronized guards the rare
 * cross-thread arming from coroutines.
 *
 * The ONE thing this bot can never do is enable the accessibility service
 * itself — it does not exist until a human flips that toggle once. That
 * seed stays manual (see the chain's first walk step).
 */
object AutoGrantBot {

    /** Result of one armed task (kept for diagnostics/logging parity with
     *  v1.22.35; the v1.23.30 chain advances on system callbacks only). */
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

    /** Max pages the walk scrolls a Settings list while hunting our row. */
    private const val MAX_SCROLLS = 14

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
        // v1.23.30: the EMUI master "Manage automatically" off-flip —
        // one click per task, never repeated.
        var masterOffClicked = false
        var scrolls = 0
        var lastScrollAt = 0L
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

        /** v1.22.32: package-agnostic dialog presser. The camera runtime
         *  dialog on EMUI 10 sat unpressed because the one event-driven
         *  attempt either carried a package outside our dialog list or
         *  arrived before the window tree was readable. This poll re-reads
         *  the active window (and every window) every ~220 ms and presses
         *  the allow BUTTON itself — restricted to button-CLASS nodes with
         *  an exact, deny-guarded label so a Settings list's "Allow"
         *  status TEXT (a TextView, the Albums bug) can never be clicked. */
        val pollRunnable: Runnable = object : Runnable {
            override fun run() {
                val t = armed ?: return
                if (t !== this@ArmedTask || t.finished) return
                if (SystemClock.elapsedRealtime() >= t.quietUntil) {
                    pollDialogButtons(t)
                }
                handler.postDelayed(this, 220)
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

    /** v1.23.30: cancel a pending return-after-connect request (the chain
     *  halted — a much later, unrelated enable must not walk the phone
     *  home out of nowhere). */
    fun cancelReturnAfterConnect() {
        returnAfterConnect = false
    }

    // ------------------------------------------------------------------
    // Arming (called from the permission chain, before it fires the ask)
    // ------------------------------------------------------------------

    @Synchronized
    fun arm(spec: AutoGrantPolicy.GrantTaskSpec) {
        if (!AppMode.KID) return
        clearArmed()
        // Drop any stale outcome for this key so a re-arm (background
        // location's runtime→walk fallback) starts from a clean slate.
        _outcomes.value = _outcomes.value?.takeIf { it.stepKey != spec.key }
        val t = ArmedTask(spec)
        armed = t
        handler.postDelayed(t.verifyRunnable, 700)
        handler.postDelayed(t.watchdogRunnable, spec.timeoutMs)
        handler.postDelayed(t.pollRunnable, 220)
    }

    @Synchronized
    fun disarmStep(stepKey: String) {
        if (armed?.spec?.key == stepKey) clearArmed()
    }

    @Synchronized
    fun disarmAll() = clearArmed()

    /** Latest outcome for a step, if any (kept for diagnostics parity). */
    fun lastOutcomeFor(stepKey: String): Outcome? =
        _outcomes.value?.takeIf { it.stepKey == stepKey }

    @Synchronized
    private fun clearArmed() {
        armed?.let { t ->
            t.finished = true
            handler.removeCallbacks(t.verifyRunnable)
            handler.removeCallbacks(t.watchdogRunnable)
            handler.removeCallbacks(t.pollRunnable)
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
        handler.removeCallbacks(t.pollRunnable)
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
        // 2) Allow-text buttons — for DIALOG windows ONLY (runtime dialogs
        //    plus confirm popups that appear on top of Settings pages during
        //    walks). NEVER on Settings pages themselves: their lists show
        //    "Allow" as a plain status text, and clicking it opens a
        //    foreign app's page (the v1.22.31 Albums bug — the walk below
        //    is the only thing allowed to touch a Settings list page).
        if (dialogish && clickAllowText(root, t.spec.allowTexts)) {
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
     *  one of [allowTexts] (preference order preserved). v1.22.33: a
     *  locale-independent view-ID match is tried FIRST — the AOSP dialog
     *  button ids survive every ROM skin, including EMUI's. */
    private fun clickAllowText(root: AccessibilityNodeInfo, allowTexts: List<String>): Boolean {
        findAllowViewById(root)?.let { if (clickNode(it)) return true }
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

    /** Poll path: like [clickAllowText] but the matched node must itself be
     *  a button-CLASS widget (Button / ImageButton / RadioButton…). Switch,
     *  CheckBox and ToggleButton are deliberately rejected — clicking a
     *  state widget TOGGLES it, so a foreign already-ON switch labeled
     *  "Allow" must never be flipped off — and Settings lists render
     *  status texts as TextViews, which are excluded here too. */
    private fun clickAllowButton(root: AccessibilityNodeInfo, allowTexts: List<String>): Boolean {
        // v1.22.33: view-ID first (locale-independent), then the
        // button-class + exact-label path.
        findAllowViewById(root)?.let { if (clickNode(it)) return true }
        for (text in allowTexts) {
            val nodes = runCatching {
                root.findAccessibilityNodeInfosByText(text)
            }.getOrNull() ?: continue
            val hit = nodes.firstOrNull { node ->
                val cls = runCatching { node.className?.toString() }.getOrNull()
                if (!AutoGrantPolicy.isButtonClassName(cls)) return@firstOrNull false
                val label = runCatching {
                    node.text?.toString() ?: node.contentDescription?.toString()
                }.getOrNull()
                AutoGrantPolicy.matchedAllowText(label, allowTexts) != null
            } ?: continue
            if (clickNode(hit)) return true
        }
        return false
    }

    /** v1.22.32 poll: search every window the service can see (the active
     *  window first, then the rest) and press the allow button in any
     *  NON-OUR window. Runs every ~220 ms while a task is armed, so a
     *  dialog whose event we never classified still gets pressed within a
     *  quarter second of appearing. */
    private fun pollDialogButtons(t: ArmedTask) {
        val svc = service ?: return
        val roots = mutableListOf<AccessibilityNodeInfo>()
        runCatching { svc.rootInActiveWindow }.getOrNull()?.let { roots.add(it) }
        runCatching { svc.windows }.getOrNull()?.forEach { w ->
            runCatching { w.root }.getOrNull()?.let { roots.add(it) }
        }
        for (root in roots) {
            val pkg = runCatching { root.packageName?.toString() }.getOrNull()
            // NEVER act on our own app's UI (its buttons share labels).
            if (pkg == svc.packageName) continue
            if (clickAllowButton(root, t.spec.allowTexts)) {
                t.quietUntil = SystemClock.elapsedRealtime() + 450
                return
            }
        }
    }

    /** Multi-phase Settings walk: hop rows → our row (scrolling the list
     *  when it is off-screen) → the EMUI master OFF (v1.23.30, when the
     *  spec carries switchOffTexts) → the one unchecked toggle — and ONLY
     *  on a page that identifies as ours (v1.22.32: the Albums lesson — a
     *  foreign page is never touched, we BACK out of it instead). */
    private fun walk(root: AccessibilityNodeInfo, t: ArmedTask, now: Long) {
        val spec = t.spec

        // Phase 0: scripted intermediate hops (e.g. App info → Permissions
        // → Location → "Allow all the time" for the background-location
        // fallback). Completing the hops also proves every later page is
        // ours — we started from our own app-details page.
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

        // Page identity: our app/service label is on this page, or we
        // hopped here from our own app-details page. WITHOUT identity the
        // walk may click NOTHING — that is what keeps it out of foreign
        // apps' pages (Albums) however it got there.
        val identity = findRow(root, spec.rowLabels) != null ||
            (spec.hopTexts.isNotEmpty() && t.hopIndex >= spec.hopTexts.size)

        // Phase 1: find and open our app's row in the list page.
        if (!t.rowPhaseDone) {
            if (now - t.startedAt < 800) return // let the page settle

            val scrollable = findScrollable(root)
            if (scrollable == null) {
                // No list here: either a direct single-toggle detail page
                // for our app (package-URI honored / hopped into) — go
                // straight to the toggle — or a foreign page we must never
                // touch: leave it quickly and quietly.
                if (identity) {
                    t.rowPhaseDone = true
                    t.rowClickedAt = now
                } else if (now - t.startedAt > 2500) {
                    finish(t, granted = spec.verify?.invoke() == true)
                }
                return
            }

            val row = findRow(root, spec.rowLabels)
            if (row != null) {
                if (clickNode(row)) {
                    t.rowPhaseDone = true
                    t.rowClickedAt = now
                    t.quietUntil = now + 700
                }
                return
            }
            // Our row is not rendered — Settings lists lay out lazily, so
            // SCROLL it into view instead of giving up (EMUI's overlay list
            // holds 67 apps; ours is ~20th, several screens down).
            if (t.scrolls < MAX_SCROLLS && now - t.lastScrollAt >= 500) {
                val scrolled = runCatching {
                    scrollable.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }.getOrDefault(false)
                if (scrolled) {
                    t.scrolls += 1
                    t.lastScrollAt = now
                    t.quietUntil = now + 450
                }
            } else if (t.scrolls >= MAX_SCROLLS || now - t.startedAt > 8000) {
                // Searched everything reachable — leave WITHOUT touching a
                // single foreign control. BACK returns the chain's
                // activity; the step retries on the next app launch.
                finish(t, granted = spec.verify?.invoke() == true)
            }
            return
        }

        // Phase 2: flip the switches — only while the page still
        // identifies as ours.
        if (!identity) {
            if (now - t.startedAt > 2500) {
                finish(t, granted = spec.verify?.invoke() == true)
            }
            return
        }
        if (t.switchClicks >= 3) return
        val settleFrom = maxOf(t.rowClickedAt, t.lastSwitchClickAt, t.hopClickedAt)
        if (now - settleFrom < 1000) return

        // v1.23.30 EMUI MASTER: turn the checked "Manage automatically"
        // switch OFF — once per task, only on our verified page, only for
        // the exact label set the spec carries. This is the ONE sanctioned
        // disable: without it the App Launch detail page hides (or ignores)
        // the three keep-alive toggles the 99%-reachability fix needs.
        if (!t.masterOffClicked && spec.switchOffTexts.isNotEmpty()) {
            val master = findSwitchOnTarget(root, spec.switchOffTexts)
            if (master != null) {
                if (clickNode(master)) {
                    t.masterOffClicked = true
                    t.switchClicks += 1
                    t.lastSwitchClickAt = now
                    // The ROM may pop the "Manage manually?" dialog with the
                    // three toggles + OK — the poll presses OK; give the
                    // dialog time to appear before any direct switch work.
                    t.quietUntil = now + 900
                }
                return
            }
        }

        val sw = findCheckableOff(root) ?: run {
            // v1.22.33 finishWhenSettled: nothing left to flip on OUR page
            // (autostart-style steps with no readable grant state) — settle,
            // then finish successfully instead of idling to the watchdog.
            // v1.23.30: the EMUI master must be gone too before "settled"
            // can be believed (it is still checked = we did nothing yet).
            val masterStillOn = !t.masterOffClicked &&
                spec.switchOffTexts.isNotEmpty() &&
                findSwitchOnTarget(root, spec.switchOffTexts) != null
            if (spec.finishWhenSettled && !masterStillOn && now - settleFrom > 2000) {
                finish(t, granted = true)
            }
            return
        }
        if (clickNode(sw)) {
            t.switchClicks += 1
            t.lastSwitchClickAt = now
            t.quietUntil = now + 700
        }
    }

    /** v1.22.33: BFS for an enabled node whose view id is a known
     *  allow-button id ([AutoGrantPolicy.ALLOW_VIEW_IDS]) — the AOSP
     *  permissioncontroller / packageinstaller button ids, which EMUI 10
     *  keeps. Locale-independent, so a ROM whose button label the text
     *  lists missed still gets pressed. */
    private fun findAllowViewById(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        runCatching { queue.add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 400) {
            val n = queue.removeFirst()
            visited += 1
            val id = runCatching { n.viewIdResourceName }.getOrNull()
            if (AutoGrantPolicy.isAllowViewId(id) &&
                runCatching { n.isEnabled }.getOrDefault(false)
            ) return n
            runCatching {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return null
    }

    /** BFS for the first scrollable container (the Settings list). */
    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        runCatching { queue.add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val n = queue.removeFirst()
            visited += 1
            if (runCatching { n.isScrollable }.getOrDefault(false)) return n
            runCatching {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return null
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

    /**
     * v1.23.30: the EMUI master-switch finder — a CHECKED, ENABLED,
     *  checkable Switch/CheckBox/ToggleButton whose OWN text or a label
     *  inside its immediate row (parent subtree, bounded) matches one of
     *  [switchOffTexts]. EMUI renders the row as
     *  LinearLayout[ TextView("Manage automatically"), Switch(checked) ] —
     *  the switch node itself is textless, so the row context is what
     *  identifies it. Only ever called from the walk's verified-ours phase.
     */
    private fun findSwitchOnTarget(
        root: AccessibilityNodeInfo,
        switchOffTexts: List<String>,
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        runCatching { queue.add(root) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 600) {
            val n = queue.removeFirst()
            visited += 1
            val ok = runCatching {
                val cls = n.className?.toString() ?: ""
                val isSwitch = cls.contains("Switch") || cls.contains("CheckBox") ||
                    cls.contains("ToggleButton")
                isSwitch && n.isCheckable && n.isChecked && n.isEnabled
            }.getOrDefault(false)
            if (ok) {
                // The switch's own label, or a label in its immediate row.
                val own = runCatching {
                    n.text?.toString() ?: n.contentDescription?.toString()
                }.getOrNull()
                if (AutoGrantPolicy.matchesSwitchOff(own, switchOffTexts)) return n
                val parent = runCatching { n.parent }.getOrNull()
                if (parent != null && rowContainsLabel(parent, switchOffTexts)) return n
            }
            runCatching {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return null
    }

    /** Bounded (25-node) search of one row subtree for a switch-off label. */
    private fun rowContainsLabel(
        row: AccessibilityNodeInfo,
        switchOffTexts: List<String>,
    ): Boolean {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        runCatching { queue.add(row) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 25) {
            val n = queue.removeFirst()
            visited += 1
            val txt = runCatching {
                n.text?.toString() ?: n.contentDescription?.toString()
            }.getOrNull()
            if (txt != null && AutoGrantPolicy.matchesSwitchOff(txt, switchOffTexts)) return true
            runCatching {
                for (i in 0 until n.childCount) {
                    n.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return false
    }

    /** Click [node] — or its nearest clickable ancestor (up to 5 hops).
     *  performAction(CLICK) fails on non-clickable nodes, which is exactly
     *  the signal to climb one level toward the clickable container.
     *  v1.22.33: when even that is refused (some EMUI dialog buttons
     *  accept NO performAction at all), fall back to an injected TAP at
     *  the matched node's screen center. Never blind: only called with
     *  nodes the bot already verified by view id / exact label / row
     *  identity / unchecked-switch state. */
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
        return gestureTapCenter(node)
    }

    /** v1.22.33: dispatchGesture tap on the node's center — the physical
     *  finger equivalent. Uses the canPerformGestures capability the kid
     *  service config has carried since v1.22.0. Returns true when the
     *  gesture was DISPATCHED (the verify poll judges whether it landed). */
    private fun gestureTapCenter(node: AccessibilityNodeInfo): Boolean {
        val svc = service ?: return false
        val rect = Rect()
        runCatching { node.getBoundsInScreen(rect) }.getOrNull() ?: return false
        if (rect.isEmpty) return false
        return runCatching {
            val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
            val stroke = GestureDescription.StrokeDescription(path, 0, 48)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            svc.dispatchGesture(gesture, null, null)
        }.getOrDefault(false)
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
