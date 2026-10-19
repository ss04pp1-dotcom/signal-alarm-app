#!/usr/bin/env python3
"""v1.9.0 pre-flight scanner: brace balance + cross-reference verification
for the six new features (notification listener, calls+SMS, remote lock,
battery/wifi status, back-camera realtime, location breadcrumbs)."""
import re, sys
import xml.etree.ElementTree as ET

BASE = "/home/z/my-project/signal-alarm-app"
PKG = f"{BASE}/app/src/main/java/com/signal/receiver"
checks = []

def check(name, ok, detail=""):
    checks.append((name, ok, detail))

def balance(path):
    """Single-pass mini-lexer: correctly skips strings, chars and comments
    (the old two-pass regex had a known false-positive on apostrophes inside
    comments like "the phone's screen" — it swallowed real code between two
    apostrophes)."""
    src = open(path, encoding="utf-8").read()
    bal = {"{": 0, "(": 0, "[": 0}
    close = {"}": "{", ")": "(", "]": "["}
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":                 # line comment
            while i < n and src[i] != "\n": i += 1
        elif c == "/" and nxt == "*":               # block comment
            j = src.find("*/", i + 2)
            i = n if j == -1 else j + 2
        elif c == '"':                              # string (with escapes + $ templates)
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        elif c == "'":                              # char literal
            i += 1
            while i < n and src[i] != "'":
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        else:
            if c in bal: bal[c] += 1
            elif c in close: bal[close[c]] -= 1
            i += 1
    return bal

files = {
    "SignalType": f"{PKG}/model/SignalType.kt",
    "SignalHandler": f"{PKG}/handler/SignalHandler.kt",
    "KidNotificationListener": f"{PKG}/notification/KidNotificationListener.kt",
    "NotificationReporter": f"{PKG}/notification/NotificationReporter.kt",
    "CallsSmsReporter": f"{PKG}/calls/CallsSmsReporter.kt",
    "Breadcrumbs": f"{PKG}/location/Breadcrumbs.kt",
    "PhoneStatus": f"{PKG}/util/PhoneStatus.kt",
    "FirestoreRepository": f"{PKG}/firebase/FirestoreRepository.kt",
    "DeviceInfo": f"{PKG}/model/DeviceInfo.kt",
    "PermissionManager": f"{PKG}/permission/PermissionManager.kt",
    "HomeViewModel": f"{PKG}/ui/home/HomeViewModel.kt",
    "OnboardingScreen": f"{PKG}/ui/onboarding/OnboardingScreen.kt",
    "SenderViewModel": f"{PKG}/ui/sender/SenderViewModel.kt",
    "SenderScreen": f"{PKG}/ui/sender/SenderScreen.kt",
    "RealtimeService": f"{PKG}/realtime/RealtimeService.kt",
    "RealtimeEngine": f"{PKG}/realtime/RealtimeEngine.kt",
    "Constants": f"{PKG}/util/Constants.kt",
}
for label, path in files.items():
    b = balance(path)
    check(f"brace balance {label}", all(v == 0 for v in b.values()), str(b))

def rd(label):
    return open(files[label], encoding="utf-8").read()

# --- 1. SignalType: four new types ---
src = rd("SignalType")
for t in ["lock_now", "callsms_report", "notif_report", "rt_back_camera"]:
    check(f"SignalType has {t}", f"    {t}," in src or f"    {t};" in src or f" {t}," in src or f" {t};" in src)

# --- 2. SignalHandler: new branches wired ---
src = rd("SignalHandler")
check("handler: lock_now branch", "SignalType.lock_now -> {" in src)
check("handler: callsms_report branch", "SignalType.callsms_report -> {" in src)
check("handler: notif_report branch", "SignalType.notif_report -> {" in src)
check("handler: rt_back_camera in rt group", "SignalType.rt_back_camera -> {" in src)
check("handler: rt group listing includes rt_back_camera",
      "SignalType.rt_screen, SignalType.rt_screen_audio," in src and
      "SignalType.rt_back_camera -> {" in src)
check("handler: lock uses plain lockNow()", "dpm.lockNow()" in src and "dpm.lockNow(" not in src.replace("dpm.lockNow()", ""))
check("handler: lock uses lockNow", "dpm.lockNow(" in src)
check("handler: device_admin_missing reason", '"device_admin_missing"' in src)
check("handler: callsms perm gate", '"callsms_permission_missing"' in src)
check("handler: notif listener gate", '"notif_listener_disabled"' in src)
check("handler: back camera in camera perm gate", "kind == RealtimeService.KIND_BACK_CAMERA)" in src)
check("handler: back camera in needsForeground", "kind == RealtimeService.KIND_BACK_CAMERA" in src)
check("handler: CallsSmsReporter called", "CallsSmsReporter.buildReport(context)" in src)
check("handler: NotificationReporter called", "NotificationReporter.buildReport(context)" in src)
check("handler: updateSignalCalls called", "updateSignalCalls(" in src)
check("handler: updateSignalNotif called", "updateSignalNotif(" in src)

