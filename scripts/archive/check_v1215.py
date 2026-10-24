#!/usr/bin/env python3
"""v1.21.5 pre-flight scanner: brace/paren/bracket balance + string literal
integrity for every modified Kotlin file, plus symbol presence checks."""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/camera/CameraService.kt",
    "app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt",
    "app/src/main/java/com/signal/receiver/audio/AudioService.kt",
    "app/src/main/java/com/signal/receiver/audio/PendingAudioWorker.kt",
    "app/src/main/java/com/signal/receiver/audio/PendingAudioCrypto.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/live/LiveStreamService.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/storage/OwnerMediaStore.kt",
    "app/src/main/java/com/signal/receiver/firebase/FcmService.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt",
]

def scan(path):
    src = open(path, encoding="utf-8").read()
    # Strip comments and string/char literals (preserving quotes) so braces
    # inside them do not count. Handles nested block comments + KDoc.
    out, i, n = [], 0, len(src)
    mode = None  # None | 'line' | 'block' | 'str' | 'tstr' | 'char'
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if mode is None:
            if c == "/" and nxt == "/":
                mode = "line"; i += 2; continue
            if c == "/" and nxt == "*":
                mode = "block"; i += 2; continue
            if c == '"':
                if src[i - 1:i] == '"' and out and out[-1] == '"':
                    pass
                mode = "tstr" if (i > 0 and src[i - 1] not in "() ,=[{:+-*/%<>!&|;") else "str"
                # simpler: raw strings start with \"\"\" — detect triple
                mode = None
                if src[i:i + 3] == '"""':
                    mode = "tstr"; out.append('""'); i += 3; continue
                mode = "str"; out.append('""'); i += 1; continue
            if c == "'":
                mode = "char"; out.append("'"); i += 1; continue
            out.append(c); i += 1; continue
        if mode == "line":
            if c == "\n":
                mode = None; out.append("\n")
            i += 1; continue
        if mode == "block":
            if c == "*" and nxt == "/":
                mode = None; i += 2; continue
            if c == "\n":
                out.append("\n")
            i += 1; continue
        if mode == "str":
            if c == "\\":
                i += 2; continue
            if c == '"':
                mode = None; out.append('""'); i += 1; continue
            i += 1; continue
        if mode == "tstr":
            if src[i:i + 3] == '"""':
                mode = None; out.append('""'); i += 3; continue
            i += 1; continue
        if mode == "char":
            if c == "\\":
                i += 2; continue
            if c == "'":
                mode = None; out.append("'"); i += 1; continue
            i += 1; continue
    clean = "".join(out)
    # unterminated literal check
    if mode is not None:
        return f"UNTERMINATED literal/comment (mode={mode})"
    for o, cl in [("{", "}"), ("(", ")"), ("[", "]")]:
        if clean.count(o) != clean.count(cl):
            return f"UNBALANCED {o}{cl}: {clean.count(o)} vs {clean.count(cl)}"
    return None

ok = True
for f in FILES:
    err = scan(f)
    if err:
        ok = False
        print(f"FAIL {f}: {err}")
    else:
        print(f"OK   {f}")

# Symbol presence checks
SYMBOLS = {
    "app/src/main/java/com/signal/receiver/camera/CameraService.kt": [
        "fun stopIfRunning(): Boolean", "camera_replaced_by_newer_command",
        "acquire(200_000L)", "instance = null",
    ],
    "app/src/main/java/com/signal/receiver/audio/AudioService.kt": [
        "fun stopIfRunning(): Boolean", "audio_replaced_by_newer_command",
        "PendingAudioCrypto.writeEncrypted", "catch (ce: CancellationException)",
        "stopForReplacement", "instance = this", "instance = null",
    ],
    "app/src/main/java/com/signal/receiver/audio/PendingAudioWorker.kt": [
        "PendingAudioCrypto.readDecrypted",
    ],
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt": [
        "AudioService.stopIfRunning()", "CameraService.stopIfRunning()",
        "if (stoppedOneShot) {", "delay(1_200L)",
    ],
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt": [
        "private fun submitToExecutor(task: () -> Unit)",
        "return@submitToExecutor", "dcOpened = false",
        "RealtimeSignaling.setStatus(sid, \"failed\")",
        "Thread.sleep(2_000L)",
    ],
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt": [
        "onRemoteAnswer rejected", "onRemoteCandidate rejected",
    ],
    "app/src/main/java/com/signal/receiver/live/LiveStreamService.kt": [
        "AudioService.stopIfRunning()", "CameraService.stopIfRunning()",
        "settleMs: Long = 0L",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt": [
        "decodePayloadWithKeyRetry", "fun flush(): List<Triple<Int, String, String>>",
        "liveReorderers", "withTimeoutOrNull(10_000L)",
        "camera_replaced_by_newer_command", "audio_replaced_by_newer_command",
        "the cloud copy was KEPT",
    ],
    "app/src/main/java/com/signal/receiver/storage/OwnerMediaStore.kt": [
        ": Boolean = write(", "target.exists() && target.length() == bytes.size.toLong()",
    ],
    "app/src/main/java/com/signal/receiver/firebase/FcmService.kt": [
        "SignalStatus.delivered", "readSignalStatus(signal.signalId)",
    ],
    "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt": [
        "Fallback skipping stale account_link", "if (deviceId.isBlank()) return",
    ],
    "app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt": [
        "withTimeoutOrNull(60_000L)",
    ],
}
print("\n--- symbol checks ---")
for f, syms in SYMBOLS.items():
    src = open(f, encoding="utf-8").read()
    for s in syms:
        if s not in src:
            ok = False
            print(f"FAIL {f}: missing [{s}]")
        else:
            print(f"OK   {f}: [{s[:50]}]")

print("\nRESULT:", "ALL PASS" if ok else "FAILURES FOUND")
sys.exit(0 if ok else 1)
