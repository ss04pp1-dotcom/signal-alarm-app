#!/usr/bin/env python3
"""
check_v1106.py — verification for v1.10.6 (native-only permission chain)
=======================================================================

User request this version answers:
  1. Remove the custom "Permission Setup" card UI (v1.10.3
     PermissionFlowScreen) from the kid app — keep ONLY the native system
     prompts (runtime dialogs + special-access Settings pages).
  2. Keep the FIXED backends from v1.10.5 (no editable URL anywhere).
  3. Verify the WHOLE system still hangs together: both push APIs
     (Cloudflare Worker + Vercel), Firebase (Firestore + FCM client wiring)
     and every app feature.

Checks:
  A. Permission UI removal + headless chain replacement (10 checks)
  B. Fixed-backend regression sweep from v1.10.5 (6 checks)
  C. All 6 monitored features wired signal-type -> handler -> service (12)
  D. Firebase client wiring: FCM service, token registrar, Firestore
     listener, auth gate, google-services.json (5 checks)
  E. Brace balance of every edited/created Kotlin file (4 checks)

Run:  python3 scripts/check_v1106.py   (from repo root; exit 0 = ALL PASS)
"""

import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP = os.path.join(ROOT, "app", "src", "main")
KID = os.path.join(APP, "java", "com", "signal", "receiver", "ui", "kid")

PASS = 0
FAIL = 0


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  PASS  {name}")
    else:
        FAIL += 1
        print(f"  FAIL  {name}  {detail}")


def read(path):
    with open(path, encoding="utf-8") as fh:
        return fh.read()


def all_kotlin():
    out = []
    for base, _, files in os.walk(os.path.join(APP, "java")):
        for f in files:
            if f.endswith(".kt"):
                out.append(os.path.join(base, f))
    return out


KT = {os.path.basename(p): p for p in all_kotlin()}

print("== A. Permission UI removed, native-only chain in place ==")

# A1. The old screen file is gone entirely.
old_screen = os.path.join(KID, "PermissionFlowScreen.kt")
check("A1 PermissionFlowScreen.kt deleted", not os.path.exists(old_screen))

# A2. No route / navigation / class reference anywhere (comments excluded is
# fine — sweep raw, then assert hits are comments only).
pattern_hits = []
for p in all_kotlin():
    for i, line in enumerate(read(p).splitlines(), 1):
        if re.search(r"PermissionFlowScreen|PERMISSION_FLOW|PermissionFlowSession", line):
            if not line.strip().startswith(("//", "*", "/*")):
                pattern_hits.append(f"{os.path.basename(p)}:{i}: {line.strip()[:70]}")
check("A2 zero non-comment references to the old flow", not pattern_hits, str(pattern_hits[:3]))

# A3. Headless replacement file exists.
chain_path = os.path.join(KID, "NativePermissionChain.kt")
check("A3 NativePermissionChain.kt exists", os.path.exists(chain_path))

chain = read(chain_path) if os.path.exists(chain_path) else ""

# A4. Public surface of the chain.
for sym in [
    "object NativeChainSession",
    "var haltedThisSession",
    "fun NativePermissionChain(",
    "private fun nativeSteps(",
    "RequestMultiplePermissions",
    "Lifecycle.Event.ON_RESUME",
]:
    check(f"A4 chain symbol: {sym}", sym in chain)

# A5. All 13 steps of the old flow survived (order preserved, keys intact).
for key in [
    "location_foreground", "location_background", "camera_microphone",
    "calls_sms", "notifications", "overlay", "battery", "fullscreen",
    "dnd", "screenshot", "device_admin", "notification_access",
    "usage_access",
]:
    check(f"A5 step kept: {key}", f'key = "{key}"' in chain)