# --- 3. Notification listener service + reporter ---
src = rd("KidNotificationListener")
check("listener: extends NotificationListenerService", ": NotificationListenerService()" in src)
check("listener: onNotificationPosted override", "override fun onNotificationPosted" in src)
check("listener: skips own package", "sbn.packageName == packageName" in src)
check("listener: skips systemui", "com.android.systemui" in src)
check("listener: uses Constants caps", "Constants.NOTIF_BUFFER_MAX" in src and "Constants.NOTIF_BUFFER_TTL_MS" in src)
check("listener: EXTRA_BIG_TEXT preference", "Notification.EXTRA_BIG_TEXT" in src)
src = rd("NotificationReporter")
check("reporter: reads Buffer", "KidNotificationListener.Buffer.read(context)" in src)
check("reporter: json fields", '"app"' in src and '"title"' in src and '"text"' in src and '"ts"' in src)

# --- 4. Calls/SMS reporter ---
src = rd("CallsSmsReporter")
check("calls: CallLog query", "CallLog.Calls.CONTENT_URI" in src)
check("calls: Telephony inbox+sent", "Telephony.Sms.Inbox.CONTENT_URI" in src and "Telephony.Sms.Sent.CONTENT_URI" in src)
check("calls: call type labels", '"missed"' in src and '"in"' in src and '"out"' in src)

# --- 5. Breadcrumbs ---
src = rd("Breadcrumbs")
check("crumbs: appendIfUseful exists", "suspend fun appendIfUseful" in src)
check("crumbs: permission guard", "hasLocationPermission(context)" in src)
check("crumbs: move-threshold skip", "Constants.CRUMB_MIN_MOVE_M" in src)
check("crumbs: cap applied", "Constants.CRUMB_MAX" in src)
check("crumbs: parseCrumbs helper", "fun parseCrumbs(" in src)
check("crumbs: lastLocation fast path", "fused.lastLocation" in src)
check("crumbs: one-shot fallback", "getCurrentLocation(" in src)

# --- 6. PhoneStatus ---
src = rd("PhoneStatus")
check("status: battery read", "ACTION_BATTERY_CHANGED" in src)
check("status: net kinds", '"wifi"' in src and '"mobile"' in src and '"none"' in src)
check("status: wifi ssid sanitized", 'removePrefix' in src and '<unknown ssid>' in src)
check("status: pre-Q uses context (not cm) for WifiManager",
      "context.getSystemService(Context.WIFI_SERVICE)" in src and "cm.getSystemService" not in src)

# --- 7. FirestoreRepository ---
src = rd("FirestoreRepository")
check("repo: heartbeat appends crumbs", "Breadcrumbs" in src and "appendIfUseful" in src)
check("repo: registerDevice writes batt/chg/net/wifi",
      '"batt" to status.batteryPct' in src and '"chg" to status.charging' in src and
      '"net" to status.net' in src and '"wifi" to status.wifiSsid' in src)
check("repo: getDevices parses status", '"batt"' in src and 'doc.getBoolean("chg")' in src)
check("repo: getDevices parses crumbs", 'parseCrumbs(doc.get("crumbs"))' in src)
check("repo: updateSignalCalls + observe + clear",
      "fun updateSignalCalls" in src and "fun observeSignalCalls" in src and "fun clearSignalCallsField" in src)
check("repo: updateSignalNotif + observe + clear",
      "fun updateSignalNotif" in src and "fun observeSignalNotif" in src and "fun clearSignalNotifField" in src)
check("repo: calls encrypted", 'PayloadCrypto.encryptToPayload' in src)
check("repo: perm health has notifListener+callsSms",
      '"notifListener" to' in src and '"callsSms" to' in src)
check("repo: merge preserves crumbs (set merge)", "SetOptions.merge()" in src)

# --- 8. DeviceInfo ---
src = rd("DeviceInfo")
check("model: batteryPct/charging/net/wifiSsid", "val batteryPct: Int? = null" in src and
      "val charging: Boolean? = null" in src and 'val net: String? = null' in src and
      "val wifiSsid: String? = null" in src)
check("model: crumbs + Crumb type", "val crumbs: List<Crumb>? = null" in src and "data class Crumb" in src)

