#!/usr/bin/env python3
"""verify_v1_23_23.py — structural verification of the v1.23.23 HONEST
POWER FEEDBACK release (owner request: "Device admin permission er shob
feature kaj korse na kno dekho...command payhale amake shobuj feedback
day kintu kaj hoy na...kid phone e").

Root cause found in code: the Power toggles + camera block showed their
success text the moment the doc write OR signal QUEUE succeeded — they
never waited for the kid phone's answer, so a refused power (dead device
admin, missing WRITE_SETTINGS, ROM refusal) still read as DONE. This
release: (1) ack-follow for every power command (green = the other phone
confirmed; red = translated refusal; AMBER = unreachable-but-saved);
(2) a persistent admin-health card (perm.deviceAdmin false + the new
kid-reported powerErr); (3) AdminPowers.ensure publishes its re-assert
refusals into the device doc (mergePowerErr).
ZERO wire / manifest / rules / Worker changes.
"""
import subprocess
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
check("versionCode = 139", "versionCode = 139" in g)
check('versionName = "1.23.23"', 'versionName = "1.23.23"' in g)
check("changelog comment mentions the v1.23.23 release",
      "v1.23.23 HONEST POWER FEEDBACK" in g)
check("no stale 138 / 1.23.22 version pins",
      "versionCode = 138" not in g and 'versionName = "1.23.22"' not in g)

print("== 2. PowerViewModel — the ack-follow (the green lie fix) ==")
vm = read(f"{APP}/ui/power/PowerViewModel.kt")
check("class doc names the owner report",
      "shobuj feedback day kintu kaj hoy na" in vm)
check("sendPower ack-follows (waits for that phone's confirm)",
      'resultText = "Sent — waiting for that phone to confirm…"' in vm)
check("sendPower no longer greens on queue alone (old OR-shape gone)",
      "fieldOk || signalOk -> successText" not in vm)
check("sendPower amber when only the doc write landed",
      'isWarning = fieldOk' in vm and
      "Saved, but the phone is unreachable right now" in vm)
check("toggleCameraBlock ack-follows too",
      '"That phone refused the camera block: "' in vm and
      "toggleCameraBlock" in vm)
check("expired is AMBER, not red (doc field still applies)",
      "isWarning = true" in vm and
      "applies at its next check-in (within ~15 min of reconnecting)" in vm)
check("delivered clears both flags (pure green)",
      "resultText = deliveredText, isError = false, isWarning = false" in vm)
check("failed reason goes through the translator",
      "failedPrefix + powerReasonText(reason)" in vm)
check("reason translator exists with the key mappings",
      "fun powerReasonText" in vm and
      'r == "device_admin_missing"' in vm and
      'r == "write_settings_missing"' in vm and
      'r == "auto_time_refused"' in vm and
      'r == "password_rejected"' in vm)
check("device_admin_missing says the physical fix",
      "Device admin is OFF on that phone" in vm and
      "Device admin → Activate" in vm)
check("PowerUiState carries the new AMBER state",
      "val isWarning: Boolean = false" in vm)
check("raw reason fallback kept (take(120) gone but unknown reasons shown)",
      "else -> r" in vm)

print("== 3. PowerConsoleScreen — three colors + admin health card ==")
pc = read(f"{APP}/ui/power/PowerConsoleScreen.kt")
check("three-way result color helper",
      "fun resultColor(state: PowerUiState): Color" in pc and
      "state.isWarning -> Amber" in pc)
check("both result renderers use it (no bare isError color left)",
      pc.count("resultColor(state)") == 2 and
      "if (state.isError) Error else Success" not in pc)
check("AdminHealthCard composable exists",
      "private fun AdminHealthCard(picked: DeviceInfo?)" in pc)
check("banner keys off the kid-reported perm flag (present-false only)",
      'picked.perm?.get("deviceAdmin") == false' in pc)
check("banner text states the root cause + the one-tap fix",
      "DEVICE ADMIN IS OFF on that phone" in pc and
      "does NOTHING until it is turned back on" in pc)
check("banner shows the kid-reported last refusal",
      "Last check-in on that phone refused:" in pc)
check("health card on the hub AND every admin feature screen (2 call sites)",
      pc.count("AdminHealthCard(picked)") == 2)
check("health card on every admin feature screen",
      "// v1.23.23: the same admin-health banner as the hub" in pc)

print("== 4. kid-reported powerErr — model + repo + ensure ==")
di = read(f"{APP}/model/DeviceInfo.kt")
check("DeviceInfo carries powerErr / powerErrAt",
      "val powerErr: String? = null" in di and
      "val powerErrAt: Long? = null" in di)
fr = read(f"{APP}/firebase/FirestoreRepository.kt")
check("decoder reads both fields (capped like powerCfg)",
      'doc.getString("powerErr")?.take(120)' in fr and
      'doc.get("powerErrAt") as? Long' in fr)
