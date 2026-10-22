#!/usr/bin/env python3
"""v1.20.2 pre-push checks: realtime full-FOV (exact 4:3) capture — the
snapshot-vs-realtime area fix.

Same style as every check_vNNNN.py: brace/paren balance on the touched
files, then exact symbol + count assertions so a doubled or missing edit
cannot slip through to CI.
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/build.gradle.kts",
]

def balanced(path):
    src = open(path, encoding="utf-8").read()
    out, i, n = [], 0, len(src)
    in_line = in_block = in_str = False
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n":
                in_line = False
                out.append(c)
        elif in_block:
            if c == "*" and nxt == "/":
                in_block = False
                i += 1
        elif in_str:
            if c == "\\":
                i += 1
            elif c == '"':
                in_str = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
            else:
                out.append(c)
        i += 1
    clean = "".join(out)
    problems = []
    if clean.count("{") != clean.count("}"):
        problems.append(f"braces {clean.count('{')} vs {clean.count('}')}")
    if clean.count("(") != clean.count(")"):
        problems.append(f"parens {clean.count('(')} vs {clean.count(')')}")
    return problems, src

def expect(src, needle, count=None, at_least=1):
    got = src.count(needle)
    if count is not None and got != count:
        return [f"expected {needle!r} exactly {count}x, found {got}"]
    if count is None and got < at_least:
        return [f"expected {needle!r} >= {at_least}x, found {got}"]
    return []

errors = []

for f in FILES:
    probs, _ = balanced(f)
    for p in probs:
        errors.append(f"{f}: UNBALANCED {p}")

E = "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt"
G = "app/build.gradle.kts"
src_e = open(E, encoding="utf-8").read()
src_g = open(G, encoding="utf-8").read()

# --- version
errors += expect(src_g, "versionCode = 65", count=1)
errors += expect(src_g, 'versionName = "1.20.2"', count=1)

# --- the new exact-size helpers
errors += expect(src_e, "private fun fullFovCaptureSize(", count=1)
errors += expect(src_e, "private fun startCaptureFullFov(", count=1)
errors += expect(src_e, "fullFovCaptureSize(enumerator, cameraName, idealWidth, idealHeight)", count=1)
errors += expect(src_e, "import org.webrtc.CameraEnumerationAndroid", count=1)
errors += expect(src_e, "import kotlin.math.abs", count=1)
errors += expect(src_e, "abs(w.toDouble() / h - 4.0 / 3.0) <= 0.03", count=1)
errors += expect(src_e, "val maxArea = 2048 * 1536", count=1)
errors += expect(src_e, "enumerator.getSupportedFormats(cameraName)", count=1)

# --- every capture path now goes through the exact-size choke point:
#     2 front starts + 1 back start + swap (front+back) + revert (front+back) = 7
errors += expect(src_e, "startCaptureFullFov(capturer, enumerator, cameraName, 1280, 960, 24)", count=3)
errors += expect(src_e, "startCaptureFullFov(capturer, enumerator, cameraName, 1600, 1200, 15)", count=2)  # back start + swap
errors += expect(src_e, "startCaptureFullFov(capturer, enumerator, name, 1280, 960, 24)", count=1)
errors += expect(src_e, "startCaptureFullFov(capturer, enumerator, name, 1600, 1200, 15)", count=1)

# --- no legacy direct startCapture calls remain (only the 2 inside the helper)
errors += expect(src_e, "capturer.startCapture(", count=2)
errors += expect(src_e, "capturer.startCapture(f.width, f.height, fps)", count=1)
errors += expect(src_e, "capturer.startCapture(idealWidth, idealHeight, fps)", count=1)

# --- v1.20.1 protections must still be intact (regression guard)
errors += expect(src_e, 'sendText("camswap_ack")', count=1)
errors += expect(src_e, "RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE", count=1)
errors += expect(src_e, "applyPreferFramerate()", count=3)

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"ALL PASS — {len(FILES)} files balanced, 20 symbol checks OK")