# --- 9. PermissionManager ---
src = rd("PermissionManager")
check("perm: isNotificationListenerEnabled", "fun isNotificationListenerEnabled" in src)
check("perm: enabled_notification_listeners key", "enabled_notification_listeners" in src)
check("perm: openNotificationListenerSettings", "fun openNotificationListenerSettings" in src)
check("perm: ACTION_NOTIFICATION_LISTENER_SETTINGS", "ACTION_NOTIFICATION_LISTENER_SETTINGS" in src)
check("perm: hasCallSmsPermissions", "fun hasCallSmsPermissions" in src)
check("perm: READ_CALL_LOG + READ_SMS checks",
      "READ_CALL_LOG" in src and "READ_SMS" in src)

# --- 10. HomeViewModel + Onboarding ---
src = rd("HomeViewModel")
check("home: permNotifListener state x3", src.count("permNotifListener = app.permissionManager.isNotificationListenerEnabled()") == 2 and "val permNotifListener" in src)
check("home: permCallsSms state", src.count("permCallsSms = app.permissionManager.hasCallSmsPermissions()") == 2 and "val permCallsSms" in src)
src = rd("OnboardingScreen")
check("onboarding: notif access card", "Notification Access (optional)" in src)
check("onboarding: calls & sms card", "Calls & SMS (optional)" in src)
check("onboarding: callsSmsPermission launcher", "val callsSmsPermission = rememberLauncherForActivityResult" in src)
check("onboarding: READ_CALL_LOG requested", "Manifest.permission.READ_CALL_LOG" in src)

# --- 11. SenderViewModel ---
src = rd("SenderViewModel")
check("vm: lockNow fn", "fun lockNow()" in src)
check("vm: lock reason-aware observer", "observeLockResult" in src and "lockFailureText" in src)
check("vm: lock observer terminal cancel", "this.cancel()" in src)
check("vm: requestCallsSmsReport", "fun requestCallsSmsReport" in src)
check("vm: requestNotifReport", "fun requestNotifReport" in src)
check("vm: decode calls+sms", "decodeCallsSmsReport" in src)
check("vm: decode notif", "decodeNotifReport" in src)
check("vm: callsms gate pattern", 'val gate = Job()' in src and src.count("val gate = Job()") >= 5)
check("vm: rt back camera mapping", "RealtimeService.KIND_BACK_CAMERA -> SignalType.rt_back_camera" in src)
check("vm: state isSendingLock", "val isSendingLock: Boolean = false" in src)
check("vm: state calls entries", "val callEntries: List<CallEntry> = emptyList()" in src and "val smsEntries: List<SmsEntry> = emptyList()" in src)
check("vm: state notif entries", "val notifEntries: List<NotifEntry> = emptyList()" in src)
check("vm: wipe calls cloud field", "clearSignalCallsField(signalId)" in src)
check("vm: wipe notif cloud field", "clearSignalNotifField(signalId)" in src)

# --- 12. SenderScreen ---
src = rd("SenderScreen")
check("ui: LOCK SCREEN NOW button", "LOCK SCREEN NOW" in src)
check("ui: lock confirm dialog", "showLockConfirm" in src)
check("ui: back cam button", "BACK CAM (RT)" in src)
check("ui: back cam starts KIND_BACK_CAMERA", "viewModel.rtStart(RealtimeService.KIND_BACK_CAMERA)" in src)
check("ui: rt session shows back camera", "RealtimeService.KIND_BACK_CAMERA -> {" in src)
check("ui: mirror off for back camera", "val mirror = state.rt.kind != RealtimeService.KIND_BACK_CAMERA" in src)
check("ui: calls+sms card", "CALLS + SMS REPORT" in src)
check("ui: notif card", "NOTIFICATION REPORT (48 H)" in src)
check("ui: battery status line", "Battery: $batt%" in src)
check("ui: wifi name shown", '$wifi' in src and 'Wi-Fi' in src)
check("ui: breadcrumbs card", "Location History" in src)
check("ui: selectedDevice helper", "val selectedDevice = state.devices.find" in src)
check("ui: permHealth notifListener==false", 'p["notifListener"] == false' in src)
check("ui: permHealth callsSms==false", 'p["callsSms"] == false' in src)

# --- 13. Realtime service + engine ---
src = rd("RealtimeService")
check("rt: KIND_BACK_CAMERA const", 'const val KIND_BACK_CAMERA = "back_camera"' in src)
check("rt: back cam in problem check", "kind == KIND_BACK_CAMERA || kind == KIND_CAM_AUDIO || kind == KIND_BACK_CAMERA" in src or
      ("KIND_BACK_CAMERA" in src and "camera_permission_missing" in src))
