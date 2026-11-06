#!/usr/bin/env python3
"""verify_v1_23_18.py — structural verification of the v1.23.18 crash
diagnosis & survivability release (owner request: "Akhon amar wner app
khali ektu por por crash kortese" — the OWNER app started crashing every
little while).

Forensics: every owner-side periodic path was re-read (all already
runCatching-guarded) and a descriptor-level dex diff of the shipped
v1.23.15-full vs v1.23.17-full APKs (scripts/dex_diff_full.py) proved the
v1.23.16 shrink removed nothing the full flavor needs. The release adds:
(1) CrashGuard — chained uncaught-exception handler that writes a local
report (stack + breadcrumbs) before the process dies, archived at next
start; (2) CrashGuard.handler — a CoroutineExceptionHandler shielding
every long-lived background scope, so a background throw no longer kills
the process; (3) Settings -> App Health card showing the report with
Copy / Share.
"""
import re
import subprocess
import sys

FAILS = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        FAILS.append(name)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 134", "versionCode = 134" in g)
check('versionName = "1.23.18"', 'versionName = "1.23.18"' in g)
check("changelog comment mentions the v1.23.18 incident",
      "v1.23.18: CRASH DIAGNOSIS & SURVIVABILITY" in g)

print("== 2. CrashGuard — the chained uncaught handler ==")
cg = read(f"{APP}/util/CrashGuard.kt")
check("object CrashGuard exists", "object CrashGuard" in cg)
check("chains the previous handler (Crashlytics survives)",
      "Thread.setDefaultUncaughtExceptionHandler" in cg and
      "previous?.uncaughtException(thread, t)" in cg)
check("report written BEFORE delegating",
      cg.find("record(t, thread, survived = false)") <
      cg.find("previous?.uncaughtException(thread, t)"))
check("report carries version + flavor + SDK + thread",
      all(s in cg for s in (
          "BuildConfig.VERSION_NAME", "BuildConfig.FLAVOR",
          "Build.VERSION.SDK_INT", "thread?.name")))
check("atomic write (tmp + rename)",
      '"$FRESH.tmp"' in cg and "tmp.renameTo(target)" in cg)
check("breadcrumb ring bounded", "CRUMBS_MAX = 48" in cg)
check("stack frames capped", "MAX_FRAMES = 120" in cg)
check("archive at install (history + stable view copy)",
      "private fun archivePending()" in cg and
      '"$time | $survived | ${exc.take(160)}"' in cg)
check("history capped at 20 lines", "HISTORY_MAX = 20" in cg)
check("soft throttle: one SURVIVED report per process",
      "@Synchronized" in cg and "softRecordedThisProcess = true" in cg)
check("never throws (record body in runCatching)",
      "private fun record(t: Throwable, thread: Thread?, survived: Boolean) {\n        runCatching {" in cg)
check("CrashGuard.kt braces balanced", cg.count("{") == cg.count("}"))

print("== 3. install + shields wired ==")
sa = read(f"{APP}/SignalApp.kt")
check("SignalApp installs CrashGuard FIRST in onCreate",
      sa.find("CrashGuard.install(this)") < sa.find("FirebaseAppCheck.getInstance()"))
check("install is runCatching-guarded",
      "runCatching { CrashGuard.install(this) }" in sa)
check("appScope shielded",
      "SupervisorJob() + Dispatchers.Default + CrashGuard.handler" in sa)
check("presence tick crumb", 'CrashGuard.crumb("presence tick")' in sa)
sl = read(f"{APP}/firebase/SignalsListener.kt")
check("SignalsListener scope shielded",
      "SupervisorJob() + Dispatchers.IO + CrashGuard.handler" in sl)
fc = read(f"{APP}/firebase/FcmService.kt")
check("FcmService scope shielded",
      "SupervisorJob() + Dispatchers.IO + CrashGuard.handler" in fc)
check("FCM arrival crumb (after empty-payload guard)",
      fc.find('CrashGuard.crumb("fcm message') > fc.find("data.isNullOrEmpty()"))
