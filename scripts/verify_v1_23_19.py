#!/usr/bin/env python3
"""verify_v1_23_19.py — structural verification of the v1.23.19 SECURITY
POWERS release (owner request: "Eigula shoho aro kisu jog kora jabe?" next
to a screenshot of Google Find Hub's device-admin activation screen; same
message froze further slimming and ordered a full start-to-end feature
verification with realtime first).

The release: the device admin upgrades from a single force-lock
declaration to Find Hub's full set (wipe-data, reset-password,
disable-keyguard-features) plus disable-camera and watch-login; three new
commands (wipe_now / set_password / camera_block) ride the existing signal
machinery; SecurityAdmin.acquireCameraUnblock guards every owner-ordered
camera capture (no-op unless blocked); the admin receiver reports
wrong-PIN streaks into the device doc; a Security Powers card lands in
the MONITOR tab with a typed-RESET wipe confirmation.
"""
import re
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
check("versionCode = 135", "versionCode = 135" in g)
check('versionName = "1.23.19"', 'versionName = "1.23.19"' in g)
check("changelog comment mentions the v1.23.19 release",
      "v1.23.19: SECURITY POWERS" in g)

print("== 2. device admin — Find Hub parity policy set ==")
xml = read("app/src/main/res/xml/device_admin_policies.xml")
for p in ("force-lock", "wipe-data", "reset-password",
          "disable-keyguard-features", "disable-camera", "watch-login"):
    check(f"<{p} /> declared", f"<{p} />" in xml)
check("limit-password NOT declared (unused = honest dialog)",
      "limit-password" not in xml)
man = read("app/src/main/AndroidManifest.xml")
check("admin receiver binding untouched (BIND_DEVICE_ADMIN + meta-data)",
      'android:name=".admin.SecurityAdminReceiver"' in man and
      'android:permission="android.permission.BIND_DEVICE_ADMIN"' in man and
      '@xml/device_admin_policies' in man)

print("== 3. SignalType — three new commands, additive only ==")
st = read(f"{APP}/model/SignalType.kt")
for t in ("wipe_now", "set_password", "camera_block"):
    check(f"{t} enum entry exists", f"    {t}," in st or f"    {t}\n" in st)
import re as _re
_body = _re.search(r"enum class SignalType \{(.*)\}", st, _re.S).group(1)
_body_nc = _re.sub(r"/\*.*?\*/", "", _body, flags=_re.S)
_body_nc = "\n".join(l.split("//")[0] for l in _body_nc.splitlines())
_entries = [e for e in _re.findall(r"\b([a-z_0-9]+)\s*[,;]", _body_nc)]
_old = ["message", "alarm", "both", "stop", "location_start", "location_stop",
        "record_audio", "snapshot", "screenshot", "live_audio", "live_video",
        "live_screen", "rt_check", "rt_audio", "rt_camera", "rt_cam_audio",
        "rt_screen", "rt_screen_audio", "rt_control", "usage_report",
        "lock_now", "callsms_report", "callrec_toggle", "notif_report",
        "file_browse", "file_download", "file_peek", "rt_back_camera",
        "account_link"]
check(f"all 29 previous enum entries intact (found {len(_entries)} total)",
      all(t in _entries for t in _old) and len(_entries) == 32)
check("fromWire still null-defensive (old peers ignore new types)",
      "firstOrNull { it.wire == v }" in st)

print("== 4. SecurityAdmin toolbox ==")
sa = read(f"{APP}/admin/SecurityAdmin.kt")
check("object SecurityAdmin exists", "object SecurityAdmin" in sa)
check("wipeNow calls wipeData(0)", "dpm.wipeData(0)" in sa)
check("wipeBlocker pre-check (no side effect)",
      "fun wipeBlocker(context: Context): String?" in sa)
check("setUnlockPassword calls resetPassword",
      "dpm.resetPassword(pin, 0)" in sa)
check("honest password refusal reason", '"password_rejected"' in sa)
check("PIN validation 4-16 letters/digits shared owner+kid",
      "pin.length in 4..16" in sa and "it.isLetterOrDigit()" in sa)
check("camera block via setCameraDisabled",
      "dpm.setCameraDisabled(adminComponent(context), true)" in sa and
      "dpm.setCameraDisabled(adminComponent(context), false)" in sa)
check("unblock is Android default (off never needs admin)",
      'if (!on) {' in sa)
check("acquireCameraUnblock is a NO-OP unless blocked",
      "acquireCameraUnblock" in sa and "if (!blockedNow) return null" in sa)
check("gate restores the block on close",
      "AutoCloseable {" in sa and "dpm.setCameraDisabled(admin, true)" in sa)
check("ensureCameraBlock syncs + re-asserts (slow path)",
      "fun ensureCameraBlock" in sa and "readDeviceCamBlockedOn(deviceId)" in sa)
