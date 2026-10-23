#!/usr/bin/env python3
"""v1.21.7 pre-flight checks — History duplicate-key crash fix.

Fix summary:
  1. SignalHistoryStore.load(): dedupe a poisoned on-disk file by signalId
     (keep newest by receivedAt) so the crash heals on first launch.
  2. SignalHistoryStore.append(): removeAll same-id + prepend (replace,
     never duplicate).
  3. HistoryScreen: defensive distinctBy before LazyColumn keying.

Checks: brace/paren balance on both edited files + symbol presence for
the new logic + v1.21.6 survivors still intact (two-layer wake ladder,
kid-aware texts, hybrid chunk writes) + version bump.
"""
import sys

REPO = "/home/z/my-project/signal-alarm-app"

def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()

def balance(src, name):
    # strip line comments / strings (rough but effective for these files)
    out = []
    in_str = False
    in_lc = False
    prev = ""
    for ch in src:
        if in_lc:
            if ch == "\n":
                in_lc = False
                out.append(ch)
            continue
        if in_str:
            if ch == '"' and prev != '\\':
                in_str = False
            prev = ch
            continue
        if ch == '"':
            in_str = True
            prev = ch
            continue
        if ch == '/' and prev == '/':
            in_lc = True
            out.pop()  # remove the first '/'
            prev = ch
            continue
        out.append(ch)
        prev = ch
    clean = "".join(out)
    problems = []
    for o, c in (("(", ")"), ("{", "}"), ("[", "]")):
        if clean.count(o) != clean.count(c):
            problems.append(f"{o}{c}: {clean.count(o)} vs {clean.count(c)}")
    if problems:
        print(f"FAIL {name}: unbalanced {problems}")
        return False
    print(f"OK   {name}: braces/parens balanced")
    return True

def symbols(path, must_have, name):
    src = read(path)
    missing = [s for s in must_have if s not in src]
    if missing:
        print(f"FAIL {name}: missing {missing}")
        return False
    print(f"OK   {name}: all {len(must_have)} symbols present")
    return True

ok = True

hist_store = f"{REPO}/app/src/main/java/com/signal/receiver/storage/SignalHistoryStore.kt"
hist_screen = f"{REPO}/app/src/main/java/com/signal/receiver/ui/history/HistoryScreen.kt"
ss = f"{REPO}/app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt"
dw = f"{REPO}/app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt"
svm = f"{REPO}/app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"
fsr = f"{REPO}/app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt"
gradle = f"{REPO}/app/build.gradle.kts"

ok &= balance(read(hist_store), "SignalHistoryStore.kt")
ok &= balance(read(hist_screen), "HistoryScreen.kt")

ok &= symbols(hist_store, [
    "v1.21.7 (History crash fix)",
    ".sortedByDescending { it.receivedAt }",
    ".distinctBy { it.signalId }",
    "list.removeAll { it.signalId == signal.signalId }",
    "list.add(0, signal)",
    "DEDUP_KEEP_N",
], "SignalHistoryStore dedupe fix")

ok &= symbols(hist_screen, [
    "val unique = items.distinctBy { it.signalId }",
    "items(unique, key = { it.signalId })",
], "HistoryScreen defensive layer")

# v1.21.6 survivors — must remain untouched
ok &= symbols(ss, ["dimWakeActive", "DimWakeActivity", "WATCH_SCREENSHOT"], "ScreenshotService v1.21.6 ladder")
ok &= symbols(dw, ["WATCH_SCREENSHOT", "isUp", "12_000L"], "DimWakeActivity v1.21.6 modes")
ok &= symbols(svm, ["Device Guard Service", "v1.21.6"], "SenderViewModel kid-aware texts")
ok &= symbols(fsr, ["writeLiveChunk", "live_chunk"], "hybrid chunk writes")
ok &= symbols(gradle, ['versionCode = 74', 'versionName = "1.21.7"'], "version bump 1.21.7/74")

print("\nALL OK" if ok else "\nFAILURES PRESENT")
sys.exit(0 if ok else 1)
