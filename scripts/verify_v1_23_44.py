#!/usr/bin/env python3
"""verify_v1_23_44.py — structural verification of the v1.23.44 TRIO AUDIT
release (alarm / snapshot / screenshot line-by-line, all 11 findings fixed,
plus the twice-approved K-1~K-4 kid-chain fixes and the CHANGELOG backfill
of v1.23.40-43)."""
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


def brace_balance_ok(src):
    """Crude sanity: braces/parens/brackets balance outside comments+strings."""
    depth_b = depth_p = depth_s = 0
    in_line_comment = in_block_comment = in_string = in_char = False
    prev = ""
    for ch in src:
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
        elif in_block_comment:
            if prev == "*" and ch == "/":
                in_block_comment = False
        elif in_string:
            if ch == '"' and prev != "\\":
                in_string = False
        elif in_char:
            if ch == "'" and prev != "\\":
                in_char = False
        else:
            if prev == "/" and ch == "/":
                in_line_comment = True
            elif prev == "/" and ch == "*":
                in_block_comment = True
            elif ch == '"':
                in_string = True
            elif ch == "'":
                in_char = True
            elif ch == "{":
                depth_b += 1
            elif ch == "}":
                depth_b -= 1
            elif ch == "(":
                depth_p += 1
            elif ch == ")":
                depth_p -= 1
            elif ch == "[":
                depth_s += 1
            elif ch == "]":
                depth_s -= 1
        prev = ch
    return depth_b == 0 and depth_p == 0 and depth_s == 0


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version + changelog ==")
g = read("app/build.gradle.kts")
check("versionCode = 162", "versionCode = 162" in g)
check('versionName = "1.23.44"', 'versionName = "1.23.44"' in g)
check("no stale 161 / 1.23.43 pins",
      "versionCode = 161" not in g and 'versionName = "1.23.43"' not in g)
ch = read("docs/CHANGELOG.md")
check("CHANGELOG has the v1.23.44 entry",
      "## v1.23.44 — THE TRIO AUDIT" in ch)
for v in ("v1.23.43 — THE ALL-SITUATIONS REALTIME AUDIT",
          "v1.23.42 — THE UNDEFEATABLE SIREN",
          "v1.23.41 — THE KID-PROGRESS DEADLINE",
          "v1.23.40 — THE ONE-SHOT WAKE NUDGE LADDER"):
    check(f"CHANGELOG backfill: {v.split(' — ')[0]}", v in ch)

print("== 2. AL-1: pending-stop latch arms only when it can bite ==")
ae = read(f"{APP}/alarm/AlarmEngine.kt")
asvc = read(f"{APP}/alarm/AlarmService.kt")
arc = read(f"{APP}/receiver/AlarmActionReceiver.kt")
check("engine stamps START dispatches (startForSignal + startForTest)",
      ae.count("AlarmService.noteStartDispatch()") == 2)
check("receiver stamps forwarded START (snooze re-fire) + startTest",
      arc.count("AlarmService.noteStartDispatch()") == 2)
check("service declares noteStartDispatch + RECENT_START_DISPATCH_MS = 15 s",
      "fun noteStartDispatch()" in asvc and
      "RECENT_START_DISPATCH_MS = 15_000L" in asvc)
check("notePendingStop early-returns when nothing runs / nothing in flight",
      re.search(
          r"fun notePendingStop\(\) \{\s*"
          r"if \(!isRunning\(\) &&\s*"
          r"SystemClock\.elapsedRealtime\(\) - lastStartDispatchAtMs >\s*"
          r"RECENT_START_DISPATCH_MS\s*\)\s*\{\s*return\s*\}",
          asvc) is not None)
check("H-11 consumePendingStop scoping untouched",
      "fun consumePendingStop(startingSignalId: String?): Boolean" in asvc and
      "PENDING_STOP_FRESH_MS = 10_000L" in asvc)

print("== 3. AL-2: orphaned startJob + post-suspension re-checks ==")
check("cancel-before-relaunch of startJob",
      "startJob?.cancel()\n        startJob = null\n        startJob = lifecycleScope.launch" in asvc)
