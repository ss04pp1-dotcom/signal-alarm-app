#!/usr/bin/env python3
"""verify_v1_23_16.py — structural verification of the v1.23.16 APK
slim-down release (R8 shrink-only, zero feature change).

Owner request (2026-11-06): "app er shob feature akdom okhunno rekhe app
kete soto kora jabe? tobe kono feature e shamanno poriman shomosha houya
jabe na" — shrink the APK, touch no feature. The whole release is a
packaging change: minify ON as SHRINK-ONLY (-dontobfuscate, optimizer off,
our package blanket-kept, shrinkResources off). No Kotlin source, no
manifest, no dependency may change — this script proves exactly that.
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
check("versionCode = 132", "versionCode = 132" in g)
check('versionName = "1.23.16"', 'versionName = "1.23.16"' in g)
check("changelog comment mentions v1.23.16 slim-down",
      "v1.23.16: APK SLIM-DOWN, ZERO FEATURE CHANGE" in g)
check("top note says SHRINK-ONLY", "v1.23.16: minify is ON" in g)

print("== 2. release buildType: shrink-only R8 ==")
g = read("app/build.gradle.kts")
p = read("app/proguard-rules.pro")
check("isMinifyEnabled = true (release)", "isMinifyEnabled = true" in g)
check("isShrinkResources = false (nothing to win in res/)",
      "isShrinkResources = false" in g)
check("optimize default (AGP 9.4 requirement) + -dontoptimize pinned",
      'getDefaultProguardFile("proguard-android-optimize.txt")' in g
      and "-dontoptimize" in p)
check("rejected non-optimizing default NOT used",
      'getDefaultProguardFile("proguard-android.txt")' not in g)
check("debug buildType untouched (minify off)",
      g.count("isMinifyEnabled = false") >= 1)
check("both flavors still exist (create full + kid)",
      'create("full")' in g and 'create("kid")' in g)
check("install universality untouched (both arm ABIs)",
      'abiFilters += listOf("arm64-v8a", "armeabi-v7a")' in g)
check("Crashlytics mapping-upload no-op block intact",
      "uploadCrashlyticsMappingFile" in g and "onlyIf { false }" in g)

print("== 3. proguard-rules.pro: the shrink-only contract ==")
# (p already read in section 2 — the AGP 9.4 check there needs -dontoptimize)
# only ACTIVE rules count for the negative checks — the header comments
# deliberately QUOTE the old blanket rules as history.
p_active = "\n".join(l for l in p.split("\n") if not l.lstrip().startswith("#"))
check("-dontobfuscate (no renaming, ever)", "-dontobfuscate" in p)
check("readable stacks (SourceFile,LineNumberTable)",
      "-keepattributes SourceFile,LineNumberTable" in p)
check("blanket keep of our whole package",
      "-keep class com.signal.receiver.** { *; }" in p)
check("WebRTC JNI blanket keep (realtime pipeline)",
      "-keep class org.webrtc.** { *; }" in p)
check("osmdroid blanket keep (map reflection)",
      "-keep class org.osmdroid.** { *; }" in p)
check("reflective WorkManager workers keep",
      "-keep class * extends androidx.work.ListenableWorker" in p)
check("kotlinx.serialization serializer keeps",
      "$$serializer" in p and "KSerializer serializer(...)" in p)
check("serializable models keep", "-keep class com.signal.receiver.model.** { *; }" in p)
check("no blanket firebase/gms keeps resurrected (active rules)",
      "-keep class com.google.firebase.**" not in p_active
      and "-keep class com.google.android.gms.**" not in p_active)
check("no blanket compose keep resurrected (active rules)",
      "-keep class androidx.compose.**" not in p_active)

print("== 4. ZERO feature change: v1.23.15 code intact ==")
sc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("v1.23.15 rate-safe capture gate still in source",
      "MIN_SHOT_SPACING_MS = 400L" in sc and "rateSafeTakeScreenshot" in sc)
check("v1.23.15 upload budget 25 s + 10 s still in source",
      "if (uploadAttempt == 1) 25_000L else 10_000L" in sc)
sh = read(f"{APP}/screenshot/ScreenshotHoldService.kt")
check("v1.23.14 escort still in source", "ESCORT_MS = 90_000L" in sh)
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("v1.23.13 link-loss watchdog still in source",
      "private fun armLinkLossDeadline()" in rc)
co = read(f"{APP}/util/Constants.kt")
check("kick floor + cadence untouched",
      "RT_SCREEN_KICK_MIN_GAP_MS = 400L" in co
      and "RT_SCREEN_FRAME_INTERVAL_MS = 550L" in co)

print("== 5. nothing else changed (git) ==")
out = subprocess.run(["git", "status", "--porcelain"],
                     capture_output=True, text=True).stdout.strip()
files = [l.split()[-1] for l in out.splitlines()] if out else []
expected = {
    "README.md",
    "app/build.gradle.kts",
    "app/proguard-rules.pro",
    "scripts/verify_v1_23_16.py",
    "scripts/check_apk_v1_23_16.py",
}
check(f"only intended files changed ({len(files)}): {sorted(files)}",
      set(files) <= expected)
kt_changes = [f for f in files if f.endswith((".kt", ".xml"))
              and f.startswith("app/src")]
check("ZERO Kotlin/manifest/resource changes", kt_changes == [])

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✔")
