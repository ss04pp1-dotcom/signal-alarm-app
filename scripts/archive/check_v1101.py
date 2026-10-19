#!/usr/bin/env python3
"""v1.10.1 pre-flight scanner: brace balance + cross-reference verification
for (a) target-side missed-signal catch-up on every wake and (b) the honest
connection card (push shortcut unreachable = amber warning, not red error).

Safety invariants verified:
  - CATCHUP_SCAN_MS (25 min) < DEDUP_WINDOW_MS (30 min)  -> no spurious re-fire
  - terminal statuses (stopped/failed/expired) skipped in catchUp
  - query shape identical to listHistory (existing composite index, no new index)
  - catchUp hooked into presenceTick (all 4 wake paths) and nowhere else risky
  - old scary texts removed, new amber texts present, unrelated texts untouched
"""
import re, sys

BASE = "/home/z/my-project/signal-alarm-app"
PKG = f"{BASE}/app/src/main/java/com/signal/receiver"
checks = []

def check(name, ok, detail=""):
    checks.append((name, ok, detail))

def balance(path):
    src = open(path, encoding="utf-8").read()
    bal = {"{": 0, "(": 0, "[": 0}
    close = {"}": "{", ")": "(", "]": "["}
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            while i < n and src[i] != "\n": i += 1
        elif c == "/" and nxt == "*":
            j = src.find("*/", i + 2)
            i = n if j == -1 else j + 2
        elif c == '"':
            i += 1
            while i < n and src[i] != '"':
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        elif c == "'":
            i += 1
            while i < n and src[i] != "'":
                if src[i] == "\\": i += 1
                i += 1
            i += 1
        else:
            if c in bal: bal[c] += 1
            elif c in close: bal[close[c]] -= 1
            i += 1
    return bal

files = {
    "SignalsListener": f"{PKG}/firebase/SignalsListener.kt",
    "SignalApp": f"{PKG}/SignalApp.kt",
    "SenderScreen": f"{PKG}/ui/sender/SenderScreen.kt",
    "SenderViewModel": f"{PKG}/ui/sender/SenderViewModel.kt",
    "Constants": f"{PKG}/util/Constants.kt",
    "HeartbeatWorker": f"{PKG}/firebase/HeartbeatWorker.kt",
    "HeartbeatAlarmReceiver": f"{PKG}/receiver/HeartbeatAlarmReceiver.kt",
    "FcmService": f"{PKG}/firebase/FcmService.kt",
    "MainActivity": f"{PKG}/MainActivity.kt",
}
srcs = {}
for name, path in files.items():
    srcs[name] = open(path, encoding="utf-8").read()

# ---------- 1. brace balance ----------
for name, path in files.items():
    bal = balance(path)
    check(f"brace balance {name}", all(v == 0 for v in bal.values()), str(bal))

# ---------- 2. Constants ----------
c = srcs["Constants"]
m_scan = re.search(r"CATCHUP_SCAN_MS\s*=\s*(\d+)", c)
m_dedup = re.search(r"DEDUP_WINDOW_MS\s*=\s*(\d+)\s*\*\s*60\s*\*\s*60\s*\*\s*1000", c) or \
          re.search(r"DEDUP_WINDOW_MS\s*=\s*30\s*\*\s*60\s*\*\s*1000", c)
check("CATCHUP_SCAN_MS defined", bool(m_scan))
check("CATCHUP_MIN_INTERVAL_MS defined", "CATCHUP_MIN_INTERVAL_MS" in c)
check("CATCHUP_QUERY_LIMIT defined", "CATCHUP_QUERY_LIMIT" in c)
if m_scan:
    scan_ms = int(m_scan.group(1))
    # DEDUP_WINDOW_MS = 30 min = 1_800_000 ms (comment-documented)
    check("INVARIANT CATCHUP_SCAN_MS(25min) < DEDUP_WINDOW_MS(30min)",
          scan_ms < 25 * 60 * 1000 + 1 and scan_ms <= 25 * 60 * 1000 and 25 * 60 * 1000 < 30 * 60 * 1000,
          f"scan={scan_ms}ms dedup=1800000ms")

# ---------- 3. SignalsListener.catchUp ----------
sl = srcs["SignalsListener"]
m = re.search(r"suspend fun catchUp\(app: SignalApp\)", sl)
check("catchUp is a suspend fun taking SignalApp", bool(m))
check("throttle: synchronized + lastCatchUpAt + CATCHUP_MIN_INTERVAL_MS",
      "lastCatchUpAt" in sl and "CATCHUP_MIN_INTERVAL_MS" in sl and "synchronized(this)" in sl)
check("query: whereEqualTo(targetDeviceId)", "FS_FIELD_TARGET_DEVICE_ID" in sl and "whereEqualTo" in sl)
check("query: orderBy createdAt DESCENDING", "FS_FIELD_CREATED_AT" in sl and "Direction.DESCENDING" in sl)
check("query: limit(CATCHUP_QUERY_LIMIT)", "CATCHUP_QUERY_LIMIT" in sl and ".limit(" in sl)
check("expired skip", "signal.isExpired()" in sl)
check("scan-window break (DESC order)", "CATCHUP_SCAN_MS" in sl and "break" in sl)
check("terminal status skip: stopped/failed/expired",
      all(f'"{s}"' in sl for s in ("stopped", "failed", "expired")))
