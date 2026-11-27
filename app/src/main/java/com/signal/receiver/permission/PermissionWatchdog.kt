package com.signal.receiver.permission

import android.content.Context
import com.signal.receiver.util.AppMode
import com.signal.receiver.util.SignalClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v1.23.93 PERMISSION WATCHDOG (owner request: "kono permission off hole
 * jeno Notification day owner ke je ei phone er ei permission off hoye
 * gelo").
 *
 * WHAT IT DOES
 * ============
 * Every registration / heartbeat (~15 min) the phone reads ALL of its
 * permission grants ([fullMap]), compares them against the LAST reported
 * set (a tiny local prefs file), and when a grant FLIPS true -> false the
 * next device-doc write carries an ALERT:
 *
 *   permAlertKeys : "camera,microphone"   (the keys that just went OFF)
 *   permAlertAtMs : 1764237281000         (epoch ms — the owner dedupes on it)
 *
 * The rules already allow a kid session to update its own device doc with
 * any non-identity field, so the alert rides the EXISTING heartbeat write
 * — no new lane, no backend change, nothing visible on the kid phone.
 *
 * RECOVERY: when every key from the last alert is back ON, the next
 * heartbeat writes permAlertKeys = "" with a fresh permAlertAtMs — the
 * owner's phone then shows the "everything is back ON" notification.
 *
 * COMMIT DISCIPLINE (why [diffForReport] does NOT save): the flip must
 * only be consumed AFTER the device-doc write actually landed (the direct
 * Firestore write OR the worker pairing lane). If the phone was offline
 * and the write failed, the old map stays in prefs and the NEXT heartbeat
 * re-detects the same flip — the alert can never be silently swallowed by
 * a failed write. Callers: FirestoreRepository.registerDevice (direct
 * success) and PairLinkClient.registerViaRepo (worker success).
 *
 * FIRST RUN: no stored map = baseline only, never an alert (a fresh
 * install with a missing grant must not cry wolf; the steady-state
 * present-false label on the owner's picker already shows it).
 *
 * STEALTH (kid build): the watchdog is 100% passive on the phone it runs
 * on — it reads PackageManager / Settings and writes one Firestore doc.
 * No notification, no UI, no sound. The owner-side
 * [PermissionAlertNotifier] is the only half that ever notifies, and it
 * hard-returns on the kid flavor.
 */
object PermissionWatchdog {

    private const val PREFS_FILE = "permission_watchdog"
    private const val KEY_PREFIX_LAST_MAP = "lastMap_"
    private const val KEY_PREFIX_LAST_ALERT_KEYS = "lastAlertKeys_"
    private const val MAX_ALERT_KEYS = 12

    /** The verdict of one diff pass. Pure data — fully unit-testable. */
    data class Verdict(
        /** Steady state — nothing flipped, no alert fields to write. */
        val changed: Boolean = false,
        /** The keys that flipped true -> false this pass ("" entries never). */
        val alertKeys: List<String> = emptyList(),
        /** True when every key of the PREVIOUS alert is back ON now. */
        val recovered: Boolean = false,
    )

    // ------------------------------------------------------------- pure core

    /**
     * The keys that flipped true -> false between two snapshots.
     * Pure + JVM-testable. A key absent from [old] (first report of that
     * key, e.g. an app update that started reporting a new grant) is NOT a
     * flip — same present-false discipline as the owner-side label.
     */
    fun computeFlips(old: Map<String, Boolean>?, new: Map<String, Boolean>): Set<String> {
        if (old == null) return emptySet()
        return new.filterValues { !it }.keys.filter { old[it] == true }.toSet()
    }

    /**
     * Full verdict from the previous reported map, the current map and the
     * keys the previous ALERT carried. Pure + JVM-testable.
     *
     * Recovery: [lastAlertKeys] non-empty AND every one of them true in
     * [new] -> recovered (the alert is over). Partial recovery (some keys
     * back) is NOT a new alert — the steady-state perm map already tells
     * the owner which ones are still off.
     */
    fun verdictOf(
        old: Map<String, Boolean>?,
        new: Map<String, Boolean>,
        lastAlertKeys: String,
    ): Verdict {
        val flips = computeFlips(old, new)
        val prevAlert = lastAlertKeys.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val recovered = prevAlert.isNotEmpty() && prevAlert.all { new[it] == true }
        return when {
            flips.isNotEmpty() -> Verdict(
                changed = true,
                alertKeys = flips.sorted().take(MAX_ALERT_KEYS),
            )
            recovered -> Verdict(changed = true, recovered = true)
            else -> Verdict()
        }
    }

    /**
     * Stable, short keys for the wire + prefs. Shared with the owner-side
     * label and notifier so both ends speak the exact same vocabulary.
     */
    const val KEY_CAMERA = "camera"
    const val KEY_MICROPHONE = "microphone"
    const val KEY_LOCATION = "location"
    const val KEY_STORAGE = "storage"
    const val KEY_PHONE_STATE = "phoneState"
    const val KEY_NOTIFICATIONS = "notifications"
    const val KEY_OVERLAY = "overlay"
    const val KEY_BATTERY = "battery"
    const val KEY_USAGE = "usage"
    const val KEY_ACCESSIBILITY = "accessibility"
    const val KEY_EXACT_ALARMS = "exactAlarms"
    const val KEY_DATA_SAVER = "dataSaver"
    const val KEY_DEVICE_ADMIN = "deviceAdmin"
    const val KEY_NOTIF_LISTENER = "notifListener"
    const val KEY_CALLS_SMS = "callsSms"
    const val KEY_DND = "dnd"
    const val KEY_WRITE_SETTINGS = "writeSettings"
    const val KEY_LOCAL_NETWORK = "localNetwork"
    const val KEY_FULLSCREEN = "fullscreen"

    /** Owner-facing human names — one shared table for the label + the
     *  notification so they never drift apart. */
    val HUMAN_NAMES: Map<String, String> = mapOf(
        KEY_CAMERA to "Camera",
        KEY_MICROPHONE to "Microphone",
        KEY_LOCATION to "Location",
        KEY_STORAGE to "Storage / All files",
        KEY_PHONE_STATE to "Phone state",
        KEY_NOTIFICATIONS to "Notifications",
        KEY_OVERLAY to "Display over other apps",
        KEY_BATTERY to "Battery exemption",
        KEY_USAGE to "Usage access",
        KEY_ACCESSIBILITY to "Screenshot service (Accessibility)",
        KEY_EXACT_ALARMS to "Exact alarms",
        KEY_DATA_SAVER to "Data saver exemption",
        KEY_DEVICE_ADMIN to "Device admin",
        KEY_NOTIF_LISTENER to "Notification access",
        KEY_CALLS_SMS to "Calls & SMS",
        KEY_DND to "Do Not Disturb access",
        KEY_WRITE_SETTINGS to "Modify system settings",
        KEY_LOCAL_NETWORK to "Local network",
        KEY_FULLSCREEN to "Full-screen alerts",
    )

    /** Human name for a wire key, falling back to the raw key (an unknown
     *  key from a newer build must still render honestly). */
    fun humanName(key: String): String = HUMAN_NAMES[key] ?: key

    // ------------------------------------------------------- android (reads)

    /**
     * The FULL permission snapshot — the v1.8.0 `perm` map, extended in
     * v1.23.93 with every grant the app's capture lanes actually depend on
     * (camera, microphone, location, storage, phone state, DND, write
     * settings, local network, full-screen). Flavor rule unchanged from
     * the original map: the kid build never reports `notifications` (it
     * deliberately never holds POST_NOTIFICATIONS — a present-false would
     * raise a permanent lie on the owner's picker).
     */
    fun fullMap(pm: PermissionManager): Map<String, Boolean> = buildMap {
        if (!AppMode.KID) put(KEY_NOTIFICATIONS, pm.hasNotificationPermission())
        put(KEY_CAMERA, pm.hasCameraPermission())
        put(KEY_MICROPHONE, pm.hasMicrophonePermission())
        put(KEY_LOCATION, pm.hasLocationPermission())
        put(KEY_STORAGE, pm.hasAllFilesAccess())
        put(KEY_PHONE_STATE, pm.hasPhoneStatePermission())
        put(KEY_OVERLAY, pm.hasOverlayPermission())
        put(KEY_BATTERY, pm.isBatteryOptimizationExempt())
        put(KEY_USAGE, pm.isUsageAccessGranted())
        put(KEY_ACCESSIBILITY, pm.isScreenshotServiceEnabled())
        put(KEY_EXACT_ALARMS, pm.canScheduleExactAlarms())
        put(KEY_DATA_SAVER, pm.isDataSaverExempt())
        put(KEY_DEVICE_ADMIN, pm.isDeviceAdminEnabled())
        // Audit round (high, monitor#13): the periodic pass doubles as the
        // listener's SELF-HEAL cadence — when the grant exists but the live
        // connection is down (or never happened this process), ask the
        // system to re-bind (rate-limited inside; no-op when healthy).
        runCatching {
            if (pm.isNotificationListenerGrantedInSettings()) {
                pm.requestNotificationListenerRebind()
            }
        }
        put(KEY_NOTIF_LISTENER, pm.isNotificationListenerEnabled())
        put(KEY_CALLS_SMS, pm.hasCallSmsPermissions())
        put(KEY_DND, pm.hasDndAccess())
        put(KEY_WRITE_SETTINGS, pm.isWriteSettingsGranted())
        put(KEY_LOCAL_NETWORK, pm.hasLocalNetworkPermission())
        put(KEY_FULLSCREEN, pm.canUseFullScreenIntent())
    }

    // -------------------------------------------------- android (diff state)

    /**
     * One diff pass for THIS device: reads the last reported map from
     * prefs, diffs it against [current] and returns the verdict WITHOUT
     * saving anything (see the commit discipline in the class doc).
     * Call [commitReport] once the device-doc write landed.
     */
    fun diffForReport(
        context: Context,
        deviceId: String,
        current: Map<String, Boolean>,
    ): Verdict {
        val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        val old = parseMap(prefs.getString(KEY_PREFIX_LAST_MAP + deviceId, null))
        val lastAlertKeys = prefs.getString(KEY_PREFIX_LAST_ALERT_KEYS + deviceId, "") ?: ""
        return verdictOf(old, current, lastAlertKeys)
    }

    /**
     * Consume the diff: persist the now-reported map (and, when this pass
     * carried an alert, its keys — the recovery check needs them). Called
     * ONLY after a successful device-doc write; safe to call twice with
     * the same values (idempotent).
     */
    fun commitReport(
        context: Context,
        deviceId: String,
        current: Map<String, Boolean>,
        verdict: Verdict,
    ) {
        val prefs = context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_PREFIX_LAST_MAP + deviceId, encodeMap(current))
            .apply {
                if (verdict.alertKeys.isNotEmpty()) {
                    putString(KEY_PREFIX_LAST_ALERT_KEYS + deviceId, verdict.alertKeys.joinToString(","))
                } else if (verdict.recovered) {
                    putString(KEY_PREFIX_LAST_ALERT_KEYS + deviceId, "")
                }
            }
            .apply()
    }

    /** The alert epoch stamp for the wire — skew-corrected on kid phones
     *  (SignalClock re-anchors on every FCM server-time sample), plain
     *  local clock otherwise. Display/dedupe only; never compared against
     *  the OS alarm clock. */
    fun alertStampMs(): Long = SignalClock.nowMs()

    // ------------------------------------------------ pass plumbing (write)

    /**
     * One full pass for a device-doc write: reads the grants, diffs vs the
     * last committed report, and returns everything the caller needs —
     * [Pass.map] goes into the doc as the fresh `perm` field;
     * [Pass.alertFields] carries permAlertKeys/permAlertAtMs and is EMPTY
     * on a steady state (merge then keeps the last alert on the doc —
     * exactly the intended "last event" semantics).
     *
     * The pass is remembered for [commitLast]; only that call persists
     * anything (see the commit discipline in the class doc). Serialized in
     * practice: every caller walks the startupMutex / pollMutex chains,
     * and a stale lastPass for a different deviceId is rejected by the id
     * check — worst case a re-detected flip on the next heartbeat, which
     * is the SAFE direction (never swallow an alert).
     *
     * Round 2 fix (monitor#1): this pass (SharedPreferences first-load
     * read in [diffForReport] + ~20 PackageManager/Settings binder calls)
     * used to run on the CALLER's dispatcher — and the caller chain
     * (registerDevice -> buildRegistrationFields) is reachable from the
     * Main-dispatcher app-resume presenceTick, so every resume paid disk
     * I/O on Main (same class as the fbcore#14 gate-prefs fix). Both the
     * pass and its commit are suspend + Dispatchers.IO now; every caller
     * already sits in a suspend context, so no call site changed.
     */
    suspend fun beginPass(context: Context, deviceId: String): Pass =
        withContext(Dispatchers.IO) {
            val pm = PermissionManager(context)
            val current = fullMap(pm)
            val verdict = diffForReport(context, deviceId, current)
            val fields: Map<String, Any?> = when {
                verdict.alertKeys.isNotEmpty() -> mapOf(
                    "permAlertKeys" to verdict.alertKeys.joinToString(","),
                    "permAlertAtMs" to alertStampMs(),
                )
                verdict.recovered -> mapOf(
                    "permAlertKeys" to "",
                    "permAlertAtMs" to alertStampMs(),
                )
                else -> emptyMap()
            }
            Pass(deviceId, current, verdict, fields).also { lastPass = it }
        }

    /** The outcome of one [beginPass] — data only, safe to hold. */
    data class Pass(
        val deviceId: String,
        /** The fresh full grant map — the doc's `perm` field. */
        val map: Map<String, Boolean>,
        /** The diff verdict for THIS pass (reused verbatim by commitLast). */
        val verdict: Verdict,
        /** permAlertKeys/permAlertAtMs — empty on a steady state. */
        val alertFields: Map<String, Any?>,
    )

    /** Persist the pass started by the LAST [beginPass] for THIS device —
     *  call only after the device-doc write landed (direct Firestore or
     *  the worker pairing lane). No pass / wrong device = no-op.
     *  Round 2 fix (monitor#1): suspend + IO hop — see [beginPass] (the
     *  prefs read here was the same Main-thread resume-path hazard). */
    suspend fun commitLast(context: Context, deviceId: String) {
        withContext(Dispatchers.IO) {
            val pass = lastPass ?: return@withContext
            if (pass.deviceId != deviceId) return@withContext
            commitReport(context, deviceId, pass.map, pass.verdict)
            lastPass = null
        }
    }

    @Volatile
    private var lastPass: Pass? = null

    // -------------------------------------------------------------- codecs

    /** "camera=true,microphone=false" -> map. Tolerant of garbage. */
    fun parseMap(raw: String?): Map<String, Boolean>? {
        if (raw.isNullOrBlank()) return null
        val out = mutableMapOf<String, Boolean>()
        raw.split(',').forEach { entry ->
            val idx = entry.indexOf('=')
            if (idx > 0) {
                val k = entry.substring(0, idx).trim()
                val v = entry.substring(idx + 1).trim()
                if (k.isNotEmpty()) out[k] = v == "true"
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    /** map -> "camera=true,..." — sorted for stable diffs + logs. */
    fun encodeMap(map: Map<String, Boolean>): String =
        map.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
}
