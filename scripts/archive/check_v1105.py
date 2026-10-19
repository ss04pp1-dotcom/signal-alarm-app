#!/usr/bin/env python3
"""v1.10.5 verification: FIXED push backends (no user-editable URL anywhere).

Static checks (no Android SDK in this environment — CI compiles for real):
  1. brace/paren/bracket balance on every touched file
  2. required symbols (both fixed URLs wired into send + probe + settings UI)
  3. negative checks (NO editable URL anywhere: no setBackendUrl, no
     backend_url DataStore key, no URL OutlinedTextField, no settings read
     in the send path)
  4. cross-file consistency (single primary URL literal in exactly 1 place,
     version bump, live Worker URL matches the deployed one)
"""
import sys

REPO = ""

FILES = [
    "app/src/main/java/com/signal/receiver/util/Constants.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/storage/SettingsStore.kt",
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/build.gradle.kts",
]

# The Worker URL as deployed by .github/workflows/deploy-worker.yml run
# 39097597621 (verified live: 404 {"error":"Signal not found"} in ~500 ms).
LIVE_WORKER_URL = "https://signal-alarm-push.salman61902.workers.dev/api/send"
VERCEL_URL = "https://signal-alarm-app-peach.vercel.app/api/send"

SYMBOLS = {
    "app/src/main/java/com/signal/receiver/util/Constants.kt": [
        f'const val PUSH_PRIMARY_URL = "{LIVE_WORKER_URL}"',
        f'const val DEFAULT_BACKEND_URL = "{VERCEL_URL}"',
    ],
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt": [
        # primary awaited inline (unchanged timing contract)
        "triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)",
        # backup fire-and-forget on app scope
        "SignalApp.get().appScope.launch {",
        "triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)",
        "private suspend fun triggerPushBackend(",
    ],
    "app/src/main/java/com/signal/receiver/storage/SettingsStore.kt": [
        "// v1.10.5: setBackendUrl + the backend_url key REMOVED",
    ],
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsViewModel.kt": [
        # state field gone from both the UI model and the mapping
        "defaultBehavior = s.defaultBehavior,",
    ],
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt": [
        # fixed read-only info card
        'SettingsCard("Push Backend")',
        'InfoRow("Primary (Cloudflare)", Constants.PUSH_PRIMARY_URL)',
        'InfoRow("Backup (Vercel)", Constants.DEFAULT_BACKEND_URL)',
        "These are fixed and cannot be changed.",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt": [
        "import kotlinx.coroutines.async",
        "import kotlinx.coroutines.coroutineScope",
        "httpOk(Constants.PUSH_PRIMARY_URL, expect = 200..599)",
        "httpOk(Constants.DEFAULT_BACKEND_URL, expect = 200..599)",
        "primary.await() || backup.await()",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt": [
        'StatusLine("Push shortcut (instant push)", c.backend, warn = true)',
    ],
    "app/build.gradle.kts": [
        "versionCode = 27",
        'versionName = "1.10.5"',
    ],
}

NEGATIVE = {
    # NOTHING editable / persisted about backend URLs may remain anywhere.
    "app/src/main/java/com/signal/receiver": [
        "fun setBackendUrl",
        "stringPreferencesKey(\"backend_url\")",
        "val backendUrl: String",          # AppSettings field (old)
        "backendUrl = s.backendUrl",       # ViewModel mapping (old)
        "onValueChange = { viewModel.setBackendUrl(it) }",
        "Reset to Default API",
        'label = { Text("Primary API endpoint URL") }',
        "settingsStore.data.first().backendUrl",   # send-path read (old)
    ],
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsScreen.kt": [
        "import androidx.compose.material3.OutlinedTextField",
    ],
}

CONSISTENCY = [
    # the Worker URL literal must appear EXACTLY once (Constants) — all other
    # references go through Constants.PUSH_PRIMARY_URL
    (LIVE_WORKER_URL, 1),
    # the Vercel URL literal must appear EXACTLY once (Constants)
    (VERCEL_URL, 1),
]


def read(p):
    with open(REPO + p, encoding="utf-8") as f:
        return f.read()


def read_dir(d):
    import glob
    out = []
    for p in glob.glob(d + "/**/*.kt", recursive=True):
        out.append((p, open(p, encoding="utf-8").read()))
    return out


def balance_ok(src):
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

    for d, syms in NEGATIVE.items():
        if d.endswith(".kt"):
            files = [(d, read(d))]
        else:
            files = read_dir(d)
        for s in syms:
            hits = [p for p, src in files if s in src]
            if hits:
                print(f"FAIL stale symbol {s!r} still present in: {hits}")
                fails += 1
        n_files = len(files)
        print(f"  ok  negatives: {d} ({len(syms)} patterns across {n_files} files)")

    # URL literal count across ALL Kotlin sources
    import glob
    all_src = ""
    for p in glob.glob("app/src/**/*.kt", recursive=True):
        all_src += open(p, encoding="utf-8").read()
    for lit, want in CONSISTENCY:
        got = all_src.count(lit)
        if got != want:
            print(f"FAIL URL literal {lit!r} appears {got}x (want exactly {want})")
            fails += 1
        else:
            print(f"  ok  URL literal appears exactly {want}x: {lit}")

    print("ALL PASS" if fails == 0 else f"{fails} FAILURES")
    return 0 if fails == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