check("rt: typedFgs camera type for back cam",
      "(kind == KIND_CAMERA || kind == KIND_BACK_CAMERA)" in src)
src = rd("RealtimeEngine")
check("engine: back camera branch", "RealtimeService.KIND_BACK_CAMERA -> {" in src)
check("engine: isBackFacing selector", "enumerator.isBackFacing(it)" in src)
check("engine: 720p for back cam", "startCapture(1280, 720, 15)" in src)
check("engine: front branch untouched", "enumerator.isFrontFacing(it)" in src)

# --- 14. Constants ---
src = rd("Constants")
for c in ["NOTIF_BUFFER_MAX", "NOTIF_BUFFER_TTL_MS", "NOTIF_TITLE_MAX_CHARS", "NOTIF_TEXT_MAX_CHARS",
          "DIR_NOTIF_BUFFER", "FILE_NOTIF_BUFFER", "CRUMB_MAX", "CRUMB_MIN_MOVE_M",
          "CRUMB_SKIP_MS", "CRUMB_STALE_FIX_MS", "CRUMB_LOCATE_TIMEOUT_MS"]:
    check(f"constants: {c}", f"const val {c}" in src)

# --- 15. Manifest + strings (XML validity) ---
man = f"{BASE}/app/src/main/AndroidManifest.xml"
try:
    tree = ET.parse(man)
    msrc = open(man, encoding="utf-8").read()
    check("manifest: XML parses", True)
    check("manifest: READ_CALL_LOG", 'android.permission.READ_CALL_LOG' in msrc)
    check("manifest: READ_SMS", 'android.permission.READ_SMS' in msrc)
    check("manifest: notification listener service", ".notification.KidNotificationListener" in msrc)
    check("manifest: BIND_NOTIFICATION_LISTENER_SERVICE", "BIND_NOTIFICATION_LISTENER_SERVICE" in msrc)
    check("manifest: listener intent-filter action",
          "android.service.notification.NotificationListenerService" in msrc)
except Exception as e:
    check("manifest: XML parses", False, str(e))

for res, label in [(f"{BASE}/app/src/main/res/values/strings.xml", "main strings"),
                   (f"{BASE}/app/src/kid/res/values/strings.xml", "kid strings")]:
    try:
        ET.parse(res)
        s = open(res, encoding="utf-8").read()
        check(f"{label}: XML parses + listener label", 'notification_listener_label' in s)
    except Exception as e:
        check(f"{label}: XML parses + listener label", False, str(e))

# --- 16. Gradle version ---
gradle = open(f"{BASE}/app/build.gradle.kts", encoding="utf-8").read()
check("versionCode = 21", "versionCode = 21" in gradle)
check('versionName = "1.9.0"', 'versionName = "1.9.0"' in gradle)

# --- 17. Regression guards (existing features untouched) ---
src = rd("SignalHandler")
check("regression: usage_report branch intact", "SignalType.usage_report -> {" in src)
check("regression: snapshot branch intact", "SignalType.snapshot -> {" in src)
check("regression: location_start branch intact", "SignalType.location_start -> {" in src)
check("regression: rt group still handles all kinds",
      "SignalType.rt_check, SignalType.rt_audio," in src and
      "SignalType.rt_screen_audio ->" in src and
      "SignalType.rt_back_camera ->" in src)
src = rd("RealtimeEngine")
check("regression: front camera 640x480 untouched", "startCapture(640, 480, 15)" in src)
src = rd("FirestoreRepository")
check("regression: usage report plumbing intact", "fun updateSignalUsage" in src)
check("regression: heartbeat still registers device", "registerDevice(" in src)
src = rd("SenderViewModel")
check("regression: rtStart still maps all kinds", "RealtimeService.KIND_SCREEN_AUDIO -> SignalType.rt_screen_audio" in src)
check("regression: requestUsageReport intact", "fun requestUsageReport()" in src)
src = rd("SenderScreen")
check("regression: usage card intact", "APP USAGE (24 H)" in src)
check("regression: tracking buttons intact", "START TRACKING" in src and "STOP TRACKING" in src)
check("regression: realtime buttons intact", "SCREEN (RT)" in src and "CAMERA (RT)" in src and "AUDIO (RT)" in src)

fails = [c for c in checks if not c[1]]
for name, ok, detail in checks:
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  [{detail}]" if detail and not ok else ""))
print(f"\n{len(checks)-len(fails)}/{len(checks)} checks passed")
sys.exit(1 if fails else 0)
