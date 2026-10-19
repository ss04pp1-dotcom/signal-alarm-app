#!/usr/bin/env python3
"""v1.15.1 static sanity check: brace/paren balance + symbol presence.

New in v1.15.1 (owner-shared TURN credentials — fixes the kid-relay=0 case
caused by the kid's network blocking the credential endpoint):
  - RealtimeSignaling: ownerIce on RtSession + setOwnerIce + getOwnerIce +
    observe parses it
  - RealtimeClient (owner): publishes its fetched credential JSON to the
    session doc right after the fetch in start()
  - RealtimeService (kid): ownTurnJson/ownerIceJson split, share-poll loop
    (RT_OWNER_ICE_WAIT_MS), source-named turn-resolve diag, buildEngine
    parameterized with iceServers, retry re-resolves credentials
    (ownTurnJson ?: ownerIceJson), observer caches session.ownerIce,
    final-failure verdict mentions "owner shared none"
  - Constants: RT_OWNER_ICE_WAIT_MS
  - versionCode 37 / versionName 1.15.1
"""
import sys, pathlib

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
    # --- v1.15.1: signaling carries the owner-shared credential JSON ---
    ("realtime/RealtimeSignaling.kt", "val ownerIce: String? = null"),
    ("realtime/RealtimeSignaling.kt", "suspend fun setOwnerIce"),
    ("realtime/RealtimeSignaling.kt", "suspend fun getOwnerIce"),
    ("realtime/RealtimeSignaling.kt", 'ownerIce = snapshot.getString("ownerIce")'),
    # --- v1.15.1: owner publishes its creds to the doc ---
    ("realtime/RealtimeClient.kt", "RealtimeSignaling.setOwnerIce(sessionId, json)"),
    # --- v1.15.1: kid share-poll + source-named diag ---
    ("realtime/RealtimeService.kt", "val ownTurnJson = runCatching"),
    ("realtime/RealtimeService.kt", "val ownerIceJson = java.util.concurrent.atomic.AtomicReference<String?>(null)"),
    ("realtime/RealtimeService.kt", "RealtimeSignaling.getOwnerIce(sessionId)"),
    ("realtime/RealtimeService.kt", "Constants.RT_OWNER_ICE_WAIT_MS"),
    ("realtime/RealtimeService.kt", "turn: available via OWNER-SHARED credentials"),
    ("realtime/RealtimeService.kt", "owner shared none"),
    # --- v1.15.1: buildEngine parameterized + retry re-resolve ---
    ("realtime/RealtimeService.kt", "fun buildEngine("),
    ("realtime/RealtimeService.kt", "iceServers: List<org.webrtc.PeerConnection.IceServer>"),
    ("realtime/RealtimeService.kt", "extraIceServers = iceServers, forceRelay,"),
    ("realtime/RealtimeService.kt", "val first = buildEngine(false, extraIceServers)"),
    ("realtime/RealtimeService.kt", "val retryJson = ownTurnJson ?: ownerIceJson.get()"),
    ("realtime/RealtimeService.kt", "buildEngine(true, retryServers)"),
    ("realtime/RealtimeService.kt", "session.ownerIce?.let { ownerIceJson.compareAndSet(null, it) }"),
    # --- v1.15.1: constant ---
    ("util/Constants.kt", "const val RT_OWNER_ICE_WAIT_MS = 6_000L"),
    # --- v1.15.0 regressions still in place ---
    ("realtime/RealtimeSignaling.kt", "val kidDiag: String? = null"),
    ("realtime/RealtimeSignaling.kt", "suspend fun setKidDiag"),
    ("realtime/RealtimeService.kt", "fun diag(text: String)"),
    ("realtime/RealtimeService.kt", 'diag("live — selected pair: $info")'),
    ("realtime/RealtimeClient.kt", "private fun failureDiag(): String"),
    ("realtime/RealtimeClient.kt", "failureDiag()"),
    ("realtime/RealtimeClient.kt", "createPcAndAnswer(sessionId, offer, forceRelay = isRetry)"),
    ("realtime/RealtimeClient.kt", "private fun reportSelectedPair()"),
    ("ui/sender/SenderViewModel.kt", "override fun onPairInfo(info: String)"),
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
    # buildEngine must now take the ice list — old 1-arg calls are gone
    ("realtime/RealtimeService.kt", "buildEngine(false)\n"),
    ("realtime/RealtimeService.kt", "buildEngine(true)\n"),
    ("realtime/RealtimeService.kt", "buildEngine(true).also"),
    # the old single-source credential block must be gone
    ("realtime/RealtimeService.kt", "val turnJson = runCatching"),
    # the old retry condition read relayCapable only
    ("realtime/RealtimeService.kt", "if (!relayRetried && relayCapable && dead != null)"),
]
for rel, needle in GONE:
    p = ROOT / rel
    if not p.exists():
        errors.append(f"MISSING FILE for gone-pattern: {rel}")
        continue
    if needle in p.read_text(encoding="utf-8"):
        errors.append(f"OLD PATTERN STILL PRESENT {rel}: {needle!r}")

# ---- gradle version -----------------------------------------------------
gradle = GRADLE.read_text(encoding="utf-8")
if 'versionCode = 37' not in gradle:
    errors.append("GRADLE: versionCode 37 missing")
if 'versionName = "1.15.1"' not in gradle:
    errors.append('GRADLE: versionName "1.15.1" missing')

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"PASS: {len(FILES)} files balanced, {len(SYMBOLS)} symbols present, "
      f"{len(GONE)} old patterns gone, version 1.15.1/37 OK")