ha = read(f"{APP}/receiver/HeartbeatAlarmReceiver.kt")
check("heartbeat alarm scope shielded",
      "SupervisorJob() + Dispatchers.IO + CrashGuard.handler" in ha)
check("heartbeat fire crumb",
      'CrashGuard.crumb("heartbeat alarm fired")' in ha)
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("RealtimeClient scope shielded",
      "SupervisorJob() + Dispatchers.IO + CrashGuard.handler" in rc)
check("realtime CONNECTED crumb", 'CrashGuard.crumb("realtime CONNECTED")' in rc)
check("realtime failed crumb",
      'CrashGuard.crumb("realtime failed: ${message.take(80)}")' in rc)
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("RealtimeService session engine scope shielded",
      "SupervisorJob() + Dispatchers.IO + CrashGuard.handler" in rs)

print("== 4. Settings App Health card ==")
ss = read(f"{APP}/ui/settings/SettingsScreen.kt")
check("DiagnosticsSection composable exists",
      "private fun DiagnosticsSection()" in ss)
check("card rendered on the Settings screen", "DiagnosticsSection()" in ss)
check("reads the report on IO", "withContext(Dispatchers.IO) { CrashGuard.lastReport(context) }" in ss)
check("shows SURVIVED vs fatal distinction",
      '"survived: true"' in ss and "Recovered automatically: " in ss and
      "Last app issue: " in ss)
check("Details dialog + Copy", "clipboard.setText(AnnotatedString(report" in ss)
check("Share intent (ACTION_SEND)", "Intent.ACTION_SEND" in ss)
check("empty state wording", "No app issues recorded." in ss)
check("SettingsScreen.kt braces balanced", ss.count("{") == ss.count("}"))

print("== 5. regression guards (nothing else changed) ==")
t = read(f"{APP}/realtime/TurnCredentials.kt")
check("v1.23.17 invalidate untouched",
      "fun invalidate(context: Context)" in t)
check("v1.23.17 owner hook untouched",
      re.search(r"if \(relayConfigured && own\.contains\(\"relay=0\"\)\) \{\s*\n\s*TurnCredentials\.invalidate\(context\)",
                rc) is not None)
check("v1.23.17 kid hooks untouched (2 call sites)",
      rs.count("TurnCredentials.invalidate(applicationContext)") == 2)
check("v1.23.15 capture gate untouched",
      "rateSafeTakeScreenshot" in read(f"{APP}/screenshot/ScreenshotService.kt"))
check("v1.23.14 escort untouched",
      "ESCORT_MS = 90_000L" in read(f"{APP}/screenshot/ScreenshotHoldService.kt"))
check("v1.23.13 watchdog untouched",
      "private fun armLinkLossDeadline()" in rc)
check("v1.23.16 shrink config untouched",
      "isMinifyEnabled = true" in g and "-dontobfuscate" in
      read("app/proguard-rules.pro"))
check("no network upload of reports (local-only by design)",
      "HttpURLConnection" not in cg and "PUSH_" not in cg)

print("== 6. changed file set (git) ==")
out = subprocess.run(["git", "status", "--porcelain"],
                     capture_output=True, text=True).stdout.strip()
files = [l.split()[-1] for l in out.splitlines()] if out else []
expected = {
    "README.md",
    "app/build.gradle.kts",
    f"{APP}/SignalApp.kt",
    f"{APP}/util/CrashGuard.kt",
    f"{APP}/firebase/SignalsListener.kt",
    f"{APP}/firebase/FcmService.kt",
    f"{APP}/receiver/HeartbeatAlarmReceiver.kt",
    f"{APP}/realtime/RealtimeClient.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/ui/settings/SettingsScreen.kt",
    "scripts/dex_diff_full.py",
    "scripts/verify_v1_23_18.py",
}
check(f"only intended files changed ({len(files)}): {sorted(files)}",
      set(files) <= expected)

print()
if FAILS:
    print(f"{len(FAILS)} CHECK(S) FAILED:")
    for f in FAILS:
        print("  -", f)
    sys.exit(1)
print("ALL CHECKS PASS ✔")
