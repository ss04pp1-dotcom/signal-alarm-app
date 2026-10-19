#!/usr/bin/env python3
"""v1.15.0 static sanity check: brace/paren balance + symbol presence.

New in v1.15.0 (same-WiFi relay diagnostics):
  - RealtimeSignaling: kidDiag on RtSession + setKidDiag + observe parses it
  - RealtimeEngine: countCandidates companion fn, ownCandidates set,
    ownCandidateCounts(), onSelectedPair listener (default), getStats pair
    report, RTCStatsReport/Callback imports
  - RealtimeService: ownerCandidatesSeen set, diag() helper, diag writes at
    turn-resolve / attempt-1-dead / retry-start / final-failure, listener
    onSelectedPair override, collector records ownerCandidatesSeen
  - RealtimeClient: onPairInfo listener (default), ownCandidates + lastSession,
    collector stores lastSession, failureDiag() appended to both honest
    failures, createPcAndAnswer(forceRelay) with RELAY retry, CONNECTED fires
    reportSelectedPair, check-complete writes status=stop via appScope
  - SenderViewModel: rtCheck pairInfo AtomicReference + onPairInfo overrides
    (check text / stream statusText), versionCode 36 / v1.15.0
"""
import sys, pathlib, re

ROOT = pathlib.Path("/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver")
FILES = [
    "util/Constants.kt",
    "realtime/RtAudioRoute.kt",
    "realtime/RealtimeEngine.kt",
    "realtime/RealtimeService.kt",
    "realtime/RealtimeClient.kt",
    "realtime/RealtimeSignaling.kt",
    "realtime/TurnCredentials.kt",
    "ui/sender/SenderViewModel.kt",
    "ui/sender/SenderScreen.kt",
]
GRADLE = pathlib.Path("/home/z/my-project/signal-alarm-app/app/build.gradle.kts")


def strip_code(text: str) -> str:
    """Remove comments and string/char literals, keep code structure."""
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


def balance(text: str) -> str:
    braces = text.count("{") - text.count("}")
    parens = text.count("(") - text.count(")")
    brackets = text.count("[") - text.count("]")
    if braces or parens or brackets:
        return f"braces{braces:+d} parens{parens:+d} brackets{brackets:+d}"
    return "OK"


errors = []

for rel in FILES:
    p = ROOT / rel
    if not p.exists():
        errors.append(f"MISSING FILE: {rel}")
        continue
    raw = p.read_text(encoding="utf-8")
    code = strip_code(raw)
    bal = balance(code)
    if bal != "OK":
        errors.append(f"UNBALANCED {rel}: {bal}")