check("mergePowerErr exists (mergeUnlockState shape, never throws)",
      "suspend fun mergePowerErr(deviceId: String, err: String?)" in fr and
      "power err merge failed" in fr)
check("mergePowerErr clears on success (delete sentinel)",
      'com.google.firebase.firestore.FieldValue.delete()' in fr and
      '"powerErr" to ""' in fr)
ap = read(f"{APP}/admin/AdminPowers.kt")
check("ensure publishes the refusal and clears on success",
      "reportErr(app, deviceId, reason)" in ap and
      "reportErr(app, deviceId, null)" in ap)
check("report write is change-throttled (in-memory last value)",
      "private var lastReportedErr: String? = null" in ap and
      "if (clean == lastReportedErr) return" in ap)
check("ensure doc comment names v1.23.23",
      "v1.23.23 HONEST POWER FEEDBACK" in ap)
check("fast path (applyOne) unchanged — still one key",
      "fun applyOne(context: Context, key: String, value: Long)" in ap)
check("v1.23.21 codec intact",
      'fun encode(map: Map<String, Long>)' in ap and
      '"mf", "ph", "lt", "cb"' in ap)

print("== 5. wire / manifest / rules / kid chain untouched ==")
sh = read(f"{APP}/handler/SignalHandler.kt")
check("admin_power handler unchanged (one key=value, honest reasons)",
      'SignalType.admin_power -> {' in sh and
      'error("power_bad_payload")' in sh and
      "AdminPowers.applyOne(context, key, value)" in sh)
check("lock_now / set_password / wipe_now pre-checks unchanged",
      'SignalType.lock_now -> {' in sh and
      'SignalType.set_password -> {' in sh and
      'SignalType.wipe_now -> {' in sh and
      '"Device admin (needed for remote screen lock)"' in sh)
check("camera_block handler unchanged",
      'SignalType.camera_block -> {' in sh)
mf = read("app/src/main/AndroidManifest.xml")
check("manifest permission set unchanged (WRITE_SETTINGS still there)",
      "android.permission.WRITE_SETTINGS" in mf)
check("no new permission snuck in (32 uses-permission, the v1.23.22 set)",
      read("app/src/main/AndroidManifest.xml").count("<uses-permission") == 32)
rules = read("firestore-rules/firestore.rules")
check("rules untouched by this release (no powerErr special-case needed)",
      "powerErr" not in rules and "unlockFails" not in rules)
sa = read(f"{APP}/SignalApp.kt")
check("presence tick still calls AdminPowers.ensure (kid flavor)",
      "AdminPowers.ensure(" in sa)
npc = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("kid chain device_admin step intact",
      'key = "device_admin",' in npc and
      "requestDeviceAdmin" in npc)

print("== 6. prior-release regression markers ==")
check("v1.23.22 unlock replay surface intact",
      "UnlockGestureStore" in subprocess.run(
          ["grep", "-rl", "UnlockGestureStore", f"{APP}"],
          capture_output=True, text=True).stdout)
scr = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("REC UNLOCK hooks still on the Control tab",
      "startRecording" in scr and "pinGuide" in scr)
sec = read(f"{APP}/admin/SecurityAdmin.kt")
check("v1.23.19 SecurityAdmin toolbox intact",
      "fun wipeNow" in sec and "fun setUnlockPassword" in sec and
      "fun applyCameraBlock" in sec and "fun acquireCameraUnblock" in sec)
check("v1.23.20 wake/wifi lock tags intact",
      "acquireSessionPower" in read(f"{APP}/realtime/RealtimeClient.kt"))
check("v1.23.18 CrashGuard intact",
      "breadcrumb" in read(f"{APP}/util/CrashGuard.kt").lower())
check("v1.23.15 capture gate intact",
      "rateSafeTakeScreenshot" in read(f"{APP}/screenshot/ScreenshotService.kt"))
check("v1.23.13 link-loss watchdog intact",
      "RT_LINK_LOSS_GRACE_MS" in read(f"{APP}/util/Constants.kt"))
perm = read(f"{APP}/permission/PermissionManager.kt")
check("device admin checkers unchanged",
      "fun isDeviceAdminEnabled()" in perm and
      "fun requestDeviceAdmin()" in perm)
sender = read(f"{APP}/ui/sender/SenderScreenHelpers.kt")
check("picker perm-health line still flags a dead admin (v1.8.0)",
      'if (p["deviceAdmin"] != true && device.appType == "kid") add("Device admin")'
      in sender)

print("== 7. README ==")
rd = read("README.md")
check("v1.23.23 section present at the top of the history",
      rd.index("## v1.23.23") < rd.index("## v1.23.22"))
check("README names the owner request verbatim",
      "shobuj feedback day kintu kaj" in rd)
check("README states the zero-change scope",
      "ZERO wire change" in rd and "ZERO manifest change" in rd and
      "ZERO rules change" in rd)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
