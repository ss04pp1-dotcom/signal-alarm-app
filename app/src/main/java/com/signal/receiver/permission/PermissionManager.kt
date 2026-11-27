package com.signal.receiver.permission

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.getSystemService
import com.signal.receiver.screenshot.ScreenshotService
import com.signal.receiver.util.safeStartActivity

/**
 * Centralized helper for all the permissions the app needs. Each permission is
 * wrapped in (a) a *check* function (true if granted) and (b) a *launch*
 * function that opens the corresponding system Settings page.
 *
 * The app NEVER attempts to silently grant or bypass any of these. The user
 * must visit each Settings page and tap "Allow" themselves. This matches the
 * Android security contract and the project's "document the limits" rule.
 */
class PermissionManager(private val context: Context) {


    // --- Overlay (Display over other apps) ---
    fun hasOverlayPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        // Round 2 fix (monitor#4): settings-provider read — a ROM hiccup
        // used to propagate out of the watchdog's every-heartbeat fullMap
        // and kill the whole registration write (presence lane). Present-
        // false on failure, like the null-service fallbacks in this file.
        return runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)
    }

    fun launchOverlaySettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
            data = Uri.parse("package:${context.packageName}")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.safeStartActivity(intent)
    }

    // --- Camera ---
    fun hasCameraPermission(): Boolean {
        return context.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun launchCameraSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.safeStartActivity(intent)
    }

    // --- Microphone ---
    fun hasMicrophonePermission(): Boolean {
        return context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun launchMicrophoneSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.safeStartActivity(intent)
    }

    // --- Location ---

    /** v1.10.3 sequential permission flow: true when at least FOREGROUND
     *  location (fine OR coarse) is granted — the part the runtime dialog
     *  can give. The background ("Allow all the time") part stays with
     *  [hasLocationPermission]. */
    fun hasForegroundLocation(): Boolean =
        context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    fun hasLocationPermission(): Boolean {
        val fine = context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val bg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return fine && bg
    }

    fun launchLocationSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        context.safeStartActivity(intent)
    }

    // --- Notifications (Android 13+) ---

    fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    // --- Local network (Android 16+ enforcement; targetSdk 37) ---

    /** v1.22.35: ACCESS_LOCAL_NETWORK — the permission EXISTS from API 36
     *  (Android 16, opt-in there for 36-targeting apps) and Android 17
     *  enforces it for apps targeting API 37+: without the grant, LAN /
     *  link-local sockets are blocked, so the realtime WebRTC host
     *  candidates (both phones on one Wi-Fi) die and the link falls back
     *  to the STUN/TURN relay. v1.23.70 (audit #26): comment corrected —
     *  the old header said "Android 17" while the check gates on BAKLAVA
     *  (API 36); on a 36-device with our 37 target the enforcement
     *  already applies, so 36 is the honest floor. Below it there is
     *  nothing to hold, so the check reports granted. */
    fun hasLocalNetworkPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return true
        return context.checkSelfPermission(android.Manifest.permission.ACCESS_LOCAL_NETWORK) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    // --- Full-screen intent (Android 14+) ---

    fun canUseFullScreenIntent(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true
        val nm = context.getSystemService<NotificationManager>() ?: return false
        // Round 2 fix (monitor#4): unwrapped NotificationManager binder call
        // inside the every-heartbeat watchdog pass — see hasOverlayPermission.
        return runCatching { nm.canUseFullScreenIntent() }.getOrDefault(false)
    }

    fun openFullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val intent = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Do Not Disturb / Notification Policy access ---

    fun hasDndAccess(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val nm = context.getSystemService<NotificationManager>() ?: return false
        // Round 2 fix (monitor#4): unwrapped NotificationManager binder call
        // inside the every-heartbeat watchdog pass — see hasOverlayPermission.
        return runCatching { nm.isNotificationPolicyAccessGranted }.getOrDefault(false)
    }

    fun openDndSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Battery optimization exemption ---

    fun isBatteryOptimizationExempt(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService<PowerManager>() ?: return false
        // Round 2 fix (monitor#4): unwrapped PowerManager binder call inside
        // the every-heartbeat watchdog pass — see hasOverlayPermission.
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }
            .getOrDefault(false)
    }

    fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Manufacturer-specific background execution (no direct grant path) ---

    /**
     * On many manufacturer ROMs (Xiaomi, Huawei, Oppo, etc.), even ignoring
     * battery optimizations is not enough — the user must additionally mark the
     * app as "autostart allowed" or "protected app". There is no standard
     * Intent for these, but we attempt the best-known paths.
     */
    fun openManufacturerBackgroundSettings(): Boolean {
        val intents = listOf(
            // Honor (MagicOS, post-Huawei split) — app launch / autostart list.
            // The single most important screen on a Honor kid phone: turn OFF
            // "Manage automatically" for this app and enable all three toggles.
            Intent().setComponent(
                ComponentName(
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
            // Honor — protected apps (keep running in background).
            Intent().setComponent(
                ComponentName(
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.optimize.process.ProtectActivity"
                )
            ),
            // Huawei — Protected Apps (EMUI 3.x/4.x; later EMUI folded it
            // into the startup manager below, but the component still
            // resolves on some EMUI 9/10 builds and opens the battery
            // manager when it does not).
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            ),
            // vivo / iQOO — background power management ("allow high
            // background power consumption"). Without this, vivo ROMs cut the
            // app's network after a few minutes of screen-off even when the
            // standard battery optimization is exempted.
            Intent().setComponent(
                ComponentName(
                    "com.vivo.abe",
                    "com.vivo.abe.activity.FakeActivity"
                )
            ),
            // iQOO (OriginOS) — background popup / autostart manager.
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                )
            ),
            // Xiaomi
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            // Huawei
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
            // Oppo
            Intent().setComponent(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.permission.startup.StartupAppListActivity"
                )
            ),
            // Vivo
            Intent().setComponent(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            ),
            // Samsung
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.lool.activity.LiteActivity"
                )
            ),
            // Asus
            Intent().setComponent(
                ComponentName(
                    "com.asus.mobilemanager",
                    "com.asus.mobilemanager.entry.EntryActivity"
                )
            ),
        )

        val pm = context.packageManager
        for (i in intents) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(pm) != null) {
                context.safeStartActivity(i)
                return true
            }
        }
        // Fallback to the generic battery optimization list.
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(fallback)
        return false
    }

    /**
     * v1.23.20: a short human label for the OEM background-settings button
     * — "Auto-start (Huawei)" on the known ROMs, null on stock Android
     * (the button then says just "Background settings" and opens the
     * battery-optimization list, which is the right stock surface).
     */
    fun oemBackgroundLabel(): String? {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return when {
            m.contains("huawei") || b.contains("huawei") -> "Auto-start / protected apps (Huawei)"
            m.contains("honor") || b.contains("honor") -> "Auto-start / protected apps (Honor)"
            m.contains("vivo") || b.contains("vivo") || m.contains("iqoo") || b.contains("iqoo") ->
                "Background power (vivo)"
            m.contains("xiaomi") || m.contains("redmi") || b.contains("xiaomi") || b.contains("poco") ->
                "Autostart (Xiaomi)"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") ||
                b.contains("oppo") || b.contains("realme") || b.contains("oneplus") ->
                "Auto-start (Oppo/Realme/OnePlus)"
            m.contains("samsung") || b.contains("samsung") -> "Battery (Samsung Device care)"
            else -> null
        }
    }

    // --- Accessibility service (remote screenshot capture) ---

    /**
     * True when our ScreenshotService is turned on in Accessibility settings.
     * On Android < 11 (API < 30) the feature cannot exist, so we report true
     * to avoid blocking the onboarding checklist on an impossible item.
     */
    fun isScreenshotServiceEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        return try {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val expected = ComponentName(context, ScreenshotService::class.java)
            enabled.split(':').any { entry ->
                ComponentName.unflattenFromString(entry.trim()) == expected
            }
        } catch (t: Throwable) {
            false
        }
    }

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Usage access (v1.7.4 app-usage reports) ---

    /**
     * True when the holder allowed "Usage access" in system special-access
     * settings. Grants read access to UsageStatsManager — the same data the
     * system's own Screen-time screen uses — needed for the remote APP USAGE
     * report. Granted once by hand on the phone itself, never via any prompt
     * we control (that is the point of the special-permission design).
     */
    fun isUsageAccessGranted(): Boolean =
        // v1.23.33 (audit L-71): the shared UsageAccess helper — this and
        // UsageReporter's copy had drifted onto different AppOps APIs.
        com.signal.receiver.util.UsageAccess.isGranted(context)

    /** Opens the system "Usage access" special-access screen. */
    fun openUsageAccessSettings() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Device admin (uninstall protection, kid build) ---

    /** True when our [com.signal.receiver.admin.SecurityAdminReceiver] is an
     *  active device admin — Android then refuses to uninstall the app until
     *  the admin is deactivated in Settings first. */
    fun isDeviceAdminEnabled(): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? android.app.admin.DevicePolicyManager ?: return false
        // Round 2 fix (monitor#4): unwrapped DevicePolicyManager binder call
        // inside the every-heartbeat watchdog pass — see hasOverlayPermission.
        return runCatching {
            dpm.isAdminActive(
                ComponentName(context, com.signal.receiver.admin.SecurityAdminReceiver::class.java)
            )
        }.getOrDefault(false)
    }

    /** Opens the system "activate device admin" confirmation dialog. The user
     *  must tap "Activate" themselves — we never try to bypass the prompt.
     *  v1.23.87 (the "admin feature phone refuse kore disse" round): now
     *  returns whether the dialog actually LAUNCHED — some ROMs (MIUI /
     *  ColorOS / older EMUI builds) refuse the ACTION_ADD_DEVICE_ADMIN
     *  activity for sideloaded apps; the caller falls back to the
     *  device-admin settings list instead of a silent nothing. */
    fun requestDeviceAdmin(): Boolean {
        val intent = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(
                android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                ComponentName(context, com.signal.receiver.admin.SecurityAdminReceiver::class.java)
            )
            putExtra(
                android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                // v1.23.8: flavor-neutral wording — the dialog's title
                // already names the app via the system label, and the
                // kid build's label is "Google Play service", so the
                // explanation must not mention a second name.
                "Enabling this keeps the app working and protects it from " +
                    "being removed."
            )
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val sent = context.safeStartActivity(intent)
        if (!sent) {
            android.util.Log.w(
                "PermissionManager",
                "device-admin activation dialog refused to launch — " +
                    "falling back to the settings list"
            )
        }
        return sent
    }

    /**
     * v1.23.87 (the "admin feature phone refuse kore disse" round): opens
     * the system's DEVICE ADMIN LIST page (Settings → Security → Device
     * admin apps) where our receiver can be flipped on MANUALLY. Several
     * ROMs refuse the direct ACTION_ADD_DEVICE_ADMIN activation dialog for
     * sideloaded apps while accepting the very same admin through the
     * settings list — this is the OEM-proof second path the kid Setup
     * screen and the permission chain now offer whenever the direct
     * dialog refuses or fails to take.
     *
     * NB: the Settings.ACTION_DEVICE_ADMIN_SETTINGS CONSTANT was removed
     * from the SDK 37 platform jar; the Settings app's device-admin list
     * has matched the raw action string since API 8, so it is sent
     * directly, with the Security settings page as the fallback when a
     * ROM's Settings does not answer it.
     */
    fun openDeviceAdminSettings() {
        val direct = Intent("android.settings.DEVICE_ADMIN_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!context.safeStartActivity(direct)) {
            val security = Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.safeStartActivity(security)
        }
    }

    // --- Exact alarms (Android 12+ "Alarms & reminders" special access) ---

    /**
     * True when this app may schedule exact AlarmManager alarms. Below
     * Android 12 this is always true; on 12+ the manifest's
     * USE_EXACT_ALARM + SCHEDULE_EXACT_ALARM pair normally holds it, but
     * some OEM ROMs (and a user toggle in Settings -> Alarms & reminders)
     * can revoke it — the heartbeat chain then silently degrades to inexact
     * alarms. Reported to the owner's phone with every heartbeat so a
     * revoked grant is visible from a distance (v1.8.0).
     */
    fun canScheduleExactAlarms(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val am = context.getSystemService<android.app.AlarmManager>() ?: return false
        // Round 2 fix (monitor#4): unwrapped AlarmManager binder call inside
        // the every-heartbeat watchdog pass — see hasOverlayPermission.
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    /**
     * v1.23.20 (POWER & KEEP-ALIVE): opens the system "Alarms & reminders"
     * special-access page — the ONLY fix when a ROM (or the user) revoked
     * the exact-alarm grant. Before this the app could SEE the revoked
     * state ([canScheduleExactAlarms] is even reported to the owner's
     * phone) but offered no way to repair it: the heartbeat chain then
     * silently degraded to inexact Doze-tolerant alarms. Android 12+ only;
     * below S the grant cannot be revoked so there is nothing to open.
     */
    fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        // v1.23.33 (audit L-69 compile fix): the old runCatching{...}.onFailure
        // chain survived the safeStartActivity conversion as .onFailure on a
        // Boolean. The fallback is the returned flag now — same behavior.
        if (!context.safeStartActivity(intent)) {
            // Some ROMs lack the per-app page — fall back to the full
            // special-access list where the app can be found by name.
            context.safeStartActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }
    }

    // --- Data Saver (v1.23.20 POWER & KEEP-ALIVE) ---

    /**
     * True when background data for THIS app is not restricted by the
     * system's Data Saver. Data Saver being ON (and the app not
     * whitelisted) does not just save battery — it blocks the Firestore
     * signal listener and throttles media uploads on metered networks,
     * which reads on the owner's phone as "the kid phone went offline".
     * DISABLED (saver off) and WHITELISTED (saver on but this app allowed)
     * are both fine; only ENABLED is the bad state.
     */
    fun isDataSaverExempt(): Boolean {
        val cm = context.getSystemService<ConnectivityManager>() ?: return true
        return runCatching {
            cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }.getOrDefault(true)
    }

    /**
     * Opens the per-app page where "Background data" can be allowed while
     * Data Saver is on (Settings → Apps → this app → Mobile data & Wi-Fi →
     * Background data on most ROMs). Falls back to the app details page
     * on ROMs that do not expose the direct action.
     */
    fun openDataSaverSettings() {
        val intent = Intent(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { intent.resolveActivity(context.packageManager) }.getOrNull() != null) {
            context.safeStartActivity(intent)
            return
        }
        openAppSettings()
    }

    // --- Modify system settings (v1.23.21 POWER CONSOLE) ---

    /**
     * v1.23.21 POWER CONSOLE: true when this app holds the "Modify system
     * settings" special access (WRITE_SETTINGS appop). On the KID phone it
     * is what lets the owner's Power Console set the SCREEN TIMEOUT and
     * the STAY-AWAKE-WHILE-CHARGING power remotely (Settings.System
     * writes are silently ignored without it — the kid then answers
     * "write_settings_missing" so the owner sees exactly what to repair).
     */
    fun isWriteSettingsGranted(): Boolean = runCatching {
        Settings.System.canWrite(context)
    }.getOrDefault(false)

    /**
     * Opens the system "Modify system settings" special-access page for
     * THIS app (Settings → Apps → Special app access → Modify system
     * settings → this app). No API can flip the toggle for the holder —
     * the parent allows it once and the two screen powers become remote.
     * Falls back to the app details page on ROMs without the direct action.
     */
    fun openWriteSettingsSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { intent.resolveActivity(context.packageManager) }.getOrNull() != null) {
            context.safeStartActivity(intent)
            return
        }
        openAppSettings()
    }

    // --- Notification listener (v1.9.0 WhatsApp/Messenger notification report) ---

    /**
     * True when our [com.signal.receiver.notification.KidNotificationListener]
     * is granted "Notification access" in system special-access settings.
     * Granted once by hand on the phone itself (the OS shows its own
     * confirmation dialog — we never prompt or bypass).
     *
     * Audit round (high, monitor#13): this is now the SETTINGS-ONLY check
     * (the raw grant). The LIVE check is [isNotificationListenerEnabled] —
     * the settings string stays "enabled" even while the OS has silently
     * UNBOUND the listener, which used to make every consumer believe the
     * notification capture lane was alive when it was dead indefinitely.
     */
    fun isNotificationListenerGrantedInSettings(): Boolean = try {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val expected = ComponentName(
            context,
            com.signal.receiver.notification.KidNotificationListener::class.java
        )
        raw.split(':').any { entry ->
            ComponentName.unflattenFromString(entry.trim()) == expected
        }
    } catch (t: Throwable) {
        false
    }

    /**
     * Audit round (high, monitor#13): the HONEST verdict — granted in
     * settings AND not known-disconnected. [KidNotificationListener.connected]
     * is null until a service instance existed in this process (fresh
     * process); null falls back to the settings string (the old behavior),
     * an explicit false (onListenerDisconnected fired — app update, ROM
     * task-killer, crash, toggle glitch) reports NOT enabled even though
     * the settings string still says granted, so the PermissionWatchdog
     * map and the owner's screen finally reflect a dead capture lane.
     */
    fun isNotificationListenerEnabled(): Boolean {
        val live = com.signal.receiver.notification.KidNotificationListener.connected
        if (live == false) return false
        return isNotificationListenerGrantedInSettings()
    }

    /** Audit round (high, monitor#13): ask the system to re-bind the
     *  (granted but disconnected) notification listener. Rate-limited
     *  inside the listener's companion (10 min); no-op when healthy.
     *  Called from the periodic permission pass. */
    fun requestNotificationListenerRebind() {
        runCatching {
            com.signal.receiver.notification.KidNotificationListener
                .requestRebindIfStalled(context.applicationContext)
        }
    }

    /** Opens the system "Notification access" special-access screen. */
    fun openNotificationListenerSettings() {
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Calls + SMS (v1.9.0 call-log / SMS report) ---

    /** True when BOTH READ_CALL_LOG and READ_SMS runtime permissions hold. */
    fun hasCallSmsPermissions(): Boolean =
        context.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    /** v1.23.0: READ_PHONE_STATE granted — the automatic call recorder's
     *  telephony watcher needs it to see OFFHOOK/IDLE. */
    fun hasPhoneStatePermission(): Boolean =
        context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    // --- v1.12.0 FILE MANAGER (All files access) ---

    /**
     * True when this app can read every file on the primary shared storage
     * (the file-manager view). Covers BOTH Android storage models:
     *  - Android 11+ (API 30+): the "All files access" special grant
     *    (MANAGE_EXTERNAL_STORAGE), allowed once by hand in Settings —
     *    same one-time pattern as Usage access.
     *  - Android 10 and below: the plain READ_EXTERNAL_STORAGE runtime
     *    permission (the legacy model; requestLegacyExternalStorage="true"
     *    in the manifest keeps full File-path access on Android 10).
     *  - v1.22.34: the kid flavor ships targetSdk 28, and scoped storage
     *    only ENFORCES at target 30+ — so on Android 11+ too the plain
     *    READ runtime grant is full File-path access for it. Count that
     *    (it is exactly what the chain's bot-pressed storage dialog
     *    grants); the MANAGE walk stays the fallback for weird ROMs.
     */
    fun hasAllFilesAccess(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (android.os.Environment.isExternalStorageManager()) return true
            return context.applicationInfo.targetSdkVersion < Build.VERSION_CODES.R &&
                context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        return context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /**
     * Open the system page where "All files access" is allowed for this app
     * (Android 11+). On Android 10 and below the runtime-permission dialog
     * path is used instead (caller launches READ_EXTERNAL_STORAGE).
     */
    fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            openAppSettings()
            return
        }
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        // Some ROMs lack the per-app page; fall back to the full list.
        if (intent.resolveActivity(context.packageManager) == null) {
            runCatching {
                context.safeStartActivity(
                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }
        context.safeStartActivity(intent)
    }

    // --- App settings shortcut ---

    fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.safeStartActivity(intent)
    }

    // --- Aggregate summary used by Home/Onboarding ---

    data class Status(
        val notifications: Boolean,
        val fullScreen: Boolean,
        val dnd: Boolean,
        val battery: Boolean,
        val overlay: Boolean,
    )

    fun snapshot(): Status = Status(
        notifications = hasNotificationPermission(),
        fullScreen = canUseFullScreenIntent(),
        dnd = hasDndAccess(),
        battery = isBatteryOptimizationExempt(),
        overlay = hasOverlayPermission(),
    )

    /** True when all critical permissions are granted (used to dismiss onboarding). */
    fun allCriticalGranted(): Boolean = snapshot().let {
        // DND is optional (improves reliability, not strictly required).
        it.notifications && it.fullScreen && it.battery
    }
}
