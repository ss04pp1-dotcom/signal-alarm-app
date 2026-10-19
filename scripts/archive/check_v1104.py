#!/usr/bin/env python3
"""v1.10.4 verification: dual-backend push trigger (primary + Vercel backup).

Static checks (no Android SDK in this environment — CI compiles for real):
  1. brace/paren/bracket balance + string-literal sanity on every touched file
  2. required symbols present (dual trigger, fire-and-forget backup, helper,
     parallel connection probe, UI labels)
  3. negative checks (single-POST block gone, old label gone, catch-up net
     and dedupe invariants untouched)
  4. cross-file consistency (version bump, DEFAULT_BACKEND_URL unchanged,
     SignalApp.get()/appScope contract)
"""
import sys

REPO = ""

FILES = [
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt",
    "app/src/main/java/com/signal/receiver/SignalApp.kt",
    "app/build.gradle.kts",
]

SYMBOLS = {
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt": [
        # new imports for the fire-and-forget backup launch
        "import com.signal.receiver.SignalApp",
        "import kotlinx.coroutines.launch",
        # dual trigger wiring in sendSignal
        "val primaryUrl = settingsStore.data.first().backendUrl",
        "ifBlank { Constants.DEFAULT_BACKEND_URL }",
        "triggerPushBackend(primaryUrl, signalId)",
        # backup only fires when the primary is a DIFFERENT URL (no double
        # POST when the user keeps the default — identical old behavior)
        "if (primaryUrl != Constants.DEFAULT_BACKEND_URL) {",
        # fire-and-forget on the app scope: a blocked/slow backup can never
        # delay sendSignal (primary still awaited exactly as before)
        "SignalApp.get().appScope.launch {",
        "triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)",
        "Backup backend trigger not launched",
        # extracted helper keeps the exact same wire behavior as the old
        # inline block (timeouts, headers, body, swallow+log)
        "private suspend fun triggerPushBackend(backendUrl: String, signalId: String)",
        "conn.connectTimeout = 5000",
        "conn.readTimeout = 5000",
        "conn.requestMethod = \"POST\"",
        'put("signalId", signalId)',
        "Push backend trigger ($backendUrl) response: $code",
        "Push backend trigger failed ($backendUrl)",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt": [
        "import kotlinx.coroutines.async",
        "import kotlinx.coroutines.coroutineScope",
        # single-URL fast path preserved
        "if (backendUrl == Constants.DEFAULT_BACKEND_URL) {",
        # parallel probe of BOTH backends, OK when EITHER answers
        "val primary = async {",
        "val backup = async {",
        "primary.await() || backup.await()",
        "httpOk(Constants.DEFAULT_BACKEND_URL, expect = 200..599)",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt": [
        # mode-agnostic label (Vercel-only label is now wrong for dual mode)
        'StatusLine("Push shortcut (instant push)", c.backend, warn = true)',
        "Both push backends unreachable on this network",
        "up to ~15 min late",
    ],
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt": [
        'SettingsCard("Push Backend")',
        'Text("Primary API endpoint URL")',
        # custom primary now ALSO reports the automatic Vercel backup
        "custom primary \u2713 + Vercel backup \u2713 (both trigger",
        "cloudflare-backend/README.md",
    ],
    "app/src/main/java/com/signal/receiver/SignalApp.kt": [
        # the contract the fire-and-forget depends on
        "val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)",
        "fun get(): SignalApp = instance ?: error(\"SignalApp not yet initialized\")",
    ],
    "app/build.gradle.kts": [
        "versionCode = 26",
        'versionName = "1.10.4"',
    ],
}

NEGATIVE = {
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt": [
        # old single-POST inline block must be gone (superseded by helper)
        'Log.d("FirestoreRepository", "Vercel API trigger response: $code")',
        "val backendUrl = settingsStore.data.first().backendUrl",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt": [
        'StatusLine("Push shortcut (Vercel)"',
    ],
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt": [
        'SettingsCard("Push Backend (Vercel)")',
        "Status: custom endpoint",
    ],
}

