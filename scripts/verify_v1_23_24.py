#!/usr/bin/env python3
"""verify_v1_23_24.py — structural verification of the v1.23.24 FULL
RESTORE release (owner request, 2026-11-07: "Tumi je app choto
korechhile. Oi chotortar dorkar nai. Tai shob kichhu phiriye ano...
age tumi post shonge shonge ektat-e-i phone jeger uthto kintu ekhon
jacche na ba connect hocche na").

What this release is: the v1.23.16 R8 shrink-only experiment is
RETIRED — isMinifyEnabled goes back to false, the release packaging
returns to the exact v1.23.15 shape (unminified, ~34 MB) that was live
when the owner says everything worked. ZERO Kotlin/manifest/rules/
dependency changes: every feature v1.23.16..v1.23.23 rides along
byte-identical. This script proves: (1) the version pins; (2) the
minify-off restore really landed in the RELEASE buildType; (3) the
proguard contract survives for any future re-flip; (4) ZERO source
diff vs the v1.23.23 commit; (5) every prior-release feature marker
still present; (6) README.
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
check("versionCode = 140", "versionCode = 140" in g)
check('versionName = "1.23.24"', 'versionName = "1.23.24"' in g)
check("changelog comment names the v1.23.24 FULL RESTORE",
      "v1.23.24 FULL RESTORE" in g)
check("changelog quotes the owner request (choto korechhile / phiriye ano)",
      "choto korechhile" in g and "phiriye ano" in g)
check("changelog quotes the wake regression verbatim",
      "jeger uthto kintu ekhon jacche na ba connect hocche na" in g)
check("no stale 139 / 1.23.23 version pins",
      "versionCode = 139" not in g and 'versionName = "1.23.23"' not in g)

print("== 2. THE RESTORE — minify OFF in the release buildType ==")
# Extract the buildTypes { release { ... } } region only (the debug
# buildType also carries isMinifyEnabled = false — that one is NOT proof).
m = re.search(r"buildTypes\s*\{.*?release\s*\{(.*?)debug\s*\{", g, re.S)
check("buildTypes release region found", m is not None)
if m:
    rel = m.group(1)
    check("release isMinifyEnabled = false (THE RESTORE)",
          "isMinifyEnabled = false" in rel)
    check("no isMinifyEnabled = true anywhere in the file",
          "isMinifyEnabled = true" not in g)
    check("isShrinkResources stays false", "isShrinkResources = false" in rel)
    check("proguardFiles contract retained (optimize default + rules file)",
          'getDefaultProguardFile("proguard-android-optimize.txt")' in rel and
          '"proguard-rules.pro"' in rel)
    check("release comment documents the FULL RESTORE",
          "minify is OFF AGAIN" in rel)
    check("release comment names the v1.22.7 call it restores",
          "Reliability beats 13 MB" in rel)
    check("release comment says packaging is EXACTLY v1.23.15's",
          "EXACTLY v1.23.15" in rel)
check("bottom Crashlytics comment refreshed (no 'minify is ON' claim left)",
      "refreshed v1.23.16: minify is ON" not in g and
      "refreshed v1.23.24: minify is OFF AGAIN" in g)

print("== 3. proguard-rules.pro — the future contract survives ==")
p = read("app/proguard-rules.pro")
check("header states the FULL RESTORE (minify OFF again)",
      "v1.23.24 FULL RESTORE" in p and "MINIFY IS OFF AGAIN" in p)
check("-dontobfuscate kept", "-dontobfuscate" in p)
check("-dontoptimize kept", "-dontoptimize" in p)
check("our package blanket-kept rule kept",
      "-keep class com.signal.receiver.** { *; }" in p)
check("readable-stack attributes kept",
      "-keepattributes SourceFile,LineNumberTable" in p)
check("WebRTC JNI blanket kept", "-keep class org.webrtc.** { *; }" in p)
check("osmdroid blanket kept", "-keep class org.osmdroid.** { *; }" in p)
check("reflective WorkManager workers kept",
      "-keep class * extends androidx.work.ListenableWorker" in p)
check("kotlinx.serialization keeps kept",
      "-keep,includedescriptorclasses class com.signal.receiver.**$$serializer { *; }" in p)
check("serializable models kept", "-keep class com.signal.receiver.model.** { *; }" in p)

print("== 4. ZERO source diff vs the v1.23.23 commit ==")
diff = subprocess.run(
    ["git", "diff", "--name-only", "92afdd2", "--", "app/src", "firestore-rules",
     "cloudflare-backend", "vercel-backend", ".github", "app/google-services.json"],
    capture_output=True, text=True).stdout.strip()
check("no Kotlin / manifest / rules / backend / workflow changes",
      diff == "")
if diff:
    print("    changed:", diff.replace("\n", ", "))
tracked = subprocess.run(
    ["git", "status", "--porcelain", "--", "app/src", "firestore-rules",
     "cloudflare-backend", "vercel-backend", ".github"],
    capture_output=True, text=True).stdout.strip()
check("no untracked/modified source files either", tracked == "")
if tracked:
    print("    dirty:", tracked.replace("\n", ", "))

print("== 5. prior-release feature markers (all ride along) ==")
vm = read(f"{APP}/ui/power/PowerViewModel.kt")
check("v1.23.23 ack-follow result text intact",
      'resultText = "Sent — waiting for that phone to confirm…"' in vm)
check("v1.23.23 reason translator intact",
      "fun powerReasonText" in vm and
      "Device admin is OFF on that phone" in vm)
pc = read(f"{APP}/ui/power/PowerConsoleScreen.kt")
check("v1.23.23 ADMIN HEALTH card intact",
      "private fun AdminHealthCard(picked: DeviceInfo?)" in pc and
      "DEVICE ADMIN IS OFF on that phone" in pc)
ap = read(f"{APP}/admin/AdminPowers.kt")
check("v1.23.23 powerErr writer intact",
      "reportErr(app, deviceId, reason)" in ap and
      "mergePowerErr" in read(f"{APP}/firebase/FirestoreRepository.kt"))
check("v1.23.22 unlock replay surface intact",
      "UnlockGestureStore" in subprocess.run(
          ["grep", "-rl", "UnlockGestureStore", f"{APP}"],
          capture_output=True, text=True).stdout)
scr = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("v1.23.22 REC UNLOCK hooks intact",
      "startRecording" in scr and "pinGuide" in scr)
sec = read(f"{APP}/admin/SecurityAdmin.kt")
check("v1.23.19 SecurityAdmin toolbox intact",
      "fun wipeNow" in sec and "fun setUnlockPassword" in sec and
      "fun applyCameraBlock" in sec)
check("v1.23.20 owner-session power intact",
      "acquireSessionPower" in read(f"{APP}/realtime/RealtimeClient.kt"))
check("v1.23.20 kid WifiLock intact",
      "WifiLock" in read(f"{APP}/realtime/RealtimeService.kt"))
check("v1.23.18 CrashGuard intact",
      "breadcrumb" in read(f"{APP}/util/CrashGuard.kt").lower())
check("v1.23.17 TURN self-healing intact",
      "fun invalidate(context: Context)" in
      read(f"{APP}/realtime/TurnCredentials.kt"))
check("v1.23.15 capture gate intact",
      "rateSafeTakeScreenshot" in read(f"{APP}/screenshot/ScreenshotService.kt"))
check("v1.23.13 link-loss watchdog intact",
      "RT_LINK_LOSS_GRACE_MS" in read(f"{APP}/util/Constants.kt"))
sh = read(f"{APP}/handler/SignalHandler.kt")
check("control protocol unchanged (admin_power handler shape)",
      'SignalType.admin_power -> {' in sh and
      "AdminPowers.applyOne(context, key, value)" in sh)
check("wipe/lock/password handlers unchanged",
      'SignalType.wipe_now -> {' in sh and
      'SignalType.lock_now -> {' in sh and
      'SignalType.set_password -> {' in sh)
mf = read("app/src/main/AndroidManifest.xml")
check("manifest unchanged (WRITE_SETTINGS + 32 uses-permission)",
      "android.permission.WRITE_SETTINGS" in mf and
      mf.count("<uses-permission") == 32)
kid_mf = read("app/src/kid/AndroidManifest.xml")
check("kid overlay manifest untouched", "versionNameSuffix" not in kid_mf)

print("== 6. README ==")
rd = read("README.md")
check("v1.23.24 section sits at the top of the release history",
      rd.index("## v1.23.24") < rd.index("## v1.23.23"))
check("README names the owner request",
      "choto korechhile" in rd and "phiriye ano" in rd)
check("README states what the restore is (minify off, ~34 MB)",
      "isMinifyEnabled" in rd and "~34 MB" in rd)
check("README states the zero-change scope",
      "zero kotlin source" in rd.lower())
check("README explains the wake-path retest after updating",
      "re-test the wake path" in rd)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
