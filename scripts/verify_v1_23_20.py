#!/usr/bin/env python3
"""verify_v1_23_20.py — structural verification of the v1.23.20 POWER &
KEEP-ALIVE release (owner request: "Power ar kono baranor option nai?
Thakle ami shob option chai joto option ase" + "realtime er shob kisu
akbare verify koro phone ke jeno jagate pare shegulou dekho shob kisu
dekhe kaj koro").

The release closes every power/keep-alive gap found in a fresh end-to-end
re-verification of the realtime wake chain:
  (1) owner-side RealtimeClient session power (PARTIAL + WifiLock),
  (2) kid-side RealtimeService WifiLock beside its existing wake lock,
  (3) heartbeat tick wake lock in the exact-alarm receiver,
  (4) exact-alarm special-access repair path (UI + kid chain step),
  (5) Data Saver check + per-app fix page + remote perm-health key,
  (6) OEM background-settings one-tap button for the owner + the Huawei
      Protected Apps component added to the manufacturer intent list.
"""
import re
import sys

FAILS = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        FAILS.append(name)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 136", "versionCode = 136" in g)
check('versionName = "1.23.20"', 'versionName = "1.23.20"' in g)
check("changelog comment mentions the v1.23.20 release",
      "v1.23.20: POWER & KEEP-ALIVE" in g)
check("changelog names the owner request",
      'Power ar kono baranor option nai' in g)

print("== 2. Constants — shared session-power + tick timeouts ==")
c = read(f"{APP}/util/Constants.kt")
check("RT_WAKE_LOCK_MS = RT_SESSION_MAX_MS + 60_000L",
      "const val RT_WAKE_LOCK_MS = RT_SESSION_MAX_MS + 60_000L" in c)
check("session cap untouched at 10 min",
      "const val RT_SESSION_MAX_MS = 10 * 60 * 1000L" in c)
check("HEARTBEAT_TICK_WAKE_MS = 65_000L",
      "const val HEARTBEAT_TICK_WAKE_MS = 65_000L" in c)

print("== 3. PermissionManager — the two new repair paths + OEM label ==")
pm = read(f"{APP}/permission/PermissionManager.kt")
check("openExactAlarmSettings exists",
      "fun openExactAlarmSettings()" in pm)
check("exact-alarm page opens ACTION_REQUEST_SCHEDULE_EXACT_ALARM",
      "Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM" in pm)
check("exact-alarm repair is Android 12+ gated",
      'if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return' in pm)
check("isDataSaverExempt exists", "fun isDataSaverExempt()" in pm)
check("data saver checks RESTRICT_BACKGROUND_STATUS_ENABLED",
      "ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED" in pm)
check("openDataSaverSettings opens the per-app background-data page",
      "Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS" in pm)
check("data saver page falls back to app details on ROMs without it",
      "openAppSettings()" in pm.split("fun openDataSaverSettings")[1][:900])
check("oemBackgroundLabel() exists", "fun oemBackgroundLabel()" in pm)
check("Huawei Protected Apps component added",
      '"com.huawei.systemmanager.optimize.process.ProtectActivity"' in pm)
check("manufacturer walk keeps its battery-optimization fallback",
      "Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS" in pm)
for oem in ("com.hihonor.systemmanager", "com.vivo.abe", "com.iqoo.secure",
            "com.miui.securitycenter", "com.huawei.systemmanager",
            "com.coloros.safecenter", "com.vivo.permissionmanager",
            "com.samsung.android.lool", "com.asus.mobilemanager"):
    check(f"manufacturer intent kept: {oem}", oem in pm)

