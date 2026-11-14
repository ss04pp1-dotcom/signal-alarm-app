#!/usr/bin/env python3
"""v1.23.60 (RT-E) local sanity: brace/paren/bracket balance + quote
balance on every edited Kotlin file, plus the leftover-reference scan
(old function names that must no longer be called from the live lanes)."""
import sys

FILES = [
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/live/LiveStreamService.kt",
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/files/FileService.kt",
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/location/LocationService.kt",
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt",
    "/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver/util/Constants.kt",
    "/home/z/my-project/signal-alarm-app/app/build.gradle.kts",
]

def strip_strings_and_comments(text):
    out = []
    i, n = 0, len(text)
    in_line_comment = in_block_comment = in_char = False
    while i < n:
        c = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if c == "\n":
                in_line_comment = False
                out.append(c)
            i += 1
            continue
        if in_block_comment:
            if c == "*" and nxt == "/":
                in_block_comment = False
                i += 2
                continue
            i += 1
            continue
        if in_char:
            if c == "\\":
                i += 2
                continue
            if c == "'":
                in_char = False
            i += 1
            continue
        if c == "/" and nxt == "/":
            in_line_comment = True
            i += 2
            continue
        if c == "/" and nxt == "*":
            in_block_comment = True
            i += 2
            continue
        if c == "'":
            in_char = True
            i += 1
            continue
        if c == '"':
            # raw string or normal string
            if text[i : i + 3] == '"""':
                j = text.find('"""', i + 3)
                i = (j + 3) if j != -1 else n
                continue
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    break
                j += 1
            i = j + 1
            continue
        out.append(c)
        i += 1
    return "".join(out)

ok = True
for path in FILES:
    with open(path, encoding="utf-8") as f:
        raw = f.read()
    code = strip_strings_and_comments(raw)
    stack = []
    pairs = {")": "(", "]": "[", "}": "{"}
    err = None
    for idx, ch in enumerate(code):
        if ch in "([{":
            stack.append(ch)
        elif ch in ")]}":
            if not stack or stack[-1] != pairs[ch]:
                line = code[:idx].count("\n") + 1
                err = f"unbalanced '{ch}' near code line {line}"
                break
            stack.pop()
    if err is None and stack:
        err = f"unclosed '{stack[-1]}'"
    print(("OK   " if err is None else "FAIL ") + path.split("/")[-1] + ("" if err is None else "  " + err))
    ok = ok and err is None

# leftover-reference scan: the five live lanes must call the resilient
# ladder now, not the bare direct write
must_not = [
    ("LiveStreamService.kt", ".writeLiveChunk(streamId, mySeq, KIND_"),
    ("FileService.kt", ".writeLiveChunk(signalId, seq, KIND_FILE, b64)"),
    ("FileService.kt", ".writeLiveChunk(signalId, 0, KIND_FILE, b64)"),
    ("FileService.kt", ".updateSignalFileDone(signalId, done)"),
    ("FileService.kt", ".updateSignalFileDone(signalId, done.toString())"),
]
for fname, needle in must_not:
    path = [p for p in FILES if p.endswith(fname)][0]
    with open(path, encoding="utf-8") as f:
        raw = f.read()
    hit = needle in raw
    print(("OK   " if not hit else "FAIL ") + f"no leftover call {needle!r} in {fname}")
    ok = ok and not hit

# the resilient calls must exist
must_have = [
    ("LiveStreamService.kt", ".writeLiveChunkResilient(streamId, mySeq, KIND_AUDIO, b64)"),
    ("LiveStreamService.kt", ".writeLiveChunkResilient(streamId, mySeq, KIND_VIDEO, b64)"),
    ("LiveStreamService.kt", ".writeLiveChunkResilient(streamId, mySeq, KIND_SCREEN, b64)"),
    ("FileService.kt", ".writeLiveChunkResilient(signalId, seq, KIND_FILE, b64)"),
    ("FileService.kt", ".writeLiveChunkResilient(signalId, 0, KIND_FILE, b64)"),
    ("FileService.kt", ".updateSignalFileDoneResilient(signalId, done)"),
    ("FileService.kt", ".updateSignalFileDoneResilient(signalId, done.toString())"),
    ("FirestoreRepository.kt", "suspend fun writeLiveChunkResilient("),
    ("FirestoreRepository.kt", "suspend fun updateSignalFileDoneResilient("),
    ("FirestoreRepository.kt", "suspend fun updateSignalFileDoneViaBridge("),
    ("LocationService.kt", "withTimeoutOrNull(25_000L)"),
]
for fname, needle in must_have:
    path = [p for p in FILES if p.endswith(fname)][0]
    with open(path, encoding="utf-8") as f:
        raw = f.read()
    hit = needle in raw
    print(("OK   " if hit else "FAIL ") + f"required call {needle!r} present in {fname}")
    ok = ok and hit

# version bump
with open("/home/z/my-project/signal-alarm-app/app/build.gradle.kts", encoding="utf-8") as f:
    g = f.read()
v_ok = 'versionCode = 178' in g and 'versionName = "1.23.60"' in g
print(("OK   " if v_ok else "FAIL ") + "version 1.23.60 / code 178")
ok = ok and v_ok

print("\nSANITY:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
