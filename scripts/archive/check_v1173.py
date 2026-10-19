#!/usr/bin/env python3
"""v1.17.3 pre-flight checker — AUDIT FIXES F1-F5.

F1 realtime screen black/frozen : kid pump 5-streak guard + instant DC
                                 notice + owner data-channel-frames
                                 watchdog + capfail: handler
F2 live video/audio silent death: video 5-streak guard + audio honest
                                 failure on filled<=0
F3 TURN memoryCache never expires -> memory TTL (dies with disk entry)
F4 late old-finally releaseMic() kills a NEWER stream's mic -> local
   release + generation guard
F5 duplicate wake during warm-hold restarts a terminal session ->
   guard extended to the warm-hold window

Walks every touched Kotlin file: brace/paren balance + the new symbols
present + the OLD buggy patterns gone. Exits non-zero on the first miss.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"

CHECKS = [
    # ---------------- F1 kid side: RealtimeService pump + F5 warm-hold guard
    ("realtime/RealtimeService.kt", [
        # F5: guard now covers the warm-hold window
        (r"if \(sessionId == currentSessionId && sessionJob != null\)", "sym",
         "F5 duplicate-wake guard covers running AND warm-hold"),
        (r"sessionId == currentSessionId && sessionJob\?\.isActive == true", "abs",
         "F5 old isActive-only duplicate-wake guard gone"),
        # F1: kid pump streak guard
        (r"var consecutiveFailures = 0", "sym", "F1 pump failure counter"),
        (r"consecutiveFailures >= 5", "sym", "F1 pump 5-streak abort"),
        (r"sendScreenCaptureError\(", "sym", "F1 instant DC notice to owner"),
        (r"this@coroutineScope\.cancel\(\"screen capture failed\"\)", "sym",
         "F1 pump ends the session scope"),
        (r"accessibility screenshot API stopped delivering", "sym",
         "F1 kid diag line"),
    ]),
    # ---------------- F1 engine: capfail sender
    ("realtime/RealtimeEngine.kt", [
        (r"fun sendScreenCaptureError\(reason: String\)", "sym",
         "F1 screen-capture error sender"),
        (r"sendText\(\"capfail:\$reason\"\)", "sym", "F1 capfail: wire format"),
        (r"fun sendCameraError\(reason: String\)", "sym",
         "v1.17.0 camfail path untouched"),
    ]),
    # ---------------- F1 owner side: RealtimeClient watchdog + capfail
    ("realtime/RealtimeClient.kt", [
        (r"@Volatile private var gotDataChannelFrame = false", "sym",
         "F1 binary-frame flag"),
        (r"@Volatile private var screenWatchdogStarted = false", "sym",
         "F1 single-arm flag"),
        (r"gotDataChannelFrame = true", "sym", "F1 flag set on binary message"),
        (r"message\.startsWith\(\"capfail:\"\)", "sym", "F1 capfail handler"),
        (r"private fun startScreenFramesWatchdog\(\)", "sym",
         "F1 owner watchdog"),
        (r"kind == RealtimeService\.KIND_SCREEN \|\|", "sym",
         "F1 watchdog armed for screen kinds"),
        (r"kind == RealtimeService\.KIND_SCREEN_AUDIO\n\s*\) startScreenFramesWatchdog\(\)", "sym",
         "F1 watchdog arming call"),
        (r"if \(screenWatchdogStarted\) return", "sym",
         "F1 watchdog never double-armed"),
        (r"private fun startNoFramesWatchdog\(\)", "sym",
         "v1.17.0 camera watchdog untouched"),
        (r"framesDecodedNow\(\)", "sym", "v1.17.0 RTP stats helper untouched"),
    ]),
    # ---------------- F2 + F4: LiveStreamService
    ("live/LiveStreamService.kt", [
        # F2 video
        (r"\"live_video_capture_failed\"", "sym", "F2 video failure reason"),
        (r"var consecutiveFailures = 0", "sym", "F2 video streak counter"),
        # F2 audio
        (r"\"live_audio_mic_failed\"", "sym", "F2 audio no-data reason"),
        (r"\"live_audio_stopped_early\"", "sym", "F2 audio mid-death reason"),
        (r"if \(filled <= 0\) \{\n\s*// v1\.17\.3 \(audit F2\)", "sym",
         "F2 audio honest break"),
        (r"if \(filled <= 0\) break", "abs", "F2 old silent break gone"),
        # F4
        (r"if \(generation\.get\(\) == myGen\) releaseMic\(\)", "sym",
         "F4 generation-guarded releaseMic in runStream finally"),
        (r"if \(audioRecord === record\) audioRecord = null", "sym",
         "F4 streamAudio nulls shared field only when it is ours"),
        # F4 regression check: the ONLY unguarded releaseMic() calls left
        # are stopStreamInternally + onDestroy (stopFromRemote ->
        # stopStreamInternally). Count them explicitly below.
    ]),
    # ---------------- F3: TurnCredentials memory expiry
    ("realtime/TurnCredentials.kt", [
        (r"memoryCacheExpiresAt = 0L", "sym", "F3 memory expiry field"),
        (r"private fun rememberInMemory\(", "sym", "F3 memory cache setter"),
        (r"now >= memoryCacheExpiresAt", "sym", "F3 memory expiry check"),
        (r"private fun readCache\(context: Context\): Pair<String, Long>\?", "sym",
         "F3 readCache returns remaining life"),
        (r"rememberInMemory\(cached\.first, cached\.second\)", "sym",
         "F3 memory dies with the disk entry"),
        (r"rememberInMemory\(json, SHARED_FALLBACK_TTL_MS\)", "sym",
         "F3 shared-seed path uses expiry too"),
        (r"memoryCache = json\s*$\n(?!\s*memoryCacheExpiresAt)", "abs",
         "F3 raw forever-cache write gone (setter pairs it with expiry)"),
        (r"^\s*memoryCache = cached$", "abs", "F3 raw disk->memory copy gone"),
        (r"^\s*memoryCache = fetched$", "abs", "F3 raw fetch->memory copy gone"),
        (r"private fun writeCache\(", "sym", "disk cache writer untouched"),
        (r"cacheTtlFor\(json, fallbackMs", "sym", "real-life TTL reuse"),
    ]),
    # ---------------- owner failure texts
    ("ui/sender/SenderViewModel.kt", [
        (r"\"live_video_capture_failed\" ->", "sym", "video capture text"),
        (r"\"live_audio_mic_failed\" ->", "sym", "audio mic text"),
        (r"\"live_audio_stopped_early\" ->", "sym", "audio early-stop text"),
        (r"\"screen_capture_failed\" ->", "sym", "screen capture text"),
        (r"private fun friendlyLiveFailure\(", "sym", "mapper intact"),
    ]),
]

# Files that must stay brace/paren balanced (all touched files).
BALANCE_FILES = [c[0] for c in CHECKS] + [
    "realtime/RealtimeSignaling.kt",  # untouched, sanity
]


def strip_comments_and_strings(src: str) -> str:
    """Remove // comments, /* */ blocks and string literals (rough but
    effective for brace counting — escapes handled)."""
    out = []
    i, n = 0, len(src)
    mode = None  # None | 'line' | 'block' | 'str' | 'tstr'
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if mode is None:
            if c == "/" and nxt == "/":
                mode = "line"; i += 2; continue
            if c == "/" and nxt == "*":
                mode = "block"; i += 2; continue
            if c == '"':
                mode = "str"; i += 1; continue
            if c == "'":
                mode = "chr"; i += 1; continue
            out.append(c); i += 1
        elif mode == "line":
            if c == "\n":
                out.append("\n"); mode = None
            i += 1
        elif mode == "block":
            if c == "*" and nxt == "/":
                mode = None; i += 2; continue
            if c == "\n":
                out.append("\n")
            i += 1
        elif mode == "str":
            if c == "\\":
                i += 2; continue
            if c == '"':
                mode = None
            i += 1
        elif mode == "chr":
            if c == "\\":
                i += 2; continue
            if c == "'":
                mode = None
            i += 1
    return "".join(out)


def balance_ok(src: str) -> bool:
    s = strip_comments_and_strings(src)
    return (s.count("{") == s.count("}") and
            s.count("(") == s.count(")") and
            s.count("[") == s.count("]"))


def main() -> int:
    failures = 0
    for rel, checks in CHECKS:
        path = APP / rel
        if not path.exists():
            print(f"MISSING FILE: {path}")
            failures += 1
            continue
        src = path.read_text(encoding="utf-8")
        for pattern, kind, desc in checks:
            found = re.search(pattern, src, re.MULTILINE) is not None
            ok = found if kind == "sym" else not found
            status = "OK " if ok else "FAIL"
            print(f"[{status}] {rel}: {desc}")
            if not ok:
                failures += 1
    for rel in BALANCE_FILES:
        path = APP / rel
        if not path.exists():
            print(f"MISSING FILE: {path}")
            failures += 1
            continue
        src = path.read_text(encoding="utf-8")
        if balance_ok(src):
            print(f"[OK ] {rel}: brace/paren balance")
        else:
            print(f"[FAIL] {rel}: brace/paren IMBALANCE")
            failures += 1

    # F4 exact-count check: unguarded releaseMic() calls must be exactly 2
    # (stopStreamInternally + onDestroy); guarded + conditional ones don't count.
    lss = (APP / "live" / "LiveStreamService.kt").read_text(encoding="utf-8")
    body = strip_comments_and_strings(lss)
    total_calls = len(re.findall(r"\breleaseMic\(\)", body))
    guarded = len(re.findall(r"== myGen\) releaseMic\(\)", body))
    ours_null = len(re.findall(r"audioRecord === record", body))
    print(f"[INFO] LiveStreamService: releaseMic() calls={total_calls} "
          f"(guarded runStream finally={guarded}, expected total 3: "
          f"guarded 1 + stopStreamInternally 1 + onDestroy-adjacent 1... "
          f"see below)")
    # total expected: 1 guarded (runStream) + 1 (stopStreamInternally) + 1 (onDestroy)
    if total_calls != 3 or guarded != 1:
        print(f"[FAIL] LiveStreamService: expected 3 releaseMic() calls "
              f"(1 generation-guarded + 2 intentional), got {total_calls} "
              f"with {guarded} guarded")
        failures += 1
    else:
        print("[OK ] LiveStreamService: releaseMic() call topology correct")
    if ours_null != 1:
        print(f"[FAIL] streamAudio ours-null check count={ours_null}, expected 1")
        failures += 1
    else:
        print("[OK ] streamAudio ours-null check present")

    print()
    if failures:
        print(f"FAILED: {failures} check(s)")
        return 1
    print("ALL CHECKS PASSED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