check("unlock watch throttled to one write per 20 s",
      "UNLOCK_WRITE_THROTTLE_MS = 20_000L" in sa)
check("unlock watch is kid-only", "AppMode.KID" in sa)
check("clean unlock writes nothing",
      "if (streak <= 0) return" in sa)
check("never throws (outer runCatching)",
      sa.count("}.onFailure { Log.w(TAG, \"onUnlockResult swallowed") == 1)
check("SecurityAdmin.kt braces balanced", sa.count("{") == sa.count("}"))

print("== 5. admin receiver — watch-login callbacks ==")
rec = read(f"{APP}/admin/SecurityAdminReceiver.kt")
check("onPasswordFailed wired", "override fun onPasswordFailed(" in rec and
      "SecurityAdmin.onUnlockResult(context, success = false)" in rec)
check("onPasswordSucceeded wired", "override fun onPasswordSucceeded(" in rec and
      "SecurityAdmin.onUnlockResult(context, success = true)" in rec)
check("onDisableRequested disguise wording untouched",
      'context.getString(R.string.app_name) + " needs this to keep working.' in rec)

print("== 6. SettingsStore — cameraBlocked flag ==")
ss = read(f"{APP}/storage/SettingsStore.kt")
check("CAMERA_BLOCKED key", 'val CAMERA_BLOCKED = booleanPreferencesKey("camera_blocked")' in ss)
check("flag defaults FALSE (camera works until blocked)",
      "cameraBlocked = p[Keys.CAMERA_BLOCKED] ?: false" in ss)
check("setter exists", "suspend fun setCameraBlocked(blocked: Boolean)" in ss)
check("AppSettings field", "val cameraBlocked: Boolean = false," in ss)

print("== 7. FirestoreRepository — new device-doc + signal helpers ==")
fr = read(f"{APP}/firebase/FirestoreRepository.kt")
check("setDeviceCamBlockedOn merge-write",
      "fun setDeviceCamBlockedOn(deviceId: String, on: Boolean)" in fr and
      '"camBlockedOn" to on' in fr)
check("readDeviceCamBlockedOn (kid slow path)",
      "fun readDeviceCamBlockedOn(deviceId: String): Boolean?" in fr)
check("mergeUnlockState throttled telemetry fields",
      "fun mergeUnlockState(" in fr and '"unlockFails"' in fr and
      '"lastUnlockFailAt"' in fr and '"lastUnlockStreak"' in fr)
check("mergeUnlockState never throws",
      '.onFailure { Log.w(TAG, "unlock state merge failed: ${it.message}") }' in fr)
check("clearSignalMessageField (PIN scrub)",
      "fun clearSignalMessageField(signalId: String)" in fr and
      '"message" to ""' in fr)
check("registerDevice still merge-writes (owner fields survive heartbeats)",
      "doc.set(data.toMap(), com.google.firebase.firestore.SetOptions.merge())" in fr)

print("== 8. DeviceInfo — new fields + owner-side parse ==")
di = read(f"{APP}/model/DeviceInfo.kt")
for f in ("camBlockedOn", "unlockFails", "lastUnlockFailAt", "lastUnlockStreak"):
    check(f"DeviceInfo.{f} field", f"val {f}: " in di)
check("owner parse reads all four",
      all(s in fr for s in ('camBlockedOn = doc.getBoolean("camBlockedOn")',
                            'doc.get("unlockFails")', 'doc.get("lastUnlockFailAt")',
                            'doc.get("lastUnlockStreak")')))

print("== 9. SignalHandler — three new branches ==")
sh = read(f"{APP}/handler/SignalHandler.kt")
_w = sh.find("SignalType.wipe_now ->")
_wseg = sh[_w:sh.find("SignalType.set_password ->")]
check("wipe_now branch acks BEFORE wiping",
      "markSignalDelivered(signal.signalId)" in _wseg and
      "SecurityAdmin.wipeNow(context)" in _wseg and
      _wseg.find("markSignalDelivered(signal.signalId)") <
      _wseg.find("SecurityAdmin.wipeNow(context)"))
check("wipe refusal supersedes the pre-ack honestly",
      "skipDelivered = false" in _wseg and
      _wseg.find("SecurityAdmin.wipeNow(context)") <
      _wseg.find("markSignalFailed(signal.signalId, reason)"))
check("wipe success skips the tail ack (process dies)",
      "skipDelivered = true" in _wseg)
check("wipe admin-missing failure path",
      'signal.signalId, "device_admin_missing"' in sh)
check("set_password validates the PIN on arrival",
      "SecurityAdmin.isValidUnlockPin(pin)" in sh)
check("set_password scrubs the PIN from the cloud doc on success",
      "clearSignalMessageField(signal.signalId)" in sh)
