#!/usr/bin/env python3
"""v1.23.46 structural verification — the full-project audit's 12 HIGH
findings, each proven present (or intentionally absent) in the tree.

Every check reads the REAL file content; no marker files, no stubs."""
import re
import subprocess
import sys

BASE = "/home/z/my-project/signal-alarm-app/"
FAILS = []
PASSES = 0


def check(name, cond, detail=""):
    global PASSES
    if cond:
        PASSES += 1
        print(f"  [PASS] {name}")
    else:
        FAILS.append(name)
        print(f"  [FAIL] {name} {detail}")


def read(path):
    with open(BASE + path, encoding="utf-8") as f:
        return f.read()


def count(path, needle):
    return read(path).count(needle)


print("== 1. version pins ==")
bg = read("app/build.gradle.kts")
check("versionCode = 164", "versionCode = 164" in bg)
check('versionName = "1.23.46"', 'versionName = "1.23.46"' in bg)

print("== 2. F-08 CallRecController stop order ==")
c = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecController.kt")
stop_body = c[c.index("fun stop()"):]
check("stop() calls endCurrentRecording BEFORE the context clears",
      stop_body.index("endCurrentRecording()") <
      stop_body.index("appContext = null"))
end_start = c.index("private fun endCurrentRecording")
end_body = c[end_start: c.index("private fun sendStopIntent")]
check("endCurrentRecording has no appContext ?: return guard",
      "val ctx = appContext ?: return" not in end_body)

print("== 3. F-07 RealtimeClient teardown CAS ==")
r = read("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt")
check("teardownOnce AtomicBoolean field", "teardownOnce = java.util.concurrent.atomic.AtomicBoolean(false)" in r)
check("CAS gate in teardown()",
      "if (!teardownOnce.compareAndSet(false, true)) return" in r)
check("old check-then-set gone", "if (tornDown) return\n        tornDown = true" not in r)

print("== 4. F-09 peek OOM guards ==")
s = read("app/src/main/java/com/signal/receiver/ui/sender/SenderFileManager.kt")
peek = s[s.index("private fun collectPeekChunks"):]
check("peek rejects chunks > FILE_DOWNLOAD_MAX_CHUNKS",
      "done.chunks > FileTransfer.FILE_DOWNLOAD_MAX_CHUNKS" in peek)
assembled_at = peek.index("val assembled = kotlinx.coroutines.withContext(Dispatchers.IO) {")
check("peek settle-check precedes the expectation list",
      peek.index("if (!settled) return@withContext null") <
      peek.index("(0 until done.chunks).map"))

print("== 5. F-11 AlarmAudioManager generation ==")
a = read("app/src/main/java/com/signal/receiver/alarm/AlarmAudioManager.kt")
check("generation field", "@Volatile private var generation = 0" in a)
check("playWith takes myGen", "private fun playWith(uri: Uri, myGen: Int)" in a)
check("superseded player self-releases", "if (myGen != generation) {" in a)
check("error listener attaches before prepare (order)",
      a.index("mp.setOnErrorListener") < a.index("mp.prepare()"))
check("stopInternal bumps generation",
      "stopInternal" in a and
      a[a.index("private fun stopInternal()"):][:400].contains if False else
      "generation++" in a[a.index("private fun stopInternal()"):][:400])
check("fallback tone generation-gated",
      "if (myGen != 0 && myGen == generation) fallbackTone()" in a)

print("== 6. F-05 placebo settings removed ==")
ss = read("app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt")
check("Alarm Volume slider card gone", "Alarm Volume (" not in ss)
check("Full-Screen Message toggle gone", 'ToggleRow("Full-Screen Message"' not in ss)
check("Default Signal Behavior card gone", '"Default Signal Behavior"' not in ss)
svm = read("app/src/main/java/com/signal/receiver/ui/settings/SettingsViewModel.kt")
check("VM fields gone", "fullscreenMessageEnabled" not in svm and "defaultBehavior" not in svm)
st = read("app/src/main/java/com/signal/receiver/storage/SettingsStore.kt")
check("setters gone (no function definitions)",
      "fun setFullscreenMessageEnabled" not in st and "fun setDefaultBehavior" not in st)
check("model fields gone",
      "val fullscreenMessageEnabled" not in st and "val defaultBehavior" not in st)

print("== 7. F-12 CI account-wide token refusal ==")
w = read(".github/workflows/deploy-backends.yml")
check("no MINT_TOKEN fallback from CLOUDFLARE_API_TOKEN",
      'MINT_TOKEN="$(printf \'%s\' "$CLOUDFLARE_API_TOKEN"' not in w)
check("loud exit 1 on missing/rejected dedicated token",
      w.count("::error::CF_TURN_TOKEN") >= 2 and "exit 1" in w)

print("== 8. F-10 device-switch reset ==")
sv = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
settarget = sv[sv.index("fun setTargetDeviceId"):]
for field in ["frontImageBase64 = null", "usageApps = emptyList()",
              "callEntries = emptyList()", "targetLat = null",
              "files = FileBrowserUiState()", "filePeek = FilePeekUiState()"]:
    check(f"setTargetDeviceId resets {field.split(' =')[0]}", field in settarget)
check("no-op when target unchanged", "if (cur.targetDeviceId == v)" in settarget)

