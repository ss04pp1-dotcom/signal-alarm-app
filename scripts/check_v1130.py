#!/usr/bin/env python3
"""v1.13.0 static sanity check: brace/paren balance + symbol presence."""
import sys, pathlib

ROOT = pathlib.Path("/home/z/my-project/signal-alarm-app/app/src/main/java/com/signal/receiver")
FILES = [
    "util/Constants.kt",
    "realtime/RealtimeService.kt",
    "realtime/RealtimeClient.kt",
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
    "util/Constants.kt": [
        "WAKE_RETRY_INTERVAL_MS", "WAKE_RETRY_MAX_PUSHES = 7", "FILES_WAKE_MAX_PUSHES = 3",
    ],
    "realtime/RealtimeService.kt": [
        "currentSessionId", "duplicate wake for running session",
    ],
    "realtime/RealtimeClient.kt": [
        "wakeTimeoutMs", "negotiating", "The phone is up",
    ],
    "ui/sender/SenderViewModel.kt": [
        "rtWakeRetryLoop", "rtWakeBudgetMs", "phoneAnswered",
        "liveWakeJob", "liveWakeIds", "livePickedUp", "liveSeenDocs",
        "startLiveCollectorFor", "startLiveWatcherFor", "cancelLiveJobs",
        "receiverLastSeenMin", "wake push $push/", "Still waking the phone",
        "negotiating",
        # old symbols that must be GONE (renamed/replaced)
    ],
    "ui/sender/SenderScreen.kt": [
        "receiverLastSeenMin", "linking…", "waking…",
    ],
}

for rel, symbols in CHECKS.items():
    text = (ROOT / rel).read_text()
    for sym in symbols:
        if sym not in text:
            print(f"MISSING SYMBOL '{sym}' in {rel}"); fail += 1

# symbols that must NO LONGER exist (stale references to removed members)
STALE = {
    "ui/sender/SenderViewModel.kt": [
        "liveJob", "liveStatusJob", "liveSeenSeq",
        "collectLiveChunks(", "watchLiveSignal(",
    ],
}
for rel, symbols in STALE.items():
    text = (ROOT / rel).read_text()
    for sym in symbols:
        if sym in text:
            print(f"STALE SYMBOL '{sym}' still present in {rel}"); fail += 1

if fail:
    print(f"\nFAILED: {fail} problem(s)"); sys.exit(1)
print("ALL v1.13.0 CHECKS PASS")
