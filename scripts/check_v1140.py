#!/usr/bin/env python3
"""v1.14.0 static sanity check: brace/paren balance + symbol presence +
removal checks (old patterns that must be gone)."""
import sys, pathlib

ROOT = pathlib.Path("/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver")
FILES = [
    "util/Constants.kt",
    "realtime/RtAudioRoute.kt",
    "realtime/RealtimeEngine.kt",
    "realtime/RealtimeService.kt",
    "realtime/RealtimeClient.kt",
    "realtime/TurnCredentials.kt",
    "ui/sender/SenderViewModel.kt",
    "ui/sender/SenderScreen.kt",
]

def strip_code(text: str) -> str:
    out, i, n = [], 0, len(text)
    in_line = in_block = in_str = in_char = False
    while i < n:
        c = text[i]; nxt = text[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n": in_line = False; out.append(c)
        elif in_block:
            if c == "*" and nxt == "/": in_block = False; i += 1
        elif in_str:
            if c == "\\": i += 1
            elif c == '"': in_str = False
        elif in_char:
            if c == "\\": i += 1
            elif c == "'": in_char = False
        else:
            if c == "/" and nxt == "/": in_line = True; i += 1
            elif c == "/" and nxt == "*": in_block = True; i += 1
            elif c == '"': in_str = True
            elif c == "'": in_char = True
            else: out.append(c)
        i += 1
    return "".join(out)

fail = 0
for rel in FILES:
    p = ROOT / rel
    code = strip_code(p.read_text())
    for op, cl, name in [("{", "}", "braces"), ("(", ")", "parens"), ("[", "]", "brackets")]:
        if code.count(op) != code.count(cl):
            print(f"UNBALANCED {name} in {rel}: {code.count(op)} {op} vs {code.count(cl)} {cl}")
            fail += 1

CHECKS = {
    "realtime/RtAudioRoute.kt": [
        "MODE_IN_COMMUNICATION", "TYPE_BUILTIN_SPEAKER", "setCommunicationDevice",
        "clearCommunicationDevice", "isSpeakerphoneOn", "STREAM_VOICE_CALL",
        "STREAM_MUSIC", "fun apply(", "fun restore(",
    ],
    "realtime/RealtimeEngine.kt": [
        "forceRelay", "iceTransportsType", "IceTransportsType.RELAY",
        "IceTransportsType.ALL", "Boolean = false",
    ],
    "realtime/RealtimeService.kt": [
        "buildEngine", "relayCapable", "turn:",
        "lastAppliedAnswer", "currentEngine", "relay-only retry",
        "currentEngine.get()?.sendFrame", "RT_ANSWER_TIMEOUT_MS",
        "extraIceServers, forceRelay", "awaitCancellation()",
        "runSession(sessionId: String, kind: String): Unit",
    ],
    "realtime/RealtimeClient.kt": [
        "answeredOffer", "newPcObserver", "pcEpoch", "scheduleConnectDeadline",
        "RT_CONNECT_TIMEOUT_MS", "setLoudspeaker", "RtAudioRoute.apply",
        "RtAudioRoute.restore", "speakerOn: Boolean = true",
        "waiting for the other phone", "SAME WiFi",
    ],
    "realtime/TurnCredentials.kt": [
        "FETCH_ATTEMPTS", "delay(800)",
    ],
    "util/Constants.kt": [
        "RT_CONNECT_TIMEOUT_MS = 25_000L",
    ],
    "ui/sender/SenderViewModel.kt": [
        "val speakerOn: Boolean = true", "fun setSpeakerMode",
        "RtAudioRoute.apply", "RtAudioRoute.restore", "liveRouteApplied",
        "client.setLoudspeaker", "speakerOn = _ui.value.speakerOn",
    ],
    "ui/sender/SenderScreen.kt": [
        "OutlinedButton", "setSpeakerMode", "SPEAKER ON", "EARPIECE",
        "MAIN SPEAKER at full volume",
    ],
}

# Old patterns that MUST be gone (superseded / would now be wrong).
GONE = {
    "realtime/RealtimeClient.kt": [
        "answering = true",          # replaced by answeredOffer (set sync)
        "private val pcObserver",    # replaced by newPcObserver(epoch)
        "The normal LIVE mode still works",  # old FAILED text (pre-retry era)
    ],
    "realtime/RealtimeService.kt": [
        "answerSet.get()",               # replaced by lastAppliedAnswer
        "answerSet.set(true)",
        "eng.sendFrame",                 # replaced by currentEngine.get()?.sendFrame
    ],
    "ui/sender/SenderScreen.kt": [
        "Live sound plays on this phone's speaker.",
        "Sound plays on this phone's speaker in real time.",
    ],
}

for rel, symbols in CHECKS.items():
    code = (ROOT / rel).read_text()
    for s in symbols:
        if s not in code:
            print(f"MISSING in {rel}: {s!r}")
            fail += 1

for rel, symbols in GONE.items():
    code = (ROOT / rel).read_text()
    for s in symbols:
        if s in code:
            print(f"STALE in {rel}: {s!r} should be gone")
            fail += 1

# Build config sanity.
gradle = pathlib.Path(
    "/home/z/my-project/signal-alarm-app/app/build.gradle.kts"
).read_text()
for s in ["versionCode = 35", 'versionName = "1.14.0"']:
    if s not in gradle:
        print(f"MISSING in build.gradle.kts: {s!r}")
        fail += 1

if fail:
    print(f"\n{fail} problem(s)")
    sys.exit(1)
print("v1.14.0 checks: ALL PASS")
