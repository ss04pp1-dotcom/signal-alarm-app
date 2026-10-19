#!/usr/bin/env python3
"""v1.15.2 static sanity check: brace/paren balance + symbol presence.

New in v1.15.2 (deep-audit fixes — credential expiry honesty + parsed-list
relay capability + kid-side cache seeding):
  - worker.js: /api/turn response carries expiresAt (mint + 12 h); isolate
    cache window 11 h -> 10 h so every served credential has >= 2 h of life
  - TurnCredentials: per-entry ttlMs in the cache file (default 10 h =
    byte-compatible with old files); cacheTtlFor() honors expiresAt with a
    30-min safety margin (never > 10 h, never < 5 min); fetchFresh preserves
    expiresAt; NEW seedFromShared() (kid caches owner-shared creds, fallback
    TTL 1 h when no expiresAt); the own-fetch path caches via cacheTtlFor
  - RealtimeService: relayCapable + canRelayNow derived from the PARSED
    server list (any url starts with "turn"), not raw contains("turn:");
    owner-shared JSON seeds the kid's disk cache at both use sites
    (poll success + retry on shared creds); retry reuses retryServers
  - versionCode 38 / versionName 1.15.2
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
WORKER = pathlib.Path("/home/z/my-project/signal-alarm-app/cloudflare-backend/src/worker.js")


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


def js_strip(text: str) -> str:
    """JS variant (no char literals to worry about beyond strings)."""
    return strip_code(text)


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
    bal = balance(strip_code(p.read_text(encoding="utf-8")))
    if bal != "OK":
        errors.append(f"UNBALANCED {rel}: {bal}")

# worker.js — authoritative check via node --check (a naive paren counter
# false-positives on JS regex literals containing parens)
import subprocess
if not WORKER.exists():
    errors.append("MISSING FILE: cloudflare-backend/src/worker.js")
else:
    r = subprocess.run(["node", "--check", str(WORKER)],
                       capture_output=True, text=True)
    if r.returncode != 0:
        errors.append(f"WORKER.JS SYNTAX ERROR: {r.stderr.strip()[:300]}")

# ---- symbol presence (file, needle) ------------------------------------
SYMBOLS = [
    # --- v1.15.2: worker expiry honesty ---
    ("WORKER", "expiresAt: now + TURN_CRED_TTL_SEC * 1000"),
    ("WORKER", "const TURN_CACHE_MS = 10 * 3600 * 1000"),
    # --- v1.15.2: TurnCredentials ---
    ("realtime/TurnCredentials.kt", "private const val EXPIRY_SAFETY_MS = 30 * 60 * 1000L"),
    ("realtime/TurnCredentials.kt", "private const val SHARED_FALLBACK_TTL_MS = 60 * 60 * 1000L"),
    ("realtime/TurnCredentials.kt", "val ttlMs = obj.optLong(\"ttlMs\", CACHE_TTL_MS)"),
    ("realtime/TurnCredentials.kt", "private fun writeCache(context: Context, json: String, ttlMs: Long = CACHE_TTL_MS)"),
    ("realtime/TurnCredentials.kt", "private fun cacheTtlFor(json: String, fallbackMs: Long = CACHE_TTL_MS): Long"),
    ("realtime/TurnCredentials.kt", "writeCache(context, fetched, cacheTtlFor(fetched))"),
    ("realtime/TurnCredentials.kt", "if (expiresAt > 0L) out.put(\"expiresAt\", expiresAt)"),
    ("realtime/TurnCredentials.kt", "fun seedFromShared(context: Context, json: String?)"),
    ("realtime/TurnCredentials.kt", "writeCache(context, json, cacheTtlFor(json, SHARED_FALLBACK_TTL_MS))"),
    # --- v1.15.2: RealtimeService parsed-list capability + seeding ---
    ("realtime/RealtimeService.kt", "extraIceServers.any { s -> s.urls.any { it.startsWith(\"turn\") } }"),
    ("realtime/RealtimeService.kt", "retryServers.any { s -> s.urls.any { it.startsWith(\"turn\") } }"),
    ("realtime/RealtimeService.kt", "TurnCredentials.seedFromShared(applicationContext, it)"),
    ("realtime/RealtimeService.kt", "TurnCredentials.seedFromShared(applicationContext, retryJson)"),
    ("realtime/RealtimeService.kt", "buildEngine(true, retryServers)"),
    ("realtime/RealtimeService.kt", "Dynamic ICE list has no TURN entries"),
    # --- v1.15.1 regressions still in place ---
    ("realtime/RealtimeSignaling.kt", "val ownerIce: String? = null"),
    ("realtime/RealtimeSignaling.kt", "suspend fun setOwnerIce"),
    ("realtime/RealtimeSignaling.kt", "suspend fun getOwnerIce"),
    ("realtime/RealtimeService.kt", "turn: available via OWNER-SHARED credentials"),
    ("realtime/RealtimeService.kt", "Constants.RT_OWNER_ICE_WAIT_MS"),
    ("realtime/RealtimeClient.kt", "RealtimeSignaling.setOwnerIce(sessionId, json)"),
    ("util/Constants.kt", "const val RT_OWNER_ICE_WAIT_MS = 6_000L"),
    # --- v1.15.0 regressions still in place ---
    ("realtime/RealtimeClient.kt", "private fun failureDiag(): String"),
    ("realtime/RealtimeClient.kt", "createPcAndAnswer(sessionId, offer, forceRelay = isRetry)"),
    ("ui/sender/SenderViewModel.kt", "override fun onPairInfo(info: String)"),
]
for rel, needle in SYMBOLS:
    if rel == "WORKER":
        p = WORKER
        if not p.exists():
            errors.append(f"MISSING FILE for symbol: worker.js")
            continue
    else:
        p = ROOT / rel
        if not p.exists():
            errors.append(f"MISSING FILE for symbol: {rel}")
            continue
    if needle not in p.read_text(encoding="utf-8"):
        errors.append(f"SYMBOL MISSING {rel}: {needle!r}")

# ---- old-pattern removal checks ----------------------------------------
GONE = [
    # raw contains("turn:") capability checks are gone
    ("realtime/RealtimeService.kt", "val relayCapable = turnJson?.contains(\"turn:\") == true"),
    ("realtime/RealtimeService.kt", "val canRelayNow = retryJson?.contains(\"turn:\") == true"),
    # the worker must no longer serve an 11 h cache window
    ("WORKER", "const TURN_CACHE_MS = 11 * 3600 * 1000"),
    # the old blind-TTL cache write in the fetch path is gone
    ("realtime/TurnCredentials.kt", "writeCache(context, fetched)\n"),
    # duplicate parse inside the retry branch is gone
    ("realtime/RealtimeService.kt", "val retryServers =\n                                        RealtimeEngine.parseIceServersJson(retryJson).orEmpty()"),
]
for rel, needle in GONE:
    if rel == "WORKER":
        p = WORKER
    else:
        p = ROOT / rel
    if not p.exists():
        errors.append(f"MISSING FILE for gone-pattern: {rel}")
        continue
    if needle in p.read_text(encoding="utf-8"):
        errors.append(f"OLD PATTERN STILL PRESENT {rel}: {needle!r}")

# ---- gradle version -----------------------------------------------------
gradle = GRADLE.read_text(encoding="utf-8")
if 'versionCode = 38' not in gradle:
    errors.append("GRADLE: versionCode 38 missing")
if 'versionName = "1.15.2"' not in gradle:
    errors.append('GRADLE: versionName "1.15.2" missing')

if errors:
    print("FAIL:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"PASS: {len(FILES)} kotlin files + worker.js balanced, "
      f"{len(SYMBOLS)} symbols present, {len(GONE)} old patterns gone, "
      f"version 1.15.2/38 OK")
