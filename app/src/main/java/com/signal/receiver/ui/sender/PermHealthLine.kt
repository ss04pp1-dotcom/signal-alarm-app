package com.signal.receiver.ui.sender

/**
 * =============================================================================
 * v1.25.06 (round-10, the "manage device eigula govir vabe dekho" round):
 * the ROLE-AWARE permission-health line.
 * =============================================================================
 *
 * FIELD FACTS (owner 2026-12-04 07:24, Screenshot_20261204_072452):
 * the Manage Devices list showed the owner's OWN phone ("I2302 — This
 * phone, the one in your hand") with a giant RED "⚠ Needs on that phone:"
 * line listing ~13 capture permissions (camera, microphone, location,
 * accessibility, usage, storage, phone state, DND, modify system settings,
 * local network…). But that phone is the CONTROLLER in the owner's hand —
 * its kid-role capture permissions are OFF BY DESIGN (nobody runs the
 * kid-side permission setup on their own controller), so the line shouted
 * a scary, unactionable "problem" at the owner EVERY time they opened the
 * list, hiding the real signal (a protected phone with a genuinely
 * revoked grant).
 *
 * THE FIX — the line is now ROLE-AWARE, decided HERE (pure JVM, the
 * RtDcOpenDecision / RtVideoLine idiom, so the rule is unit-testable):
 *
 *  - appType "kid" (a protected / sold phone) — UNCHANGED: every
 *    capture-lane key, exactly the v1.8.0-…-v1.23.93 list. A flipped-off
 *    grant on a PROTECTED phone is exactly what the owner must see in red.
 *
 *  - appType "full" (an owner-flavor phone — including "the phone in your
 *    hand") — only the keys the OWNER role genuinely depends on:
 *      • notifications — the permission-flip ALERTS and alarm
 *        notifications must actually surface on this phone;
 *      • exactAlarms — the ~15-min presence heartbeat alarm this flavor
 *        arms on itself (HeartbeatAlarmReceiver).
 *    The capture-lane keys are deliberately NOT flagged on full phones:
 *    they are the KID role's needs; an owner phone that never granted
 *    them is exactly the designed state, not a problem.
 *
 *  - appType null/blank (a phone on an old build that never stamped
 *    appType) — treated as "kid" (the conservative full list): a missing
 *    appType must never HIDE a real warning, exactly the v1.23.33
 *    present-false-only doctrine in the other direction.
 *
 * The wire `perm` map itself is UNCHANGED (every flavor keeps reporting
 * every key it can read — a full phone used as a protected target still
 * publishes its grants, and PermissionWatchdog's flip alerts still work);
 * only the DISPLAY line becomes role-aware.
 *
 * SELF-CONTAINED WIRE KEYS: the key strings and human names below are
 * the device doc's `perm` wire contract, pinned here as literals and
 * PINNED BY TEST (PermHealthLineTest renders every one), exactly the way
 * the pre-round label inlined them. They must match
 * PermissionWatchdog.KEY_* / HUMAN_NAMES — kept literal so this object
 * stays pure JVM (no PermissionWatchdog compile chain: PermissionManager
 * drags androidx, which the JVM sandbox classpath does not carry).
 * =============================================================================
 */
object PermHealthLine {

    /** The wire key set + human names, pinned (see class header). */
    private val WIRE_KEYS: List<Pair<String, String>> = listOf(
        "camera" to "Camera",
        "microphone" to "Microphone",
        "location" to "Location",
        "storage" to "Storage / All files",
        "phoneState" to "Phone state",
        "dnd" to "Do Not Disturb access",
        "writeSettings" to "Modify system settings",
        "localNetwork" to "Local network",
        "fullscreen" to "Full-screen alerts",
    )

    private fun humanName(key: String): String =
        WIRE_KEYS.firstOrNull { it.first == key }?.second ?: key

    /**
     * The keys the OWNER role (a "full"-flavor phone) genuinely depends
     * on. Order is display order for [missingKeys] on full phones.
     */
    private val OWNER_ROLE_KEYS = listOf(
        "notifications" to "Notifications",
        "exactAlarms" to "Exact alarms",
    )

    /** True when this row is judged by the KID-role rules (see class
     *  header: "kid" and every unknown/blank appType — the conservative
     *  full list; only an explicit "full" gets the owner-role subset). */
    private fun kidRules(appType: String?): Boolean = appType != "full"

    /**
     * The role-aware "what is off" list for one device row. ABSENT keys
     * are never flagged (the v1.23.33 present-false-only doctrine — an
     * old build that simply does not report a key is not "revoked").
     */
    fun missingKeys(perm: Map<String, Boolean>?, appType: String?): List<String> {
        if (perm == null) return emptyList()
        if (kidRules(appType)) return missingKidKeys(perm, appType)
        return OWNER_ROLE_KEYS.filter { perm[it.first] == false }
            .map { it.second }
    }

    private fun missingKidKeys(p: Map<String, Boolean>, appType: String?): List<String> = buildList {
        if (p["notifications"] == false) add("Notifications")
        if (p["overlay"] == false) add("Display-over-apps")
        if (p["battery"] == false) add("Battery exemption")
        if (p["accessibility"] == false) add("Accessibility")
        if (p["usage"] == false) add("Usage access")
        if (p["exactAlarms"] == false) add("Exact alarms")
        for ((k, name) in WIRE_KEYS) {
            if (p[k] == false) add(name)
        }
        if (p["dataSaver"] == false) add("Data saver on")
        // The three kid-only keys keep their v1.19.0 gate — only an
        // explicit "kid" row ever flagged them (a blank-appType phone
        // from an old build reported no such keys anyway, but the gate
        // is preserved exactly as the v1.23.33 re-audit left it).
        if (p["deviceAdmin"] == false && appType == "kid") add("Device admin")
        if (p["notifListener"] == false && appType == "kid") add("Notification access")
        if (p["callsSms"] == false && appType == "kid") add("Calls & SMS")
    }
}
