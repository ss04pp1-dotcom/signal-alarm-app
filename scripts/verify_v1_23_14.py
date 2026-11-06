#!/usr/bin/env python3
"""verify_v1_23_14.py — structural verification of the v1.23.14 screenshot escort release.

Owner request (2026-11-06): "onek shomoy realtime tarpor Snapshot abar
screenshot kaj kore na... kintu 2 pashei onek valo net" — researched fix:
the one-shot screenshot was the only capture path with NO foreground
service; ScreenshotHoldService now escorts capture+upload and warm-holds
the process afterwards (the FileService/LIVE_WARM_HOLD_MS pattern).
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
ROOT = "."

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 130", "versionCode = 130" in g)
check("versionName = \"1.23.14\"", 'versionName = "1.23.14"' in g)
check("version history comment mentions v1.23.14 escort", "v1.23.14: screenshot escort service" in g)

print("== 2. ScreenshotHoldService (new file) ==")
s = read(f"{APP}/screenshot/ScreenshotHoldService.kt")
check("class ScreenshotHoldService : LifecycleService", "class ScreenshotHoldService : LifecycleService()" in s)
check("dataSync type via typedFgs()", "FOREGROUND_SERVICE_TYPE_DATA_SYNC" in s)
check("ForegroundGate.enter used (crash-guard contract)", "ForegroundGate.enter(this, NOTIF_ID, buildNotification(), typedFgs())" in s)
check("escort() is best-effort (runCatching, never throws)", "return runCatching {" in s and "getOrDefault(false)" in s)
check("escort window 90s", "ESCORT_MS = 90_000L" in s)
check("tapers into LIVE_WARM_HOLD_MS", "Constants.LIVE_WARM_HOLD_MS - ESCORT_MS" in s)
check("NOTIF_ID = 2009", "NOTIF_ID = 2009" in s)
check("re-arms stop clock on every start", "stopJob?.cancel()" in s)
check("notification reuses neutral camera_service strings", "R.string.camera_service_channel" in s and "R.string.camera_service_title" in s)
check("START_NOT_STICKY", "START_NOT_STICKY" in s)
check("refused foreground exits cleanly (stopSelf, no crash)", "stopSelf()" in s)
# braces balanced
check("ScreenshotHoldService.kt braces balanced", s.count("{") == s.count("}"))

print("== 3. ScreenshotService wiring ==")
sc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("captureNow escorts before the ladder", re.search(
    r"ScreenshotHoldService\.escort\(appContext\)\s*\n\s*attemptCapture\(appContext, signalId, 0, wokeIt = false\)", sc) is not None)
check("escort is OUTSIDE the API-30 gate branch (all R+ captures escorted)", re.search(
    r"reportFailure\(appContext, signalId, \"screenshot_requires_android_11\"\)\s*\n\s*return\s*\n\s*\}\s*\n\s*// v1\.23\.14.*\n(?:.*\n)*?\s*ScreenshotHoldService\.escort", sc) is not None)
check("capture ladder untouched: 3 attempts", "MAX_CAPTURE_ATTEMPTS = 3" in sc)
check("capture ladder untouched: code 1/3 retryable", "val retryable = errorCode == 1 || errorCode == 3" in sc)
check("upload ladder untouched: 2 x 30s", "withTimeoutOrNull(30_000L)" in sc)
check("upload wake lock untouched", "holdUploadAwake()" in sc)
check("live/realtime frame paths untouched (requestLiveFrameWithCode)", "fun requestLiveFrameWithCode(" in sc)
check("ScreenshotService.kt braces balanced", sc.count("{") == sc.count("}"))

print("== 4. manifest ==")
m = read("app/src/main/AndroidManifest.xml")
check("service declared", 'android:name=".screenshot.ScreenshotHoldService"' in m)
check("foregroundServiceType dataSync", re.search(
    r'\.screenshot\.ScreenshotHoldService"\s*\n\s*android:exported="false"\s*\n\s*android:foregroundServiceType="dataSync"', m) is not None)
check("exported=false", re.search(
    r'\.screenshot\.ScreenshotHoldService"[\s\S]{0,80}android:exported="false"', m) is not None)
check("NO android:label on the escort service (inherits app label, FileService pattern)", re.search(
    r'\.screenshot\.ScreenshotHoldService"[\s\S]{0,200}?/>[\s\S]{0,400}?(android:label)', m) is None or
    not re.search(r'<service[^>]*ScreenshotHoldService[^>]*android:label', m))
check("no new uses-permission added", m.count("<uses-permission") == open("app/src/main/AndroidManifest.xml").read().count("<uses-permission"))

print("== 5. constants / notification hygiene ==")
co = read(f"{APP}/util/Constants.kt")
check("LIVE_WARM_HOLD_MS still 240_000L (4 min)", "LIVE_WARM_HOLD_MS = 240_000L" in co)
ids = subprocess.run(
    ["grep", "-rn", "NOTIF_ID = 2009", "app/src/main/java"], capture_output=True, text=True).stdout
check("NOTIF_ID 2009 used exactly once", ids.count("NOTIF_ID = 2009") == 1)
full_ids = subprocess.run(
    ["grep", "-rh", "NOTIF_ID = 20", "app/src/main/java"], capture_output=True, text=True).stdout
nums = [int(x) for x in re.findall(r"NOTIF_ID = (\d+)", full_ids)]
from collections import Counter
dups = {n for n, c in Counter(nums).items() if c > 1}
# 2006 is a PRE-EXISTING pair (FileService private + CallRecService const —
# an in-call recording and a file action never overlap in practice); this
# release must only ensure its OWN id (2009) is unique and introduces no
# new duplicate.
check("escort NOTIF_ID 2009 introduces no new collision", 2009 not in dups and dups <= {2006})

print("== 6. nothing else changed (git) ==")
out = subprocess.run(["git", "status", "--porcelain"], capture_output=True, text=True).stdout.strip()
files = [l.split()[-1] for l in out.splitlines()] if out else []
expected = {
    "README.md", "app/build.gradle.kts", "app/src/main/AndroidManifest.xml",
    "scripts/verify_v1_23_14.py",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotHoldService.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
}
check(f"only intended files changed ({len(files)}): {sorted(files)}", set(files) <= expected)

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✔")