# A6. Native-ask wiring: every special step opens its system page.
for fn in [
    "launchLocationSettings", "launchOverlaySettings",
    "requestBatteryOptimizationExemption", "openFullScreenIntentSettings",
    "openDndSettings", "openAccessibilitySettings", "requestDeviceAdmin",
    "openNotificationListenerSettings", "openUsageAccessSettings",
]:
    check(f"A6 native opener: {fn}", f"it.{fn}()" in chain)

# A7. Halt semantics: ungranted return halts the session (no Settings trap).
check(
    "A7 ungranted return halts chain",
    "NativeChainSession.haltedThisSession = true" in chain,
)

# A8. KidHomeScreen triggers the chain instead of navigating anywhere.
kid_home = read(KT["KidHomeScreen.kt"])
check(
    "A8 KidHomeScreen calls NativePermissionChain",
    "NativePermissionChain(" in kid_home
    and "loaded = state.loaded" in kid_home
    and "allCritical = state.allCritical" in kid_home,
)
check(
    "A8b KidHomeScreen no longer navigates to a flow",
    "Routes.PERMISSION_FLOW" not in kid_home,
)

# A9. The red FAB manual path (STATUS screen) is untouched.
check(
    "A9 red FAB -> STATUS manual path intact",
    "Routes.STATUS" in kid_home and "SmallFloatingActionButton" in kid_home,
)

# A10. Onboarding-done still marked only when everything truly holds.
check(
    "A10 onboarding done gated on all-steps-check",
    "steps.all { it.check(pm) }" in chain and "setOnboardingDone(true)" in chain,
)

print("== B. v1.10.5 fixed backends (regression sweep) ==")

const = read(KT["Constants.kt"])
repo = read(KT["FirestoreRepository.kt"])
check(
    "B1 primary (Worker) URL fixed",
    'PUSH_PRIMARY_URL = "https://signal-alarm-push.salman61902.workers.dev/api/send"' in const,
)
check(
    "B2 backup (Vercel) URL fixed",
    'DEFAULT_BACKEND_URL = "https://signal-alarm-app-peach.vercel.app/api/send"' in const,
)
check(
    "B3 sendSignal dual-fires (Worker awaited + Vercel fire-and-forget)",
    "triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)" in repo
    and "triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)" in repo,
)
# B4. No settings-driven URL path can exist anymore (comments excluded).
store = read(KT["SettingsStore.kt"])
store_code = "\n".join(
    l for l in store.splitlines() if not l.strip().startswith(("//", "*", "/*"))
)
check(
    "B4 SettingsStore has no backend URL field",
    "setBackendUrl" not in store_code and "val backendUrl" not in store_code,
)
# B5. Worker URL literal appears exactly once in the whole app.
worker_hits = sum(
    read(p).count("signal-alarm-push.salman61902.workers.dev") for p in all_kotlin()
)
check("B5 Worker URL literal exactly 1x in app code", worker_hits == 1, f"found {worker_hits}")
vercel_hits = sum(
    read(p).count("signal-alarm-app-peach.vercel.app") for p in all_kotlin()
)
check("B6 Vercel URL literal exactly 1x in app code", vercel_hits == 1, f"found {vercel_hits}")

print("== C. all 6 monitored features wired (signal type -> handler -> service) ==")

handler = read(KT["SignalHandler.kt"])
manifest = read(os.path.join(APP, "AndroidManifest.xml"))

# F1 notification listener
check("C1a notif_report handled in SignalHandler", "SignalType.notif_report ->" in handler)
check(
    "C1b listener service declared (NotificationListenerService)",
    "android.service.notification.NotificationListenerService" in manifest
    and "KidNotificationListener" in manifest,
)
check("C1c NotificationReporter present", "NotificationReporter.kt" in KT)

# F2 calls + SMS
check("C2a callsms_report handled in SignalHandler", "SignalType.callsms_report ->" in handler)
check(
    "C2b READ_CALL_LOG + READ_SMS permissions",
    "android.permission.READ_CALL_LOG" in manifest and "android.permission.READ_SMS" in manifest,
)
check("C2c CallsSmsReporter present", "CallsSmsReporter.kt" in KT)