check("audio.start re-checks _running after the suspension window",
      "if (!_running.value) return@withContext" in asvc)
check("vibration guarded by _running too",
      "if (_running.value) vibration.start(settings.vibrationEnabled)" in asvc)

print("== 4. AL-3: TEST marker survives the receiver hop ==")
check("forwardToService copies EXTRA_TEST",
      "if (source.getBooleanExtra(Constants.EXTRA_TEST, false)) {" in arc)
check("no startTest without its TEST marker",
      "putExtra(Constants.EXTRA_TEST, true)" in arc)

print("== 5. AL-4: fallback siren cadence ==")
aam = read(f"{APP}/alarm/AlarmAudioManager.kt")
check("TONE_REPEAT_MS = 1 s + TONE_BURST_MS = 600",
      "TONE_REPEAT_MS = 1_000L" in aam and "TONE_BURST_MS = 600" in aam)
check("burst bounded by TONE_BURST_MS, not the old 30 s",
      "tg.startTone(ToneGenerator.TONE_PROP_BEEP, TONE_BURST_MS)" in aam and
      "startTone(ToneGenerator.TONE_PROP_BEEP, 30_000)" not in aam)

print("== 6. AL-5: cold-service snooze payload ==")
check("engine snooze carries the payload",
      "fun snooze(payload: Intent? = null)" in ae and
      "payload?.getStringExtra(key)?.let { putExtra(key, it) }" in ae)
check("service passes the intent into snoozeAlarm",
      "snoozeAlarm(intent)" in asvc and
      "private fun snoozeAlarm(snoozeIntent: Intent? = null)" in asvc)
check("signalFromSnoozeExtras declared + wired",
      "private fun signalFromSnoozeExtras(intent: Intent?): Signal?" in asvc and
      "val sig = warm ?: signalFromSnoozeExtras(snoozeIntent)" in asvc)
check("cold path derives isTest from the payload, warm path from currentIsTest",
      "val isTest = if (warm != null) currentIsTest" in asvc)
check("activity hands its intent to the engine",
      "alarmEngine.snooze(intent)" in read(f"{APP}/ui/alarm/AlarmActivity.kt"))

print("== 7. AL-6: kid stop button Bengali ==")
check('kid stop label is Bengali',
      'isKidStop -> "■ অ্যালার্ম বন্ধ করুন"' in read(f"{APP}/ui/alarm/AlarmActivity.kt"))

print("== 8. SS-1: markSignalDelivered read-first ==")
fr = read(f"{APP}/firebase/FirestoreRepository.kt")
check("bounded pre-read of current status",
      "val current = withTimeoutOrNull(8_000L)" in fr)
check("terminal set = failed/stopped/expired/delivered",
      'SignalStatus.failed.name.lowercase(),' in fr and
      'SignalStatus.expired.name.lowercase(),' in fr)
check("terminal or unreadable skips the write",
      "if (current == null || current.lowercase() in terminal)" in fr and
      "return@runCatching" in fr)

print("== 9. SS-2: live-frame failure paths reset dimWake ==")
ss = read(f"{APP}/screenshot/ScreenshotService.kt")
check("onFailure resets dimWakeActive",
      'dimWakeActive.value = false\n                        Log.w(TAG, "live-screen takeScreenshot failed' in ss)
check("catch(t) path resets too",
      'dimWakeActive.value = false\n                Log.e(TAG, "live-screen takeScreenshot threw' in ss)

print("== 10. SN-1: photo + audio ceilings get the screenshot ladder ==")
scc = read(f"{APP}/ui/sender/SenderCaptureController.kt")
check("deliverPhotos declared BEFORE the LIVE listener call site",
      scc.index("suspend fun deliverPhotos(front: String?, back: String?)") <
      scc.index('deliverPhotos(images["front"], images["back"])'))
check("photo ceiling: last-chance read + channel kick",
      "photo ceiling fired with nothing heard" in scc and
      scc.count("RealtimeSignaling.kickChannel()") >= 3)
check("photo ceiling: photoSetComplete honest verdict (x2: pre-nudge + per-round)",
      scc.count("once?.photoSetComplete == true") == 2)
