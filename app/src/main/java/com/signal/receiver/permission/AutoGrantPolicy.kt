package com.signal.receiver.permission

/**
 * v1.23.30 AUTO-GRANT POLICY — pure Kotlin, no Android imports (JVM-testable).
 *
 * RESURRECTED from v1.22.32/33/35 (removed in v1.23.0 by the owner's then
 * request, brought BACK by the v1.23.30 owner mandate: "joto permission lage
 * shob neuya jabe… kintu external kisu sara… shudhu phone theke" — every
 * permission must be taken from the phone alone, however long it takes).
 * Same hardened shape as v1.22.35, plus the EMUI "Manage automatically"
 * master-switch support the App Launch walk needs.
 *
 * Text + package rules for the kid-build auto-grant bot ([AutoGrantBot]):
 * once the parent turns the accessibility service ON (the ONE manual seed),
 * the bot presses "Allow"/"Activate" on the system permission dialogs and
 * flips the special-access toggles in Settings by itself, so the whole
 * permission chain completes without a human tapping each prompt.
 *
 * SAFETY RULES baked into this policy:
 *  - Exact-text matching only ("Allow" must NEVER match "Don't allow" —
 *    substring matching is how auto-clickers press the wrong button).
 *  - A deny-list guard rejects known negative labels even if an allow list
 *    is misconfigured.
 *  - The poll path only ever presses button-CLASS widgets
 *    ([isButtonClassName]): Settings lists show "Allow" as a plain
 *    TextView STATUS text, and state widgets (Switch/CheckBox) must never
 *    be toggled blindly (v1.22.31 field report: the bot opened "Albums"
 *    from the overlay list this way).
 *  - View-ID matching ([ALLOW_VIEW_IDS]) is tried BEFORE text matching —
 *    the AOSP dialog button ids are locale-independent and survive every
 *    ROM skin. The ONE-TIME button id is deliberately absent: a one-time
 *    grant expires and the chain would re-ask.
 *  - [switchOffTexts] (v1.23.30) is the ONE sanctioned "turn a checked
 *    switch OFF" case: the EMUI App Launch master "Manage automatically"
 *    must go off before the three keep-alive toggles exist. It is matched
 *    against the switch's own row only, on pages the walk already proved
 *    are ours — never anywhere else.
 *  - Every grant task is scoped: it only ever clicks while ARMED by the
 *    permission chain for ONE step, times out on its own, and never
 *    clicks inside our own app's UI.
 *
 * What can NEVER be auto-granted (documented limits, see worklog):
 *  - The accessibility service itself (chicken-and-egg: the bot IS the
 *    service — it cannot click its own toggle before it exists).
 *  - Android 14+ per-session screen-capture consent (system hard rule).
 *  - "Restricted settings" unblocking on Android 13+ for sideloaded apps
 *    (a one-time manual tap when the ROM shows it — the ⋮ menu wants the
 *    holder's PIN).
 */
object AutoGrantPolicy {

    /** How the bot should interact with the ask the chain just fired. */
    enum class GrantMode {
        /** A system dialog: click the allow-text button. Nothing else. */
        DIALOG,

        /** A system Settings page: find our row (if any), flip the
         *  unchecked toggle, click confirm dialogs, press BACK on done. */
        SETTINGS_WALK,
    }

    /**
     * One armed task. Built by the permission chain right before it fires
     * the step's ask; consumed by [AutoGrantBot].
     *
     * @param key            the chain step key ("camera_microphone", …)
     * @param mode           dialog click vs settings walk
     * @param allowTexts     button labels we may click, MOST SPECIFIC FIRST
     *                       ("Allow all the time" before "Allow")
     * @param rowLabels      labels identifying our app/service row inside a
     *                       Settings list page (app label, listener label…)
     * @param hopTexts       optional intermediate rows to click before the
     *                       toggle phase (App info → "Permissions" →
     *                       "Location"); each inner list is one hop with
     *                       language variants
     * @param switchOffTexts v1.23.30: labels of CHECKED switches the walk
     *                       may turn OFF (the EMUI "Manage automatically"
     *                       master). Empty everywhere else — the normal
     *                       walk only ever turns unchecked switches ON.
     * @param timeoutMs      hard deadline; on expiry the bot gives up,
     *                       leaves the page and reports failure (no halt)
     * @param verify         fresh synchronous truth from PermissionManager;
     *                       the moment it returns true the task is done
     * @param finishWhenSettled  for walk steps whose grant has NO readable
     *                       state (EMUI autostart switches — no API
     *                       exists). When the page identifies as ours and
     *                       no unchecked switch is left, finish
     *                       successfully after a settle beat instead of
     *                       sitting until the watchdog.
     */
    data class GrantTaskSpec(
        val key: String,
        val mode: GrantMode,
        val allowTexts: List<String>,
        val rowLabels: List<String> = emptyList(),
        val hopTexts: List<List<String>> = emptyList(),
        val switchOffTexts: List<String> = emptyList(),
        val timeoutMs: Long = 14_000L,
        val verify: (() -> Boolean)? = null,
        val finishWhenSettled: Boolean = false,
    )

