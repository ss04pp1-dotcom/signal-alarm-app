#!/usr/bin/env python3
"""
v1.20.3 pre-push checks: realtime screen fluidity (550 ms cadence, 720 px /
38 KB fast frames, open-channel gate, rate-limit backoff) + WebRTC
reliability fixes (maxRetransmits=2, early ICE candidate queueing on both
sides, relay-retry applied-candidate reset, clean fail teardown, atomic UI
state updates, direct JPEG byte decode).
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/util/Constants.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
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

src_c = open("app/src/main/java/com/signal/receiver/util/Constants.kt", encoding="utf-8").read()
src_ss = open("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt", encoding="utf-8").read()
src_e = open("app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt", encoding="utf-8").read()
src_rs = open("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt", encoding="utf-8").read()
src_rc = open("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt", encoding="utf-8").read()
src_sh = open("app/src/main/java/com/signal/receiver/handler/SignalHandler.kt", encoding="utf-8").read()
src_vm = open("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt", encoding="utf-8").read()
src_ui = open("app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt", encoding="utf-8").read()
src_g = open("app/build.gradle.kts", encoding="utf-8").read()

errors += expect(src_g, "versionCode = 66", count=1)
errors += expect(src_g, 'versionName = "1.20.3"', count=1)

errors += expect(src_c, "const val RT_SCREEN_FRAME_INTERVAL_MS = 550L", count=1)
errors += expect(src_c, "const val RT_SCREEN_MAX_DIM_PX = 720", count=1)
errors += expect(src_c, "const val RT_SCREEN_MAX_RAW_BYTES = 38_000", count=1)

errors += expect(src_ss, "fun requestLiveFrameWithCode(", count=1)
errors += expect(src_e, "maxRetransmits = 2", count=2)
errors += expect(src_e, "fun isDataChannelOpen(): Boolean", count=1)
errors += expect(src_e, "pendingRemoteCandidates", at_least=3)

errors += expect(src_rs, "applied.clear()", count=2)
errors += expect(src_rs, "isDataChannelOpen()", count=2)
errors += expect(src_rs, "captureScreenFrameWithCode()", count=2)

errors += expect(src_rc, "screenWatchdogStarted = false", count=2)
errors += expect(src_rc, "pendingRemoteCandidates", at_least=3)

errors += expect(src_sh, "kind == RealtimeService.KIND_SCREEN ||", at_least=1)
errors += expect(src_vm, "val frameBytes: ByteArray? = null", count=1)
errors += expect(src_vm, "frameBytes = jpeg", count=1)
errors += expect(src_ui, "BitmapFactory.decodeByteArray(bytes, 0, bytes.size)", count=2)

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)

print(f"ALL PASS — {len(FILES)} files balanced, all v1.20.3 checks OK")