check("photo ceiling: wake-nudge rounds re-read and deliver",
      'deliverPhotos(front, back)' in scc and
      scc.count("FileTransfer.NUDGE_MAX_SENDS") >= 4)
check("deliverAudio declared BEFORE its call sites",
      scc.index("suspend fun deliverAudio(base64: String)") <
      scc.index("if (base64 != null) deliverAudio(base64)"))
check("audio ceiling: last-chance read + kick + nudges",
      "audio ceiling fired with nothing heard" in scc and
      "deliverAudio(a64)" in scc)
check("SignalResultOnce carries photo/audio/marker fields",
      all(f in fr for f in (
          "val frontImageBase64: String?",
          "val backImageBase64: String?",
          "val audioBase64: String?",
          "val photoSetComplete: Boolean",
          "val frontPhotoError: String?",
          "val backPhotoError: String?",
      )))
check("readSignalResultOnce populates them",
      'snap.getString("frontImageBase64")' in fr and
      'snap.getBoolean("photoSetComplete") == true' in fr and
      'snap.getString("audioBase64")' in fr)

print("== 11. SN-2: past-the-floor dimension ladder ==")
cs = read(f"{APP}/camera/CameraService.kt")
check("bounded 0.85x rounds while over cap",
      "while (out.size > MAX_RAW_BYTES && round < 6)" in cs and
      "Bitmap.createScaledBitmap(bmp, w, h, true)" in cs)
check("re-encode at floor quality on the smaller frame",
      "scaled.compress(Bitmap.CompressFormat.JPEG, 25, bos)" in cs)

print("== 12. CS-1: wake lock 480 s ==")
check("acquire(480_000L)", "acquire(480_000L)" in cs and "acquire(300_000L)" not in cs)

print("== 13. K-1/K-3: silent system deny is not a human refusal ==")
npc = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("silentDenyPossible field on the step type",
      "val silentDenyPossible: Boolean = false," in npc)
check("location_background: silentDenyPossible on Android 11+",
      "silentDenyPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R" in npc)
check("storage_files: silentDenyPossible on Android 13+",
      "silentDenyPossible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU" in npc)
check("popup-only mode skips instead of halting",
      "popupsOnly && step.silentDenyPossible -> advancePast(step)" in npc)

print("== 14. K-2: optional steps after the critical dialogs ==")
check("battery / device_admin come BEFORE storage_files / local_network",
      npc.index('key = "battery"') < npc.index('key = "storage_files"') and
      npc.index('key = "device_admin"') < npc.index('key = "storage_files"') and
      npc.index('key = "device_admin"') < npc.index('key = KEY_LOCAL_NETWORK'))
check("storage/local-network no longer precede the system dialogs",
      npc.index('key = "storage_files"') > npc.index('key = "device_admin"'))

print("== 15. K-4: watchdog dialog Bengali ==")
ma = read(f"{APP}/MainActivity.kt")
check('title "পারমিশন বন্ধ আছে"', 'setTitle("পারমিশন বন্ধ আছে")' in ma)
check('buttons "চালু করুন" / "পরে"',
      'setPositiveButton("চালু করুন")' in ma and 'setNegativeButton("পরে", null)' in ma)
check("permission names translated",
      'Manifest.permission.CAMERA -> "ক্যামেরা"' in ma and
      'Manifest.permission.ACCESS_FINE_LOCATION -> "লোকেশন"' in ma)

print("== 16. crude syntax sanity (brace/paren/bracket balance) ==")
for path in [
    f"{APP}/alarm/AlarmEngine.kt",
    f"{APP}/alarm/AlarmService.kt",
    f"{APP}/alarm/AlarmAudioManager.kt",
    f"{APP}/receiver/AlarmActionReceiver.kt",
    f"{APP}/ui/alarm/AlarmActivity.kt",
    f"{APP}/firebase/FirestoreRepository.kt",
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/camera/CameraService.kt",
    f"{APP}/ui/sender/SenderCaptureController.kt",
    f"{APP}/ui/kid/NativePermissionChain.kt",
    f"{APP}/MainActivity.kt",
]:
    check(f"balanced: {path.split('/')[-1]}", brace_balance_ok(read(path)))

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS — v1.23.44 structure verified.")