    // ------------------------------------------------------------------
    // Allow-text sets (English + the Bengali system locale the phones use).
    // ORDER MATTERS: most specific first, generic "Allow" last.
    // ------------------------------------------------------------------

    /** Runtime permission dialogs (location / camera / mic / SMS / calls),
     *  incl. the background-location dialog's "Allow all the time". */
    val RUNTIME_DIALOG_ALLOW: List<String> = listOf(
        "Allow all the time",
        "While using the app",
        "Allow only while using the app",
        "Allow",
        "Just once",
        "Only this time",
        "সবসময় অনুমতি দিন",
        "যখনই অ্যাপ ব্যবহার করব",
        "অনুমতি দিন",
        "শুধু এইবার",
    )

    /** Device-admin activation + battery-optimization exemption dialogs. */
    val ACTIVATE_ALLOW: List<String> = listOf(
        "Activate this device admin",
        "Activate",
        "সক্রিয় করুন",
    )

    /** Generic confirm popups (notification-access confirm, EMUI confirms). */
    val CONFIRM_ALLOW: List<String> = listOf(
        "Allow",
        "Turn on",
        "OK",
        "অনুমতি দিন",
        "চালু করুন",
        "ঠিক আছে",
    )

    /** Combined set for steps where either a dialog OR a confirm can appear. */
    val DIALOG_AND_CONFIRM_ALLOW: List<String> =
        (RUNTIME_DIALOG_ALLOW + ACTIVATE_ALLOW + CONFIRM_ALLOW).distinct()

    // ------------------------------------------------------------------
    // View-ID matching (v1.22.33) — locale-independent, tried FIRST.
    // Format of a node's viewIdResourceName: "<pkg>:id/<name>" — we match
    // the segment after the last '/'.
    // ------------------------------------------------------------------

    /** Known allow-button view ids from the AOSP-derived permission
     *  dialogs (com.android.permissioncontroller on Android 10+,
     *  com.android.packageinstaller on 8/9). The ids survive ROM skins —
     *  EMUI 10 keeps them. `permission_allow_one_time_button` is
     *  deliberately absent: a one-time grant expires and the chain would
     *  re-ask on every launch. */
    val ALLOW_VIEW_IDS: Set<String> = setOf(
        "permission_allow_button",                 // "Allow" / "Allow while in use"
        "permission_allow_foreground_only_button", // "While using the app"
        "permission_allow_all_button",             // "Allow all the time"
        "allow_button",                            // packageinstaller (8/9)
    )