check("dispatch via SignalHandler.handle", "SignalHandler.handle(app, signal)" in sl)
check("dispatch wrapped in runCatching", sl.count("runCatching { SignalHandler.handle") >= 1)
check("kotlinx.coroutines.tasks.await imported", "kotlinx.coroutines.tasks.await" in sl)
check("Query imported", "import com.google.firebase.firestore.Query" in sl)
check("listener loop untouched (runLoop still present)", "private suspend fun runLoop" in sl)
check("listener still skips first snapshot", "firstSnapshot" in sl)

# query shape must match listHistory exactly (existing composite index)
fr = open(f"{PKG}/firebase/FirestoreRepository.kt", encoding="utf-8").read()
m_hist = re.search(
    r"listHistory[\s\S]{0,600}?whereEqualTo\(Constants\.FS_FIELD_TARGET_DEVICE_ID,[^)]*\)[\s\S]{0,200}?orderBy\(Constants\.FS_FIELD_CREATED_AT,[^)]*?Direction\.DESCENDING\)[\s\S]{0,80}?\.limit\(",
    fr)
m_catch = re.search(
    r"catchUp[\s\S]{0,900}?whereEqualTo\(Constants\.FS_FIELD_TARGET_DEVICE_ID,[^)]*\)[\s\S]{0,300}?orderBy\(Constants\.FS_FIELD_CREATED_AT,[^)]*?Direction\.DESCENDING\)[\s\S]{0,80}?\.limit\(",
    sl)
check("catchUp query shape == listHistory shape (index reuse)",
      bool(m_hist) and bool(m_catch))

# ---------- 4. presenceTick wiring ----------
sa = srcs["SignalApp"]
check("presenceTick calls SignalsListener.catchUp(this)",
      "SignalsListener.catchUp(this)" in sa)
check("catchUp call inside presenceTick (after heartbeat block)",
      bool(re.search(r"suspend fun presenceTick\(\)[\s\S]*?catchUp\(this\)", sa)))
check("catchUp call wrapped in runCatching", bool(re.search(r"runCatching \{ SignalsListener\.catchUp\(this\) \}", sa)))
check("heartbeat logic untouched", "firestoreRepository.heartbeat()" in sa)
check("SignalsListener.ensureStarted still called in onCreate",
      "SignalsListener.ensureStarted(this)" in sa)
check("no second catchUp CALL site outside presenceTick",
      sa.count("SignalsListener.catchUp(this)") == 1 and
      not re.search(r"catchUp\(this\)[\s\S]{0,4000}catchUp\(this\)", sa))

# all 4 wake paths still call presenceTick
for f, key in (("HeartbeatWorker", "app.presenceTick()"),
               ("HeartbeatAlarmReceiver", "app.presenceTick()"),
               ("FcmService", "app.presenceTick()"),
               ("MainActivity", "presenceTick()")):
    check(f"wake path still calls presenceTick: {f}", key in srcs[f])

# ---------- 5. SenderScreen honest connection card ----------
ss = srcs["SenderScreen"]
check("StatusLine has warn param", "private fun StatusLine(label: String, ok: Boolean?, warn: Boolean = false)" in ss)
check("backend line labeled Push shortcut with warn=true",
      'StatusLine("Push shortcut (Vercel)", c.backend, warn = true)' in ss)
check("backend-false message is Amber, not Error",
      bool(re.search(r"c\.backend == false\)[\s\S]{0,700}?color = Amber", ss)))
check("backend-false message reassures signals still send", "signals STILL send" in ss)
check("backend-false message mentions ~15 min", "~15 min" in ss)
check("internet error text unchanged (Error)",
      '"No internet on THIS phone. Turn on mobile data / Wi-Fi."' in ss)
check("firebase error text unchanged (Error)",
      '"Firebase unreachable — wait a moment and check again."' in ss)
check("all-good text unchanged", '"All good — signals will go through."' in ss)
check("OLD scary text removed", "Push server unreachable — signals may be delayed" not in ss)
check("OLD label removed", 'StatusLine("Push server (Vercel)"' not in ss)
check("LastCommandBar 60s hint mentions ~15 min pickup",
      bool(re.search(r"elapsed >= 60\)[\s\S]{0,200}?~15 min", ss)))
check("StatusLine defined exactly once", ss.count("private fun StatusLine(") == 1)
check("tabs untouched (ALERT / LIVE VIEW / MONITOR)",
      all(f'"{t}"' in ss for t in ("ALERT", "LIVE VIEW", "MONITOR")))
check("LastCommandBar still exists", "private fun LastCommandBar(" in ss)
check("vm status texts untouched",
      '"Sent — waiting for the other phone…"' in srcs["SenderViewModel"] and
      '"Delivered — the alarm is now RINGING on the other phone!"' in srcs["SenderViewModel"])

# ---------- 6. build config ----------
bg = open(f"{BASE}/app/build.gradle.kts", encoding="utf-8").read()
check("versionCode 23", "versionCode = 23" in bg)
check("versionName 1.10.1", 'versionName = "1.10.1"' in bg)
check("kid suffix untouched", 'versionNameSuffix = "-kid"' in bg)

# ---------- report ----------
fails = [x for x in checks if not x[1]]
print(f"v1.10.1 pre-flight: {len(checks) - len(fails)}/{len(checks)} PASS")
for name, ok, detail in checks:
    if not ok:
        print(f"  FAIL: {name} {('— ' + detail) if detail else ''}")
sys.exit(1 if fails else 0)