# ---- symbol presence (file, needle) ------------------------------------
SYMBOLS = [
    ("realtime/RealtimeSignaling.kt", "val kidDiag: String? = null"),
    ("realtime/RealtimeSignaling.kt", "suspend fun setKidDiag"),
    ("realtime/RealtimeSignaling.kt", 'kidDiag = snapshot.getString("kidDiag")'),
    ("realtime/RealtimeEngine.kt", "fun onSelectedPair(info: String) {}"),
    ("realtime/RealtimeEngine.kt", "fun countCandidates(sdps: Collection<String>)"),
    ("realtime/RealtimeEngine.kt", "private val ownCandidates"),
    ("realtime/RealtimeEngine.kt", "fun ownCandidateCounts()"),
    ("realtime/RealtimeEngine.kt", "import org.webrtc.RTCStatsCollectorCallback"),
    ("realtime/RealtimeEngine.kt", "import org.webrtc.RTCStatsReport"),
    ("realtime/RealtimeEngine.kt", "import org.webrtc.RTCStats"),
    ("realtime/RealtimeEngine.kt", "getStatsMap()"),
    ("realtime/RealtimeEngine.kt", "getMembers()"),
    ("realtime/RealtimeEngine.kt", 'ownCandidates.add(candidate.sdp)'),
    ("realtime/RealtimeService.kt", "val ownerCandidatesSeen"),
    ("realtime/RealtimeService.kt", "fun diag(text: String)"),
    ("realtime/RealtimeService.kt", "RealtimeSignaling.setKidDiag(sessionId, text)"),
    ("realtime/RealtimeService.kt", "ownerCandidatesSeen.add(c)"),
    ("realtime/RealtimeService.kt", 'override fun onSelectedPair(info: String)'),
    ("realtime/RealtimeService.kt", "dead.ownCandidateCounts()"),
    ("realtime/RealtimeService.kt", 'diag("live — selected pair: $info")'),
    ("realtime/RealtimeClient.kt", "fun onPairInfo(info: String) {}"),
    ("realtime/RealtimeClient.kt", "private val ownCandidates"),
    ("realtime/RealtimeClient.kt", "@Volatile private var lastSession"),
    ("realtime/RealtimeClient.kt", "lastSession = session"),
    ("realtime/RealtimeClient.kt", "private fun failureDiag(): String"),
    ("realtime/RealtimeClient.kt", "failureDiag()"),
    ("realtime/RealtimeClient.kt", "private fun reportSelectedPair()"),
    ("realtime/RealtimeClient.kt", "forceRelay: Boolean"),
    ("realtime/RealtimeClient.kt", "createPcAndAnswer(sessionId, offer, forceRelay = isRetry)"),
    ("realtime/RealtimeClient.kt", "PeerConnection.IceTransportsType.RELAY"),
    ("realtime/RealtimeClient.kt", "ownCandidates.clear()"),
    ("realtime/RealtimeClient.kt", "ownCandidates.add(candidate.sdp)"),
    ("realtime/RealtimeClient.kt", "import org.webrtc.RTCStatsCollectorCallback"),
    ("realtime/RealtimeClient.kt", "import org.webrtc.RTCStatsReport"),
    ("realtime/RealtimeClient.kt", "import org.webrtc.RTCStats"),
    ("realtime/RealtimeClient.kt", "getStatsMap()"),
    ("realtime/RealtimeClient.kt", "getMembers()"),
    ("realtime/RealtimeClient.kt", "RealtimeSignaling.setStatus(sid, \"stop\")"),
    ("ui/sender/SenderViewModel.kt", "val pairInfo = java.util.concurrent.atomic.AtomicReference"),
    ("ui/sender/SenderViewModel.kt", "override fun onPairInfo(info: String)"),
    ("ui/sender/SenderViewModel.kt", 'Path: $it'),
    ("ui/sender/SenderViewModel.kt", 'Path: $info'),
]
for rel, needle in SYMBOLS:
    p = ROOT / rel
    if not p.exists():
        errors.append(f"MISSING FILE for symbol: {rel}")
        continue
    if needle not in p.read_text(encoding="utf-8"):
        errors.append(f"SYMBOL MISSING {rel}: {needle!r}")

# ---- old-pattern removal checks ----------------------------------------
GONE = [
    # createPcAndAnswer must now take forceRelay — the old 2-arg CALL is gone
    ("realtime/RealtimeClient.kt", "createPcAndAnswer(sessionId, offer)\n"),
    # the check-complete teardown must now write stop first
]
for rel, needle in GONE:
    p = ROOT / rel
    if needle in p.read_text(encoding="utf-8"):
        errors.append(f"OLD PATTERN STILL PRESENT {rel}: {needle!r}")

# ---- gradle version -----------------------------------------------------
gradle = GRADLE.read_text(encoding="utf-8")
if 'versionCode = 36' not in gradle:
    errors.append("GRADLE: versionCode 36 missing")
if 'versionName = "1.15.0"' not in gradle:
    errors.append('GRADLE: versionName "1.15.0" missing')

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"PASS: {len(FILES)} files balanced, {len(SYMBOLS)} symbols present, version 1.15.0/36 OK")