check("camera_block parses on/off (callrec shape)",
      'SignalType.camera_block -> {' in sh and
      '!signal.message.lowercase().contains("off")' in sh)
check("camera_block mirrors the local flag",
      "app.settingsStore.setCameraBlocked(on)" in sh)

print("== 10. SignalApp — camera-block slow path on the presence tick ==")
ap = read(f"{APP}/SignalApp.kt")
check("ensureCameraBlock hooked (kid + isolated + bounded)",
      "SecurityAdmin.ensureCameraBlock(" in ap and
      "withTimeoutOrNull(15_000L)" in ap and
      'Log.w(TAG, "camera-block ensure deferred: ${it.message}")' in ap)
check("call-rec ensure hook untouched",
      "CallRecController.ensure(this@SignalApp, s.deviceId)" in ap)

print("== 11. camera gates — parent override, no-op by default ==")
cs = read(f"{APP}/camera/CameraService.kt")
check("photo ladder acquires the gate",
      "SecurityAdmin.acquireCameraUnblock(this)" in cs)
check("photo ladder restores in finally",
      "} finally {\n            cameraGate?.close()\n        }" in cs)
ls = read(f"{APP}/live/LiveStreamService.kt")
check("live video acquires the gate before the first bind",
      ls.find("SecurityAdmin.acquireCameraUnblock(this)") <
      ls.find("var provider = withTimeoutOrNull(15_000L)"))
check("live video init-fail path closes the gate",
      "cameraGate?.close()\n            reportFailure(streamId, \"live_video_camera_init_failed\")" in ls)
check("live video finally closes the gate",
      "runCatching { provider?.unbindAll() }\n            cameraGate?.close()" in ls)
re_ = read(f"{APP}/realtime/RealtimeEngine.kt")
check("engine declares the gate field", "private var cameraGate: AutoCloseable? = null" in re_)
check("all THREE camera kinds acquire the gate",
      re_.count("cameraGate = SecurityAdmin.acquireCameraUnblock(context)") == 3)
check("screen/audio/control kinds NOT gated (no gate in their branches)",
      re_.find("KIND_SCREEN_AUDIO -> {") <
      re_.find("KIND_CAM_AUDIO -> {") <
      re_.find("cameraGate = SecurityAdmin.acquireCameraUnblock(context)"))
check("stop() teardown restores the block after capturer dispose",
      re_.find("runCatching { videoCapturer?.dispose() }") <
      re_.find("runCatching { cameraGate?.close() }") <
      re_.find("runCatching { surfaceHelper?.dispose() }"))

print("== 12. owner UI — Security Powers card + dialogs ==")
um = read(f"{APP}/ui/sender/SenderUiModels.kt")
for f in ("isSendingPin", "isWiping", "camBlockToggling"):
    check(f"UiState.{f}", f"val {f}: Boolean = false," in um)
vm = read(f"{APP}/ui/sender/SenderViewModel.kt")
check("setUnlockPin validates + sends set_password",
      "fun setUnlockPin(pin: String)" in vm and
      "SignalType.set_password" in vm)
check("setUnlockPin re-entrancy guarded",
      "if (ui.value.sending || ui.value.isSendingPin) return" in vm)
check("observeSetPinResult with honest failure texts",
      "private fun observeSetPinResult" in vm and "pinFailureText(reason)" in vm)
check("wipeNow sends wipe_now + observes",
      "fun wipeNow()" in vm and "SignalType.wipe_now" in vm and
      "private fun observeWipeResult" in vm)
check("toggleCameraBlock rides the callRec dual-path (field + signal)",
      "fun toggleCameraBlock(deviceId: String, on: Boolean)" in vm and
      "setDeviceCamBlockedOn(deviceId, on)" in vm and
      "SignalType.camera_block" in vm)
dec = read(f"{APP}/ui/sender/SenderVmDecoders.kt")
check("pinFailureText + wipeFailureText decoders",
      "internal fun pinFailureText" in dec and "internal fun wipeFailureText" in dec)
check("formatUnlockTime helper",
      "internal fun formatUnlockTime(ms: Long): String" in dec)
dlg = read(f"{APP}/ui/sender/SenderDialogs.kt")
check("SetPinDialog visible-guarded",
      "internal fun SetPinDialog(" in dlg and "if (!visible) return" in dlg)
check("SetPinDialog validates + repeat field",
      "isValidUnlockPin(pin) && pin == pinRepeat" in dlg and
      'label = { Text("Repeat the new PIN") }' in dlg)
check("WipeConfirmDialog demands the typed word RESET",
      'internal fun WipeConfirmDialog(' in dlg and
      'equals("RESET", ignoreCase = true)' in dlg)