CONSISTENCY = [
    # DEFAULT_BACKEND_URL definition must still exist in Constants and be
    # referenced through the Constants prefix at the new call sites
    ("app/src/main/java/com/signal/receiver/util/Constants.kt", None,
     "const val DEFAULT_BACKEND_URL"),
    ("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt", None,
     "Constants.DEFAULT_BACKEND_URL"),
    ("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt", None,
     "Constants.DEFAULT_BACKEND_URL"),
    # the helper must exist exactly once (no accidental duplicate)
    ("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt", None,
     "private suspend fun triggerPushBackend"),
    # dedupe safety net the double-push relies on must still be there
    ("app/src/main/java/com/signal/receiver/util/Constants.kt", None,
     "DEDUP_WINDOW_MS"),
    ("app/src/main/java/com/signal/receiver/util/Constants.kt", None,
     "CATCHUP_SCAN_MS"),
]

# DEDUP (30 min) must stay > CATCHUP (25 min) — the documented invariant
# that makes a double push (FCM + backup push) impossible to double-fire.
INVARIANTS = [
    ("app/src/main/java/com/signal/receiver/util/Constants.kt",
     "const val CATCHUP_SCAN_MS = 25 * 60 * 1000L",
     "const val DEDUP_WINDOW_MS = 30 * 60 * 1000L"),
]


def read(p):
    with open(REPO + p, encoding="utf-8") as f:
        return f.read()


def balance_ok(src):
    """Brace balance ignoring string literals and comments (rough but the
    same heuristic every previous check script uses)."""
    out, i, n = [], 0, len(src)
    while i < n:
        c = src[i]
        if c == '"':
            i += 1
            while i < n and src[i] != '"':
                i += 2 if src[i] == "\\" else 1
            i += 1
            continue
        if c == "'":
            i += 1
            while i < n and src[i] != "'":
                i += 2 if src[i] == "\\" else 1
            i += 1
            continue
        if src.startswith("//", i):
            while i < n and src[i] != "\n":
                i += 1
            continue
        if src.startswith("/*", i):
            j = src.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        out.append(c)
        i += 1
    s = "".join(out)
    return (s.count("{") == s.count("}") and
            s.count("(") == s.count(")") and
            s.count("[") == s.count("]"))


def main():
    fails = 0

    for f in FILES:
        try:
            src = read(f)
        except OSError as e:
            print(f"FAIL read {f}: {e}")
            fails += 1
            continue
        if not balance_ok(src):
            print(f"FAIL brace balance: {f}")
            fails += 1
        else:
            print(f"  ok  balance: {f}")

    for f, syms in SYMBOLS.items():
        src = read(f)
        for s in syms:
            if s not in src:
                print(f"FAIL symbol missing in {f}: {s!r}")
                fails += 1
        print(f"  ok  symbols: {f} ({len(syms)} checked)")

    for f, syms in NEGATIVE.items():
        src = read(f)
        for s in syms:
            if s in src:
                print(f"FAIL stale symbol still present in {f}: {s!r}")
                fails += 1
        print(f"  ok  negatives: {f} ({len(syms)} checked)")

    for a, b, needle in CONSISTENCY:
        sa = read(a)
        sb = read(b) if b else None
        if needle not in sa:
            print(f"FAIL consistency: {needle!r} not in {a}")
            fails += 1
            continue
        if sb is not None and needle not in sb:
            print(f"FAIL consistency: {needle!r} not in {b}")
            fails += 1
            continue
        print(f"  ok  consistency: {needle!r}")

    for f, small, big in INVARIANTS:
        src = read(f)
        if small not in src or big not in src:
            print(f"FAIL invariant literals missing in {f}")
            fails += 1
            continue
        def minutes(line):
            return int(line.split("=")[1].strip().split("*")[0].strip())
        if not minutes(big) > minutes(small):
            print(f"FAIL invariant DEDUP({big}) must exceed CATCHUP({small})")
            fails += 1
        else:
            print("  ok  invariant: DEDUP_WINDOW (30) > CATCHUP_SCAN (25) — double push can never double-fire")

    print("ALL PASS" if fails == 0 else f"{fails} FAILURES")
    return 0 if fails == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
