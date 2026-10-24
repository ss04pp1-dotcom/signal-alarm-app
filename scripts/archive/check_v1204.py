#!/usr/bin/env python3
"""v1.20.4 pre-push checks: the post-review fixes on top of v1.20.3 —
(A) client collector candidate race (re-check INSIDE the executor task),
(B) re-attached sendFrame kdoc, (C) refreshed watchdog cadence comment.
Plus regression guards for every v1.20.3 mechanism.
"""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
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

C = "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"
E = "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt"
G = "app/build.gradle.kts"
src_c = open(C, encoding="utf-8").read()
src_e = open(E, encoding="utf-8").read()
src_g = open(G, encoding="utf-8").read()

# --- version
errors += expect(src_g, "versionCode = 67", count=1)
errors += expect(src_g, 'versionName = "1.20.4"', count=1)

# --- BUG A fix: race-free candidate path (re-check INSIDE the executor task)
errors += expect(src_c, "v1.20.4 RACE FIX", count=1)
errors += expect(src_c, "if (remoteDescriptionSet) {\n                                if (appliedCandidates.add(c)) {", count=1)
errors += expect(src_c, "if (cur == null) return@execute", count=1)
errors += expect(src_c, "} else if (!pendingRemoteCandidates.contains(c)) {\n                                pendingRemoteCandidates.add(c)\n                            }\n                        }\n                    }\n                }", count=1)

# --- BUG C fix: refreshed cadence comment
errors += expect(src_c, "(v1.20.3) sends one JPEG roughly every 550 ms", count=1)
errors += expect(src_c, "every 1.2 s", count=0)

# --- BUG B fix: sendFrame kdoc re-attached (exactly one kdoc directly above it)
errors += expect(src_e, "*/\n    fun sendFrame(jpeg: ByteArray): Boolean {", count=1)
errors += expect(src_e, "*/\n    /** v1.20.3: true only when the WebRTC DataChannel is actually OPEN", count=0)

# --- v1.20.3 regression guards (must all survive)
errors += expect(src_c, "pendingRemoteCandidates = ArrayList<String>()", count=1)
errors += expect(src_c, "remoteDescriptionSet = false", count=2)      # field + rebuild
errors += expect(src_c, "screenWatchdogStarted = false", count=2)     # field + rebuild
errors += expect(src_c, "gotDataChannelFrame = false", count=2)       # field + rebuild
errors += expect(src_c, "listener?.onCameraSideAck()", count=1)
errors += expect(src_c, 'message == "camswap_ack"', count=1)
errors += expect(src_e, "maxRetransmits = 2", count=2)  # comment mention + the dcInit line
errors += expect(src_e, "fun isDataChannelOpen(): Boolean =", count=1)
errors += expect(src_e, "applyPreferFramerate()", count=3)
errors += expect(src_e, "startCaptureFullFov(capturer, enumerator, cameraName, 1600, 1200, 15)", count=2)
errors += expect(src_e, "RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE", count=1)

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"ALL PASS — {len(FILES)} files balanced, 19 symbol checks OK")