print("== 4. RealtimeClient — owner-side session power ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("WifiManager imported", "import android.net.wifi.WifiManager" in rc)
check("PowerManager imported", "import android.os.PowerManager" in rc)
check("start() acquires session power", "acquireSessionPower()" in rc)
check("acquireSessionPower defined",
      "private fun acquireSessionPower()" in rc)
check("owner wake lock tag", '"SignalReceiver::RtOwner"' in rc)
check("owner wifi lock tag", '"SignalReceiver::RtOwnerWifi"' in rc)
check("wake lock uses the shared session timeout",
      "acquire(Constants.RT_WAKE_LOCK_MS)" in rc)
check("wifi lock uses LOW_LATENCY on Android 10+",
      "WifiManager.WIFI_MODE_FULL_LOW_LATENCY" in rc)
check("wifi lock falls back to HIGH_PERF below Q",
      "WIFI_MODE_FULL_HIGH_PERF" in rc)
check("teardown() releases session power first",
      "releaseSessionPower()" in rc.split("private fun teardown()")[1][:400])
check("releaseSessionPower releases both locks",
      rc.count("takeIf { it.isHeld }?.release()") >= 2 and
      "releaseSessionPower" in rc.split("private fun teardown()")[1][:400])
check("acquire is idempotent (isHeld guards)",
      rc.count("if (wakeLock?.isHeld != true)") == 1 and
      rc.count("if (wifiLock?.isHeld != true)") == 1)
check("RealtimeClient.kt braces balanced", rc.count("{") == rc.count("}"))

print("== 5. RealtimeService — kid-side wifi lock beside the wake lock ==")
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("WifiManager imported", "import android.net.wifi.WifiManager" in rs)
check("wifiLock field declared", "private var wifiLock: WifiManager.WifiLock? = null" in rs)
check("kid wifi lock tag", '"SignalReceiver::RealtimeWifi"' in rs)
check("wake lock now uses the shared constant",
      "acquire(Constants.RT_WAKE_LOCK_MS)" in rs)
check("hardcoded 11-minute lock gone", "11 * 60_000L" not in rs)
check("releaseWakeLock releases the wifi lock too",
      "wifiLock?.takeIf { it.isHeld }?.release()" in rs)
check("kid-side control dim wake lock untouched",
      "PowerManager.SCREEN_DIM_WAKE_LOCK" in rs)
check("FGS entry + typedFgs untouched (mic|camera|dataSync)",
      'android:foregroundServiceType="microphone|camera|dataSync"' in
      read("app/src/main/AndroidManifest.xml"))
check("RealtimeService.kt braces balanced", rs.count("{") == rs.count("}"))

print("== 6. Heartbeat — tick wake lock ==")
hb = read(f"{APP}/receiver/HeartbeatAlarmReceiver.kt")
check("tick lock tag", '"SignalReceiver::HeartbeatTick"' in hb)
check("tick lock uses HEARTBEAT_TICK_WAKE_MS",
      "acquire(Constants.HEARTBEAT_TICK_WAKE_MS)" in hb)
check("tick lock released in the finally",
      "runCatching { tickLock?.takeIf { it.isHeld }?.release() }" in hb)
check("next-alarm-first ordering kept (audit M12)",
      hb.index("HeartbeatScheduler.scheduleNext(context)") <
      hb.index("val tickLock"))
check("CrashGuard shield kept on the tick scope",
      "Dispatchers.IO + CrashGuard.handler" in hb)
check("exact alarm scheduling untouched",
      "setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)" in hb)
check("inexact fallback kept for a revoked grant",
      "setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)" in hb)

print("== 7. Settings — Power & Keep-Alive card (owner) ==")
sv = read(f"{APP}/ui/settings/SettingsViewModel.kt")
check("state carries permExactAlarms", "val permExactAlarms: Boolean" in sv)
check("state carries permDataSaver", "val permDataSaver: Boolean" in sv)
check("state wired to canScheduleExactAlarms()",
      "permExactAlarms = app.permissionManager.canScheduleExactAlarms()" in sv)
check("state wired to isDataSaverExempt()",
      "permDataSaver = app.permissionManager.isDataSaverExempt()" in sv)
ss = read(f"{APP}/ui/settings/SettingsScreen.kt")
check("Power & Keep-Alive card present", 'SettingsCard("Power & Keep-Alive")' in ss)
check("battery row present in the card",
      'StatusRow("Battery Optimization"' in ss)
check("exact-alarms row gated to Android 12+",
      "VERSION_CODES.S" in ss and
      'StatusRow("Exact Alarms (Alarms & reminders)"' in ss)
check("data saver row present",
      'StatusRow("Background Data (Data Saver off)"' in ss)
check("OEM background button uses the manufacturer walk",
      "openManufacturerBackgroundSettings()" in ss)
check("OEM button label adapts per manufacturer",
      "oemBackgroundLabel()" in ss)
check("why-it-matters explainer present",
      "battery savers and ROM power managers" in ss)

print("== 8. kid chain — two new optional power steps ==")
npc = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("exact_alarms step declared", 'key = "exact_alarms",' in npc)
check("exact_alarms step self-skips below Android 12",
      'Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||' in npc)
check("data_saver step declared", 'key = "data_saver",' in npc)
both = npc.split('key = "exact_alarms"')[1].split('// EMUI AUTOSTART')[0]
check("both steps are optional (never block completion)",
      both.count("optional = true") == 2)
check("both are settings walks (kid Home never opens Settings)",
      both.count("isSettingsWalk = true") == 2)
check("battery system-dialog step untouched",
      'key = "battery",' in npc)
check("emui_autostart step untouched", 'key = "emui_autostart",' in npc)

print("== 9. remote power health ==")
fr = read(f"{APP}/firebase/FirestoreRepository.kt")
check("perm map publishes dataSaver", 'put("dataSaver", pm.isDataSaverExempt())' in fr)
check("perm map still publishes battery + exactAlarms",
      'put("battery", pm.isBatteryOptimizationExempt())' in fr and
      'put("exactAlarms", pm.canScheduleExactAlarms())' in fr)
sh = read(f"{APP}/ui/sender/SenderScreenHelpers.kt")
check("picker flags Data saver on (present-false only)",
      'if (p["dataSaver"] == false) add("Data saver on")' in sh)
check("picker keeps the absent-key = not-applicable comment",
      "absent key (old build) = not applicable" in sh)

print("== 10. prior-release realtime regression markers ==")
check("link-loss watchdog constant kept (v1.23.13)",
      "RT_LINK_LOSS_GRACE_MS" in read(f"{APP}/util/Constants.kt") and
      "armLinkLossDeadline" in rc)
check("screenshot escort kept (v1.23.14)",
      "escort" in read(f"{APP}/screenshot/ScreenshotHoldService.kt"))
sc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("capture-collision gate kept (v1.23.15)",
      "MIN_SHOT_SPACING_MS" in sc and
      "RT_SCREEN_KICK_MIN_GAP_MS" in rs)
check("TURN self-healing kept (v1.23.17)",
      "invalidate" in read(f"{APP}/realtime/TurnCredentials.kt"))
check("CrashGuard kept (v1.23.18)",
      "object CrashGuard" in read(f"{APP}/util/CrashGuard.kt"))
check("SecurityAdmin kept (v1.23.19)",
      "object SecurityAdmin" in read(f"{APP}/admin/SecurityAdmin.kt"))
check("warm hold kept (v1.11.0)",
      "RT_WARM_HOLD_MS" in c and "scheduleWarmHold" in rs)

print("== 11. compile sanity ==")
for f in (pm, rc, rs, hb, sv, ss, npc, fr, sh):
    check(f"braces balanced: {f[:0] or 'edited file'}", f.count("{") == f.count("}"))
check("WAKE_LOCK permission still in manifest (covers WifiLock)",
      'android.permission.WAKE_LOCK' in read("app/src/main/AndroidManifest.xml"))

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL CHECKS PASSED")
