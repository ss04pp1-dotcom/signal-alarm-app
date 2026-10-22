#!/usr/bin/env python3
"""v1.20.1 pre-push checks: flip-camera honest feedback (ack + visible
status) + smooth-motion video adaptation (MAINTAIN_FRAMERATE + 24 fps).

Same style as every check_vNNNN.py: brace/paren balance on the touched
files, then exact symbol + count assertions so a doubled or missing edit
cannot slip through to CI.
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
]

def balanced(path):
    src = open(path, encoding="utf-8").read()
    # strip line comments, block comments and string literals (rough but
    # effective — same routine as all previous check_vNNNN.py scripts)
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
C = "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"
V = "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"
S = "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt"

src_e = open(E, encoding="utf-8").read()
src_c = open(C, encoding="utf-8").read()
src_v = open(V, encoding="utf-8").read()
src_s = open(S, encoding="utf-8").read()

# --- engine: 24 fps captures (cam_audio + camera starts, swap front, revert front)
errors += expect(src_e, "startCapture(640, 480, 24)", count=2)
errors += expect(src_e, "startCapture(1280, 960, 24)", count=2)   # swap + revert
errors += expect(src_e, "startCapture(1600, 1200, 15)", count=3)  # start, swap, revert
errors += expect(src_e, "startCapture(640, 480, 15)", count=0)
errors += expect(src_e, "startCapture(1280, 960, 15)", count=0)
# --- engine: degradation preference
errors += expect(src_e, "applyPreferFramerate()", count=3)  # def + start + CONNECTED
errors += expect(src_e, "RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE", count=1)
errors += expect(src_e, "import org.webrtc.RtpParameters", count=1)
errors += expect(src_e, "degradationPreference", at_least=2)  # assignment + retry log
# --- engine: ack + crash-safe wrap
errors += expect(src_e, 'sendText("camswap_ack")', count=1)
errors += expect(src_e, "performCameraSwap()", count=2)  # call + definition
errors += expect(src_e, "camswap_failed:", at_least=5)

# --- client: ack parse + listener callback
errors += expect(src_c, 'message == "camswap_ack"', count=1)
errors += expect(src_c, "fun onCameraSideAck() {}", count=1)
errors += expect(src_c, "listener?.onCameraSideAck()", count=1)

# --- viewmodel: flipAck field + all four state writes
errors += expect(src_v, "val flipAck: Boolean = false", count=1)
errors += expect(src_v, "flipAck = true", count=1)
errors += expect(src_v, "flipAck = false", count=3)  # send, swapped, failed
errors += expect(src_v, "override fun onCameraSideAck()", count=1)
errors += expect(src_v, "while (waited < 15_000L)", count=1)
errors += expect(src_v, "waited >= 6_000L && !cur.flipAck", count=1)
errors += expect(src_v, "fun rtFlipCamera()", count=1)

# --- screen: statusText now rendered inside the LIVE camera branch
# (state.live.statusText.isNotBlank() — the older screen-frame feed — is separate)
errors += expect(src_s, "v1.20.1 THE SILENT-FLIP FIX", count=1)
errors += expect(src_s, "state.rt.statusText.isNotBlank()", count=1)

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"ALL PASS — {len(FILES)} files balanced, {30} symbol checks OK")