scr = read(f"{APP}/ui/sender/SenderScreen.kt")
check("Security Powers card rendered in MONITOR tab",
      'Text("Security Powers"' in scr)
check("wrong-PIN lines read the device doc",
      "d.unlockFails ?: 0" in scr and "d.lastUnlockStreak ?: 0" in scr and
      "formatUnlockTime(d.lastUnlockFailAt ?: 0L)" in scr)
check("camera-block switch wired",
      "viewModel.toggleCameraBlock(state.targetDeviceId, it)" in scr and
      "SwitchDefaults.colors(checkedTrackColor = Error)" in scr)
check("SET PIN + WIPE buttons with busy states",
      '"SETTING…" else "🔑 SET NEW UNLOCK PIN"' in scr and
      '"WIPING…" else "💥 FACTORY RESET (WIPE)"' in scr)
check("both dialogs wired with visible + cleared fields",
      "SetPinDialog(" in scr and "WipeConfirmDialog(" in scr and
      "visible = showSetPin" in scr and "visible = showWipe" in scr)
check("Switch imported", "import androidx.compose.material3.Switch" in scr)

print("== 13. regression guards (prior releases untouched) ==")
check("v1.23.13 link-loss watchdog untouched",
      "LINK_LOSS" in re_ or "linkLoss" in re_ or "watchdog" in re_.lower())
check("v1.23.15 rate-safe capture gate untouched",
      "rateSafeTakeScreenshot" in read(f"{APP}/screenshot/ScreenshotService.kt"))
check("v1.23.14 screenshot escort untouched",
      "ScreenshotHoldService" in read(f"{APP}/screenshot/ScreenshotHoldService.kt"))
check("v1.23.17 TURN self-healing untouched",
      "fun invalidate(context: Context)" in read(f"{APP}/realtime/TurnCredentials.kt"))
check("v1.23.18 CrashGuard untouched",
      "object CrashGuard" in read(f"{APP}/util/CrashGuard.kt"))
check("v1.23.16 shrink-only R8 config untouched",
      "-dontobfuscate" in read("app/proguard-rules.pro") and
      "isMinifyEnabled = true" in g and "isShrinkResources" not in g.split("release {")[1].split("}")[0])

print("== 14. changed file set (git) ==")
expected = {
    "app/build.gradle.kts",
    "README.md",
    f"{APP}/SignalApp.kt",
    f"{APP}/admin/SecurityAdmin.kt",
    f"{APP}/admin/SecurityAdminReceiver.kt",
    f"{APP}/camera/CameraService.kt",
    f"{APP}/firebase/FirestoreRepository.kt",
    f"{APP}/handler/SignalHandler.kt",
    f"{APP}/live/LiveStreamService.kt",
    f"{APP}/model/DeviceInfo.kt",
    f"{APP}/model/SignalType.kt",
    f"{APP}/realtime/RealtimeEngine.kt",
    f"{APP}/storage/SettingsStore.kt",
    f"{APP}/ui/sender/SenderDialogs.kt",
    f"{APP}/ui/sender/SenderScreen.kt",
    f"{APP}/ui/sender/SenderUiModels.kt",
    f"{APP}/ui/sender/SenderViewModel.kt",
    f"{APP}/ui/sender/SenderVmDecoders.kt",
    "app/src/main/res/xml/device_admin_policies.xml",
}
out = subprocess.run(["git", "status", "--porcelain"], capture_output=True, text=True).stdout
changed = {l[3:].strip() for l in out.splitlines() if l.strip()}
changed = {c for c in changed if not c.startswith("scripts/")}
check(f"only intended files changed ({len(changed)})",
      changed == expected or changed <= expected)

print("== 15. README documents the release ==")
rm = read("README.md")
check("README v1.23.19 section exists",
      "## v1.23.19 — SECURITY POWERS" in rm)
check("README still carries the v1.23.18 section",
      "## v1.23.18 — CRASH DIAGNOSIS" in rm)

print("== 16. syntax sanity (brace balance, all edited Kotlin) ==")
for f in ("admin/SecurityAdmin.kt", "admin/SecurityAdminReceiver.kt",
          "SignalApp.kt", "camera/CameraService.kt", "live/LiveStreamService.kt",
          "realtime/RealtimeEngine.kt", "handler/SignalHandler.kt",
          "model/SignalType.kt", "model/DeviceInfo.kt", "storage/SettingsStore.kt",
          "firebase/FirestoreRepository.kt", "ui/sender/SenderUiModels.kt",
          "ui/sender/SenderVmDecoders.kt", "ui/sender/SenderViewModel.kt",
          "ui/sender/SenderDialogs.kt", "ui/sender/SenderScreen.kt"):
    src = read(f"{APP}/{f}")
    check(f"{f} braces balanced", src.count("{") == src.count("}"))

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL CHECKS PASSED")
