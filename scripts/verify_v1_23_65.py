#!/usr/bin/env python3
"""v1.23.65 structural verifier — captures-faster round 2 (the photo lane).

Owner report (2026-11-16, taken ON v1.23.64): "Snapshot ar screenshot
nite akhon onek shomoy lagse kno? Dekho to." The owner's own screenshot
showed the kid channel line "WEAK — 90 stalls, 622 bridge rescues, 65
channel restarts, last stall 1 min ago" and a photo toast that had
finally landed — the PHOTO upload lane never got the v1.23.64 fast lane.

Checks (static, no build needed):
  1. Brace/paren balance of every edited Kotlin file.
  2. CaptureUploadPlanner: the three modes + the two windows + the
     backwards-clock tolerance, pure (no Android imports).
  3. BridgeTelemetry: millisSinceLastStall pair (clock-passed + prod).
  4. FirestoreRepository: updateSignalPhotoBounded carries the DA-1
     discipline (TimeoutException discriminator, rethrow cancellation,
     encryption off the deadline) and updateSignalPhotoViaBridge passes
     the raised PHOTO_CALL_TIMEOUT_MS.
  5. SignalBridgeClient: PHOTO_CALL_TIMEOUT_MS = 40 s exists.
  6. CameraService: the planner-driven ladder (BRIDGE_NOW / PROBE /
     DIRECT with stamp+kick), attempt-2 budget 20 s, no leftover
     unbounded updateSignalPhoto call in the ladder, the import of
     RealtimeSignaling.
  7. ScreenshotService: the ladder keys on the planner; BRIDGE_NOW skips
     the probe; STALL_FAST_LANE_WINDOW_MS aliases the planner constant.
  8. The JVM tests pin the planner boundaries + the age surface; no
     JVM-illegal characters in backtick test names.
  9. Version bumped to 1.23.65 / 183.
 10. Only the intended files differ from HEAD.
"""
import re
import subprocess
import sys

ROOT = "/home/z/my-project/signal-alarm-app"
failures = []