# F3 remote lock (device admin)
check("C3a lock_now handled in SignalHandler", "SignalType.lock_now ->" in handler)
check(
    "C3b device admin receiver + policies declared",
    "SecurityAdminReceiver" in manifest and "@xml/device_admin_policies" in manifest,
)
admin = read(KT["SecurityAdminReceiver.kt"])
check("C3c force-lock policy live (lockNow path)", "lockNow" in admin or "lockNow" in handler)

# F4 battery/wifi heartbeat (chain: HeartbeatWorker -> presenceTick ->
#     heartbeat -> registerDevice -> PhoneStatus.read -> batt/chg/net/wifi)
hb = read(KT["HeartbeatWorker.kt"])
check(
    "C4a heartbeat worker calls presenceTick",
    "presenceTick" in hb,
)
check(
    "C4b battery+wifi snapshot merged into device doc",
    "PhoneStatus.read" in repo and '"batt" to' in repo and '"wifi" to' in repo,
)
check("C4c PhoneStatus present", "PhoneStatus.kt" in KT)

# F5 live camera (back camera realtime + chunked live video)
check(
    "C5a rt_back_camera + rt_camera routed to RealtimeService kinds",
    "SignalType.rt_back_camera ->" in handler and "KIND_BACK_CAMERA" in handler,
)
check("C5b RealtimeEngine/Service present", "RealtimeEngine.kt" in KT and "RealtimeService.kt" in KT)
check(
    "C5c camera foreground-service permission",
    "android.permission.FOREGROUND_SERVICE_CAMERA" in manifest,
)

# F6 location breadcrumbs
check(
    "C6a location_start handled in SignalHandler",
    "SignalType.location_start ->" in handler,
)
check("C6b Breadcrumbs + LocationService present", "Breadcrumbs.kt" in KT and "LocationService.kt" in KT)
check(
    "C6c breadcrumbs appended on every heartbeat",
    "Breadcrumbs" in repo and "appendIfUseful" in repo,
)

print("== D. Firebase client wiring (app side) ==")

check(
    "D1 google-services.json present",
    os.path.exists(os.path.join(ROOT, "app", "google-services.json")),
)
fcm_kt = read(KT["FcmService.kt"]) if "FcmService.kt" in KT else ""
check(
    "D2 FCM service declared + extends FirebaseMessagingService",
    ".firebase.FcmService" in manifest
    and "com.google.firebase.MESSAGING_EVENT" in manifest
    and "FirebaseMessagingService" in fcm_kt,
)
check("D3 FcmTokenRegistrar present", "FcmTokenRegistrar.kt" in KT)
check("D4 Firestore signals listener present", "SignalsListener.kt" in KT)
check("D5 FirebaseAuthGate present", "FirebaseAuthGate.kt" in KT)

print("== E. brace balance of every touched Kotlin file ==")

for name in ["NativePermissionChain.kt", "KidHomeScreen.kt", "AppNavHost.kt",
             "Constants.kt", "FirestoreRepository.kt"]:
    src = KT.get(name)
    if not src:
        check(f"E {name} present", False)
        continue
    body = read(src)
    check(
        f"E braces balanced: {name}",
        body.count("{") == body.count("}") and body.count("(") == body.count(")"),
        f"{{:{body.count('{')} }}:{body.count('}')} (:{body.count('(')} ):{body.count(')')}",
    )

print("== F. version bump ==")

gradle = read(os.path.join(ROOT, "app", "build.gradle.kts"))
check("F1 versionCode 28", "versionCode = 28" in gradle)
check("F2 versionName 1.10.6", 'versionName = "1.10.6"' in gradle)

print(f"\n{PASS} passed, {FAIL} failed")
sys.exit(0 if FAIL == 0 else 1)