print("== 9. F-03 gesture store sealed ==")
u = read("app/src/main/java/com/signal/receiver/ui/control/UnlockGestureStore.kt")
check("wrap alias", '"unlock_gesture_wrap"' in u)
check("save seals", "PendingAudioCrypto.sealBytes(plain, WRAP_ALIAS)" in u)
check("read is envelope-aware", "readGestureFile" in u and "openBytes" in u)
check("legacy migration re-seals", "wasLegacy" in u)

print("== 10. F-04/F-25 PIN sealing ==")
fr = read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
check("sendSetPinSignal exists", "suspend fun sendSetPinSignal" in fr)
check("rsa1 wire prefix", '"rsa1:" + com.signal.receiver.firebase.AccountLinker.encryptStringForDevice' in fr)
al = read("app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt")
check("generic RSA seal", "fun encryptStringForDevice" in al)
check("generic RSA open", "fun decryptStringWithLocalKey" in al)
sh = read("app/src/main/java/com/signal/receiver/handler/SignalHandler.kt")
sp = sh[sh.index("SignalType.set_password ->"):]
check("kid decrypts rsa1", 'startsWith("rsa1:")' in sp)
check("decrypt failure is terminal + scrubbed", "password_decrypt_failed" in sp)
check("scrub on password_invalid",
      re.search(r'password_invalid[\s\S]{0,120}scrubPinFromDoc\(\)', sp) is not None)
check("scrub on device_admin_missing", "device_admin_missing" in sp)
pw = read("app/src/main/java/com/signal/receiver/ui/power/PowerViewModel.kt")
check("PowerViewModel uses sendSetPinSignal", "sendSetPinSignal" in pw)
check("SenderViewModel uses sendSetPinSignal", "sendSetPinSignal" in sv)

print("== 11. F-06 location + breadcrumbs sealed ==")
check("updateLocation writes locEnc", '"locEnc", PayloadCrypto.encryptToPayload' in fr)
check("updateLocation drops plaintext coords", '"locationLat", lat' not in fr)
check("getDeviceLocation prefers locEnc", 'getString("locEnc")' in fr)
check("legacy locationLat fallback kept", 'getDouble("locationLat")' in fr)
br = read("app/src/main/java/com/signal/receiver/location/Breadcrumbs.kt")
check("crumbs sealed", '"crumbsEnc", sealed' in br)
check("no plaintext crumbs write", 'update("crumbs",' not in br)
check("encodeCrumbsEnc + parseCrumbsEnc", "fun encodeCrumbsEnc" in br and "fun parseCrumbsEnc" in br)
check("getDevices prefers crumbsEnc", 'parseCrumbsEnc(doc.getString("crumbsEnc"))' in fr)

print("== 12. F-01/F-15 crypto hardening ==")
pc = read("app/src/main/java/com/signal/receiver/util/PayloadCrypto.kt")
check("PBKDF2 600k", "PBKDF2_ITERATIONS = 600_000" in pc)
check("pre600 twin fields + setter", "setPre600Twins" in pc)
check("decodeV2 chain includes pre600 twins",
      "derivedKey, pre600Primary, pre600Legacy, legacyDerivedKey, legacyKey()" in pc)
check("awaitRealKey bounded wait", "suspend fun awaitRealKey" in pc)
check("enc1 warning via android.util.Log",
      'runCatching { android.util.Log.w("PayloadCrypto", msg) }' in pc)
fg = read("app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt")
check("sign-in stashes pre600 twins", "setMediaKeyPre600B64" in fg)
check("signOut clears all four key slots",
      fg[fg.index("suspend fun signOut()"):][:600].count("setMediaKey") >= 4)
check("signOut clears memory twins", "setPre600Twins(null, null)" in fg)
stt = read("app/src/main/java/com/signal/receiver/storage/SettingsStore.kt")
check("sealed DataStore slots", "MEDIA_KEY_ENC" in stt and "sealKey" in stt)
check("plaintext twin removal on sealed write", "it.remove(Keys.MEDIA_KEY)" in stt)
sa = read("app/src/main/java/com/signal/receiver/SignalApp.kt")
check("startup restores pre600 twins", "setPre600Twins(" in sa)
pac = read("app/src/main/java/com/signal/receiver/audio/PendingAudioCrypto.kt")
check("byte-level seal/open", "fun sealBytes(" in pac and "fun openBytes(" in pac)

print("== 13. F-02 kid-role send rejection ==")
check("sendSignal rejects kid role",
      'if (kidRole) error("kid-role sessions cannot send owner commands")' in fr)
check("sendAccountLinkSignal rejects kid role",
      'if (kidRoleLink) error("kid-role sessions cannot send owner commands")' in fr)

print("== 14. F-01 capture writers await the key ==")
for marker in ["updateSignalAudio", "updateSignalImages", "updateSignalPhoto",
               "updateSignalScreenshot"]:
    idx = fr.index(marker)
    body = fr[idx: idx + 2000]
    check(f"{marker} awaits a real key", "awaitRealKey()" in body)

print("== 15. tests + workflow syntax ==")
pt = read("app/src/test/java/com/signal/receiver/util/PayloadCryptoTest.kt")
check("pre600 twin tests", "F-15 old enc2 blobs still decode via the pre600 twins" in pt)
r = subprocess.run(["python3", "/home/z/my-project/scripts/sanity_v1_23_46.py"],
                   capture_output=True, text=True)
check("brace balance all edited files", "ALL PASS" in r.stdout, r.stdout[-200:])

print()
print(f"RESULT: {PASSES} passed, {len(FAILS)} failed")
if FAILS:
    for f in FAILS:
        print("  FAILED:", f)
    sys.exit(1)
print("verify_v1_23_46: ALL PASS")