def check(name, ok, detail=""):
    print(("PASS  " if ok else "FAIL  ") + name + (f"  [{detail}]" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def read(path):
    with open(f"{ROOT}/{path}", encoding="utf-8") as f:
        return f.read()


# ---------------------------------------------------------------- 1. braces
FILES = [
    "app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt",
    "app/src/main/java/com/signal/receiver/util/CaptureUploadPlanner.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/camera/CameraService.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt",
    "app/src/test/java/com/signal/receiver/util/CaptureUploadPlannerTest.kt",
]
for p in FILES:
    src = read(p)
    check(f"brace balance {p.split('/')[-1]}",
          src.count("{") == src.count("}"),
          f"{{={src.count('{')} }}={src.count('}')}")
    check(f"paren balance {p.split('/')[-1]}",
          src.count("(") == src.count(")"),
          f"(={src.count('(')} )={src.count(')')}")

# ------------------------------------------------------- 2. the planner
planner = read("app/src/main/java/com/signal/receiver/util/CaptureUploadPlanner.kt")
for frag in [
    "enum class Mode { DIRECT_LADDER, PROBE_THEN_BRIDGE, BRIDGE_NOW }",
    "const val FAST_LANE_WINDOW_MS = 20 * 60_000L",
    "const val FRESH_STALL_SKIP_PROBE_MS = 3 * 60_000L",
    "stallAgeMs == null -> Mode.DIRECT_LADDER",
    "stallAgeMs > FAST_LANE_WINDOW_MS -> Mode.DIRECT_LADDER",
    "stallAgeMs <= FRESH_STALL_SKIP_PROBE_MS -> Mode.BRIDGE_NOW",
]:
    check(f"planner: {frag[:52]}", frag in planner)
check("planner is pure (no android imports)",
      "import android" not in planner)

# ------------------------------------------------- 3. the age surface
bt = read("app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt")
check("BridgeTelemetry: clock-passed millisSinceLastStall",
      "fun millisSinceLastStall(nowMs: Long): Long?" in bt)
check("BridgeTelemetry: production one-arg form",
      re.search(r"fun millisSinceLastStall\(\): Long\?", bt) is not None)

# ------------------------------------------- 4. the bounded photo write
repo = read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
check("repo: updateSignalPhotoBounded signature",
      re.search(
          r"suspend fun updateSignalPhotoBounded\(\s*signalId: String,"
          r"\s*field: String,\s*photoBase64: String,\s*budgetMs: Long,",
          repo) is not None)
check("repo: bounded photo write discriminates timeouts",
      '"photo write timed out (Firestore channel stalled?)"' in repo)
check("repo: photo bridge passes the raised ceiling",
      "SignalBridgeClient.PHOTO_CALL_TIMEOUT_MS," in repo)

# --------------------------------------------------- 5. the bridge ceiling
sbc = read("app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt")
check("bridge: PHOTO_CALL_TIMEOUT_MS = 40_000L",
      "const val PHOTO_CALL_TIMEOUT_MS = 40_000L" in sbc)

# -------------------------------------------------- 6. the photo ladder
cam = read("app/src/main/java/com/signal/receiver/camera/CameraService.kt")
check("camera: planner BRIDGE_NOW branch",
      "CaptureUploadPlanner.Mode.BRIDGE_NOW ->" in cam)
check("camera: planner PROBE_THEN_BRIDGE branch",
      "CaptureUploadPlanner.Mode.PROBE_THEN_BRIDGE ->" in cam)
check("camera: probe budget 6 s",
      "updateSignalPhotoBounded(signalId, field, photoBase64, 6_000L)" in cam)
check("camera: attempt-2 budget 20 s",
      'if (attempt == 1) 45_000L else 20_000L' in cam)
check("camera: ladder stamps the stall",
      cam.count("noteDirectStall()") >= 2)
check("camera: ladder kicks the channel",
      cam.count("RealtimeSignaling.kickChannel()") >= 2)
check("camera: no unbounded updateSignalPhoto left in the ladder",
      # the only permitted reference is inside updateSignalPhotoBounded's own doc
      not re.search(r"updateSignalPhoto\((?!Bounded)", cam.replace(
          "updateSignalPhotoBounded", "updateSignalPhotoBounded")) or
      "app.firestoreRepository.updateSignalPhoto(signalId" not in cam)
check("camera: RealtimeSignaling imported",
      "import com.signal.receiver.realtime.RealtimeSignaling" in cam)
check("camera: bridge tail is one bounded helper",
      "uploadPhotoViaBridgeBounded(app, signalId, field, photoBase64)" in cam)

# --------------------------------------------- 7. the screenshot ladder
ss = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("screenshot: ladder keys on the planner",
      "CaptureUploadPlanner.mode(stallAgeMs)" in ss)
check("screenshot: BRIDGE_NOW skips the probe",
      "skipping the direct probe, straight to " in ss)
check("screenshot: window aliases the planner constant",
      re.search(
          r"private const val STALL_FAST_LANE_WINDOW_MS =\s*"
          r"com\.signal\.receiver\.util\.CaptureUploadPlanner\.FAST_LANE_WINDOW_MS",
          ss) is not None)
check("screenshot: the probe branch is still there for the 3-20 min band",
      "degraded FAST upload lane (6 s probe + bridge)" in ss)

# ------------------------------------------------------------- 8. the tests
t1 = read("app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt")
t2 = read("app/src/test/java/com/signal/receiver/util/CaptureUploadPlannerTest.kt")
check("test: age-surface case exists",
      "millisSinceLastStallIsNullBeforeFirstStallAndExactAfter" in t1)
for frag in [
    "neverStalledTakesTheDirectLadder",
    "agedOutStallTakesTheDirectLadder",
    "freshStallSkipsTheProbeEntirely",
    "degradedButNotFreshProbesFirst",
    "backwardsClockJumpsCountAsFreshNeverAgedOut",
    "fastLaneAgreesWithStalledRecentlyAcrossTheWholeWindow",
    "windowsKeepTheirContractValues",
]:
    check(f"test: {frag[:46]}", frag in t2)
# The v1.23.51 lesson: backtick test names must be JVM-legal.
for path in [
    "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt",
    "app/src/test/java/com/signal/receiver/util/CaptureUploadPlannerTest.kt",
]:
    src = read(path)
    for m in re.findall(r"fun `([^`]*)`", src):
        check(f"JVM-legal backtick name: {m[:40]}",
              re.fullmatch(r"[A-Za-z0-9_ .]+", m) is not None, m)

# ------------------------------------------------------------ 9. version
gradle = read("app/build.gradle.kts")
check("versionCode = 183", "versionCode = 183" in gradle)
check('versionName = "1.23.65"', 'versionName = "1.23.65"' in gradle)

# --------------------------------------------- 10. only intended files
INTENDED = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt",
    "app/src/main/java/com/signal/receiver/util/CaptureUploadPlanner.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/camera/CameraService.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt",
    "app/src/test/java/com/signal/receiver/util/CaptureUploadPlannerTest.kt",
    "scripts/verify_v1_23_65.py",
}
diff = subprocess.run(
    ["git", "status", "--porcelain"],
    cwd=ROOT, capture_output=True, text=True,
).stdout.strip().splitlines()
changed = set()
for line in diff:
    # Porcelain v1 is "XY PATH", but this environment has been observed
    # to drop the LEADING space of the first line intermittently
    # (' M path' vs 'M path') — match the status code robustly instead
    # of slicing a fixed offset.
    m = re.match(r"^\s*[MARCUD?]{1,2}\s+(.+)$", line)
    if not m:
        continue
    p = m.group(1).strip().strip('"')
    if "->" in p:
        p = p.split("->")[1].strip()
    changed.add(p)
unexpected = changed - INTENDED
check("only intended files changed", not unexpected,
      f"unexpected: {sorted(unexpected)} (all changed: {sorted(changed)})")

# ------------------------------------------------------------------ done
print()
if failures:
    print(f"{len(failures)} FAILURE(S)")
    sys.exit(1)
print("ALL PASS")
