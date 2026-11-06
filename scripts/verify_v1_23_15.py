#!/usr/bin/env python3
"""verify_v1_23_15.py — structural verification of the v1.23.15
capture-collision hardening release.

Owner request (2026-11-06): "রিয়াল টাইম এর সব ফিচার এরপর স্ন্যাপশট সহ
সবকিছু নিয়ে গবেষনা করো লাইন বাই লাইন প্রতিটা ফাইল।দেখ কি কি করলে আারো
শক্তিশালী করা যাবে আরো স্মুথ করা যাবে" — the full line-by-line
realtime+snapshot re-audit after v1.23.14. Three verified findings, closed:

  A. RATE-SAFE CAPTURE GATE — the one-shot screenshot shared Android's
     single takeScreenshot rate budget with the live/realtime frame pumps
     with NO spacing: a Snapshot tapped while a realtime screen/control
     session streamed burned its 3-attempt ladder against the interval
     limit (code 3). All capture calls now pass a 400 ms minimum-spacing
     gate (ScreenshotService.rateSafeTakeScreenshot).
  B. CONTROL-FEEDBACK KICK — the v1.22.1 kick delayed the "early" frame
     back out to the full 550 ms cadence, i.e. the exact moment the plain
     wait would have fired: a timing no-op. A kicked frame now waits only
     the rate-safe floor (Constants.RT_SCREEN_KICK_MIN_GAP_MS = 400 ms).
  C. UPLOAD BUDGET — 2 x 30 s (60 s) outlasted the owner's 45 s screenshot
     wait ceiling: a late-succeeding second attempt landed after the
     owner's gate closed (picture never shown, cloud copy left behind).
     Now 25 s + 10 s.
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
check("versionCode = 131", "versionCode = 131" in g)
check("versionName = \"1.23.15\"", 'versionName = "1.23.15"' in g)
check("version history comment mentions v1.23.15 hardening",
      "v1.23.15: capture-collision hardening" in g)

print("== 2. Fix A — rate-safe capture gate (ScreenshotService) ==")
sc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("MIN_SHOT_SPACING_MS = 400L", "MIN_SHOT_SPACING_MS = 400L" in sc)
check("lastShotCallAt stamp field exists", "private var lastShotCallAt = 0L" in sc)
check("gate method defined", "private fun rateSafeTakeScreenshot(block: () -> Unit)" in sc)
check("gate stamps BEFORE the block runs (immediate path)",
      re.search(r"waitMs == 0L\) \{\s*\n\s*lastShotCallAt = SystemClock\.elapsedRealtime\(\)\s*\n\s*block\(\)",
                sc) is not None)
check("gate stamps BEFORE the block runs (delayed path)",
      re.search(r"mainHandler\.postDelayed\(\{\s*\n\s*lastShotCallAt = SystemClock\.elapsedRealtime\(\)\s*\n\s*block\(\)",
                sc) is not None)
check("spacing under the 550 ms pump cadence (never stretches the pump)",
      "while staying UNDER the 550 ms realtime pump cadence" in sc)
# every takeScreenshot( call site is inside a rateSafeTakeScreenshot block:
sites = [m.start() for m in re.finditer(r"takeScreenshot\(", sc)]
check("exactly 2 takeScreenshot call sites (one-shot + frame pump)", len(sites) == 2)
gate_open = [m.start() for m in re.finditer(r"rateSafeTakeScreenshot \{", sc)]
check("exactly 2 rateSafeTakeScreenshot wraps", len(gate_open) == 2)
wrapped = all(any(0 < s - o < 400 for o in gate_open) for s in sites)
check("every takeScreenshot site sits inside a gate block", wrapped)
check("capture ladder untouched: 3 attempts", "MAX_CAPTURE_ATTEMPTS = 3" in sc)
check("capture ladder untouched: code 1/3 retryable",
      "val retryable = errorCode == 1 || errorCode == 3" in sc)
check("escort still wired (v1.23.14 intact)",
      "ScreenshotHoldService.escort(appContext)" in sc)
check("ScreenshotService.kt braces balanced", sc.count("{") == sc.count("}"))

print("== 3. Fix B — control-feedback kick (RealtimeService + Constants) ==")
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("kick waits only the rate-safe floor (compare)",
      "if (sincePrev < Constants.RT_SCREEN_KICK_MIN_GAP_MS)" in rs)
check("kick waits only the rate-safe floor (delay)",
      "delay(Constants.RT_SCREEN_KICK_MIN_GAP_MS - sincePrev)" in rs)
kick_block = re.search(
    r"val kicked = withTimeoutOrNull\(waitMs\) \{\s*\n\s*controlFrameKick\.receive\(\)\s*\n\s*\} != null\s*\n\s*if \(kicked\) \{[\s\S]*?\n\s*\}",
    rs)
check("kick block found", kick_block is not None)
if kick_block:
    check("old full-cadence kick delay REMOVED from the kick block",
          "RT_SCREEN_FRAME_INTERVAL_MS - sincePrev" not in kick_block.group(0))
check("kick still fired on Ack.Ok (conflated channel)",
      re.search(r"ack == ControlProtocol\.Ack\.Ok\) \{\s*\n\s*controlFrameKick\.trySend\(Unit\)", rs) is not None)
check("cadence wait itself untouched (plain 550 ms rhythm)",
      "(Constants.RT_SCREEN_FRAME_INTERVAL_MS - spent).coerceAtLeast(180L)" in rs)
co = read(f"{APP}/util/Constants.kt")
check("RT_SCREEN_KICK_MIN_GAP_MS = 400L", "RT_SCREEN_KICK_MIN_GAP_MS = 400L" in co)
check("RT_SCREEN_FRAME_INTERVAL_MS still 550L", "RT_SCREEN_FRAME_INTERVAL_MS = 550L" in co)
check("RT_SCREEN_MAX_* untouched (720 px / 38 KB)",
      "RT_SCREEN_MAX_DIM_PX = 720" in co and "RT_SCREEN_MAX_RAW_BYTES = 38_000" in co)
check("RealtimeService.kt braces balanced", rs.count("{") == rs.count("}"))

print("== 4. Fix C — screenshot upload budget vs owner ceiling ==")
check("budget split 25 s + 10 s",
      "if (uploadAttempt == 1) 25_000L else 10_000L" in sc)
check("no 30 s upload attempt remains in ScreenshotService",
      "withTimeoutOrNull(30_000L)" not in sc)
check("UPLOAD_WAKE_CAP_MS = 45_000L (25+10+compress+slack)", "UPLOAD_WAKE_CAP_MS = 45_000L" in sc)
check("honest failure reason unchanged", '"screenshot_upload_timeout"' in sc)
sv = read(f"{APP}/ui/sender/SenderViewModel.kt")
check("owner wait ceiling untouched at 45 s (kid budget now fits inside)",
      "SCREENSHOT_WAIT_TIMEOUT_MS = 45_000L" in sv)
check("25+10+capture-ladder worst case documented against the ceiling",
      "25 + 10 keeps every honest" in sc)

print("== 5. regression guards (prior releases intact) ==")
sh = read(f"{APP}/screenshot/ScreenshotHoldService.kt")
check("escort window still 90 s", "ESCORT_MS = 90_000L" in sh)
check("escort still tapers into LIVE_WARM_HOLD_MS", "Constants.LIVE_WARM_HOLD_MS - ESCORT_MS" in sh)
check("LIVE_WARM_HOLD_MS still 240_000L", "LIVE_WARM_HOLD_MS = 240_000L" in co)
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("v1.23.13 link-loss watchdog intact (armLinkLossDeadline)",
      "private fun armLinkLossDeadline()" in rc)
check("RT_LINK_LOSS_GRACE_MS still 45_000L", "RT_LINK_LOSS_GRACE_MS = 45_000L" in co)
re_kid = read(f"{APP}/realtime/RealtimeEngine.kt")
check("engine MAX_BUFFERED_BYTES backpressure untouched", "MAX_BUFFERED_BYTES = 256 * 1024" in re_kid)
m = read("app/src/main/AndroidManifest.xml")
check("NO manifest change needed this release (gate is code-only)",
      'android:name=".screenshot.ScreenshotHoldService"' in m)

print("== 6. nothing else changed (git) ==")
out = subprocess.run(["git", "status", "--porcelain"], capture_output=True, text=True).stdout.strip()
files = [l.split()[-1] for l in out.splitlines()] if out else []
expected = {
    "README.md",
    "app/build.gradle.kts",
    "scripts/verify_v1_23_15.py",
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/util/Constants.kt",
}
check(f"only intended files changed ({len(files)}): {sorted(files)}", set(files) <= expected)

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✔")
