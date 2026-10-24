#!/usr/bin/env python3
"""v1.21.9 pre-flight checks — snapshot photo FULL-POWER upgrade.

Upgrade summary (user: "is the CURRENT build taking photos at full power?
make it stronger"):
  1. Capture mode MINIMIZE_LATENCY -> MAXIMIZE_QUALITY (vendor HDR /
     noise-reduction still pipeline engaged).
  2. Delivered resolution cap 1280 px -> 1600 px (56% more pixels).
  3. JPEG quality loop start 65 -> 80.
  4. Per-photo raw budget 260 KB -> 330 KB (~440 KB base64). Two photos
     + fields ≈ 885 KB — inside Firestore's 1 MiB doc limit with ~160 KB
     margin.

Already full power (verified, untouched): sensor max 4:3 resolution at
capture, full FOV, back(2)+front(3) retry ladders, dim-wake layer-2,
conflict guards, per-shot timeout 10 s (worst-case dim-wake timing
unchanged — it is built from timeouts, not shot durations).

Checks: brace/paren balance on CameraService.kt + new symbols present +
old values gone + v1.21.4-v1.21.8 survivors intact + version bump.
"""
import sys

REPO = "/home/z/my-project/signal-alarm-app"

def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()

def balance(src, name):
    # strip line comments / strings (rough but effective for these files)
    out = []
    in_str = False
    in_lc = False
    prev = ""
    for ch in src:
        if in_lc:
            if ch == "\n":
                in_lc = False
                out.append(ch)
            continue
        if in_str:
            if ch == '"' and prev != '\\':
                in_str = False
            prev = ch
            continue
        if ch == '"':
            in_str = True
            prev = ch
            continue
        if ch == '/' and prev == '/':
            in_lc = True
            out.pop()
            prev = ch
            continue
        out.append(ch)
        prev = ch
    clean = "".join(out)
    problems = []
    for o, c in (("(", ")"), ("{", "}"), ("[", "]")):
        if clean.count(o) != clean.count(c):
            problems.append(f"{o}{c}: {clean.count(o)} vs {clean.count(c)}")
    if problems:
        print(f"FAIL {name}: unbalanced {problems}")
        return False
    print(f"OK   {name}: braces/parens balanced")
    return True

def symbols(path, must_have, name):
    src = read(path)
    missing = [s for s in must_have if s not in src]
    if missing:
        print(f"FAIL {name}: missing {missing}")
        return False
    print(f"OK   {name}: all {len(must_have)} symbols present")
    return True

def absent(path, must_not_have, name):
    src = read(path)
    present = [s for s in must_not_have if s in src]
    if present:
        print(f"FAIL {name}: should NOT contain {present}")
        return False
    print(f"OK   {name}: none of the forbidden symbols present")
    return True

ok = True

cam = f"{REPO}/app/src/main/java/com/signal/receiver/camera/CameraService.kt"
dw = f"{REPO}/app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt"
ss = f"{REPO}/app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt"
gradle = f"{REPO}/app/build.gradle.kts"

ok &= balance(read(cam), "CameraService.kt")

# --- v1.21.9 full-power upgrade ---
ok &= symbols(cam, [
    "CAPTURE_MODE_MAXIMIZE_QUALITY",
    "v1.21.9: MAXIMIZE_QUALITY",
    "MAX_DIM_PX = 1600",
    "MAX_RAW_BYTES = 330_000",
    "var quality = 80",
    "v1.21.9: was 1280",
    "2 \u00d7 440 KB = 880 KB",
], "CameraService v1.21.9 full-power")

# forbidden: old low-power values must be gone
ok &= absent(cam, [
    "CAPTURE_MODE_MINIMIZE_LATENCY",
    "MAX_DIM_PX = 1280",
    "MAX_RAW_BYTES = 260_000",
    "var quality = 65",
], "CameraService old low-power values removed")

# --- survivors from v1.21.4-v1.21.8 must remain intact ---
ok &= symbols(cam, [
    "stopForReplacement",
    "camera_replaced_by_newer_command",
    "settleMs = if (hadLiveVideo || hadRtCamera) 1_200L else 0L",
    "captureLensWithRetries",
    "attempts = 2",   # back ladder
    "attempts = 3",   # front ladder
    "acquire(200_000L)",
    "screenWasOff",
    "uploadPhotoWithRetry",
    "markPhotoSetComplete",
], "CameraService v1.21.4-1.21.8 survivors")
ok &= symbols(dw, [
    "WATCH_SCREENSHOT", "isUp", "60_000L",
    "onAttachedToWindow",
], "DimWakeActivity survivors (wake ladder + caps)")
ok &= symbols(ss, [
    "lockDisplayAfterCapture(wokeIt)",
    "SCREEN_DIM_WAKE_LOCK",
    "holdUploadAwake",
], "ScreenshotService v1.21.8 survivors")

# --- version bump ---
ok &= symbols(gradle, ['versionCode = 76', 'versionName = "1.21.9"'], "version bump 1.21.9/76")

print("\nALL OK" if ok else "\nFAILURES PRESENT")
sys.exit(0 if ok else 1)