    /** True when [id] is a full viewIdResourceName whose name part is a
     *  known allow-button id. */
    fun isAllowViewId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        return ALLOW_VIEW_IDS.contains(id.substringAfterLast('/'))
    }

    // ------------------------------------------------------------------
    // Deny guard — labels we must NEVER press, whatever the allow list says.
    // Note the curly-apostrophe variant "Don’t allow" some ROMs render.
    // ------------------------------------------------------------------

    val DENY_TEXTS: Set<String> = setOf(
        "Don't allow", "Don’t allow", "Dont allow", "Do not allow",
        "Deny", "Reject", "Cancel", "Not now", "No thanks",
        "অনুমতি দেব না", "প্রত্যাখ্যান করুন", "প্রত্যাখ্যান", "বাতিল", "এখন নয়",
    )

    // ------------------------------------------------------------------
    // v1.23.30 EMUI MASTER-SWITCH LABELS — the one sanctioned OFF-flip.
    // On EMUI 10 App Launch, a per-app page shows a checked "Manage
    // automatically" master; turning it OFF reveals/enables the three
    // keep-alive toggles (Auto-launch / Secondary launch / Run in
    // background) the 99%-reachability fix needs. Matched ONLY inside the
    // walk's verified-ours phase — see [GrantTaskSpec.switchOffTexts].
    // ------------------------------------------------------------------

    val EMUI_MANAGE_AUTO_OFF_TEXTS: List<String> = listOf(
        "Manage automatically",
        "Automatic management",
        "Auto manage",
        "স্বয়ংক্রিয়ভাবে পরিচালনা",
        "স্বয়ংক্রিয় ব্যবস্থাপনা",
    )

    // ------------------------------------------------------------------
    // Package classification (substring, case-insensitive).
    // ------------------------------------------------------------------

    /** Packages that raise permission/confirmation DIALOGS (or full-screen
     *  dialog-equivalents) on the ROMs this app runs on. */
    val DIALOG_PACKAGES: List<String> = listOf(
        "permissioncontroller", // AOSP + GMS runtime dialogs (Android 10+)
        "packageinstaller",     // Android 8/9 runtime dialogs
        "permissionmanager",    // vivo custom permission UI
        "systemmanager",        // Huawei / Honor system manager
        "securitycenter",       // MIUI security center
        "lool",                 // Samsung Device care
        "abe",                  // vivo battery manager
        "iqoo.secure",          // iQOO
    )

    /** Everything the bot may consider a "system UI it can act on". */
    val SETTINGS_PACKAGES: List<String> = DIALOG_PACKAGES + listOf(
        "settings",             // AOSP Settings + most ROM forks
        "safecenter",           // Oppo ColorOS
    )

    // ------------------------------------------------------------------
    // Matching — exact only, deny-guarded.
    // ------------------------------------------------------------------

    fun normalize(candidate: String?): String = candidate?.trim() ?: ""

    fun isDenyText(candidate: String?): Boolean {
        val c = normalize(candidate)
        if (c.isEmpty()) return false
        return DENY_TEXTS.any { it.equals(c, ignoreCase = true) }
    }

    /** True when [candidate] is EXACTLY one of [allowTexts] (trimmed,
     *  case-insensitive) and is not a deny label. "Allow" will therefore
     *  never match "Don't allow". */
    fun matchesAllow(candidate: String?, allowTexts: List<String>): Boolean {
        val c = normalize(candidate)
        if (c.isEmpty()) return false
        if (isDenyText(c)) return false
        return allowTexts.any { it.equals(c, ignoreCase = true) }
    }

    /** The allow text (if any) this candidate equals — lets callers keep
     *  the preference order and log what matched. */
    fun matchedAllowText(candidate: String?, allowTexts: List<String>): String? {
        val c = normalize(candidate)
        if (c.isEmpty() || isDenyText(c)) return null
        return allowTexts.firstOrNull { it.equals(c, ignoreCase = true) }
    }

    /** v1.23.30: contains-match against the switch-off labels — the EMUI
     *  master row may render trailing status text on the same node. Used
     *  ONLY for [GrantTaskSpec.switchOffTexts] inside a verified-ours
     *  walk; deny-guarded like every other label test (an "Allow…"
     *  switch-off label could never be sane, but the guard is free). */
    fun matchesSwitchOff(candidate: String?, switchOffTexts: List<String>): Boolean {
        val c = normalize(candidate)
        if (c.isEmpty()) return false
        if (isDenyText(c)) return false
        return switchOffTexts.any { c.contains(it, ignoreCase = true) }
    }

    fun isDialogPackage(pkg: String?): Boolean =
        pkg != null && DIALOG_PACKAGES.any { pkg.contains(it, ignoreCase = true) }

    fun isSettingsPackage(pkg: String?): Boolean =
        pkg != null && (isDialogPackage(pkg) ||
            SETTINGS_PACKAGES.any { pkg.contains(it, ignoreCase = true) })

    /** True for click-style widget class names — anything with "Button"
     *  in it (Button, ImageButton, RadioButton…) EXCEPT the state widgets
     *  that merely carry "Button" in their class name (ToggleButton,
     *  CompoundButton): clicking those TOGGLES them, and a foreign
     *  already-ON switch labeled "Allow" must never be flipped off. Also
     *  false for Switch / CheckBox (no "Button" substring) and for the
     *  TextView status texts Settings lists show next to app names
     *  ("Albums — Allow", the v1.22.31 field bug). */
    fun isButtonClassName(cls: String?): Boolean {
        if (cls.isNullOrBlank()) return false
        if (!cls.contains("Button")) return false
        if (cls.contains("ToggleButton") || cls.contains("CompoundButton")) return false
        return true
    }

    // ------------------------------------------------------------------
    // Built-in hop scripts (language variants per hop).
    // ------------------------------------------------------------------

    /** App-info → Permissions → Location → "Allow all the time", for the
     *  background-location Settings fallback on ROMs whose runtime dialog
     *  redirects instead. The third hop selects the always-allow OPTION ROW
     *  (radio list) — a row click, never a blind state-widget toggle. */
    val LOCATION_HOPS: List<List<String>> = listOf(
        listOf("Permissions", "অনুমতি"),
        listOf("Location", "লোকেশন", "অবস্থান"),
        listOf(
            "Allow all the time", "All the time", "Always allow", "Always",
            "সবসময় অনুমতি দিন", "সর্বদা অনুমতি দিন", "সর্বদা",
        ),
    )
}
