#!/usr/bin/env python3
"""verify_v1_23_25.py — structural verification of the v1.23.25
WAKE-TIMEOUT AUTOPSY release (owner report, 2026-11-07: "Realtime check
failed hoy kno? Othocho find hub theke dile thik vabei dekhay... amar
app erokom shathe shaathe kaj korche na").

What this release is: the full-flow audit of every feature (signal ->
API -> kid -> execute -> report back) found exactly ONE bug — the
owner-side wake-timeout watchdog fired "The other phone did not respond"
but never wrote a terminal status to the rt_sessions doc (every OTHER
give-up path does). A frozen kid phone delivering its queued wake pushes
minutes later then read a still-pending doc, STARTED a session nobody
watched, and — with two attempts' pushes queued — REPLACED the newer
CHECK session the owner was still watching: the exact "ended the session
— replaced by a newer realtime command" screenshot error. This script
proves: (1) the version pins; (2) the fix block really landed in the
wake watchdog; (3) it writes on appScope with a guarded runCatching;
(4) every pre-existing terminal-write path is untouched; (5) the diff vs
v1.23.24 touches exactly ONE source file + README + this script;
(6) minify stays OFF (no shrink regression).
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
check("versionCode = 141", "versionCode = 141" in g)
check('versionName = "1.23.25"', 'versionName = "1.23.25"' in g)
check("changelog comment names the v1.23.25 WAKE-TIMEOUT AUTOPSY",
      "v1.23.25 WAKE-TIMEOUT AUTOPSY" in g)
check("changelog quotes the owner report (check failed hoy kno)",
      "check failed hoy kno" in g)
check("no stale 140 / 1.23.24 version pins",
      "versionCode = 140" not in g and 'versionName = "1.23.24"' not in g)
check("minify still OFF in release buildType (restore intact)",
      "isMinifyEnabled = true" not in g)

print("== 2. THE FIX — wake-timeout watchdog now writes the terminal status ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
# The watchdog block: delay(wakeTimeoutMs) ... "did not respond" ... the
# new terminal write ... teardown().
m = re.search(
    r"scope\.launch \{\s*"
    r"delay\(wakeTimeoutMs\)\s*"
    r"if \(!stopped && answeredOffer == null\) \{\s*"
    r"stopped = true\s*"
    r"listener\.onPhase\(\s*\"failed\",\s*"
    r"\"The other phone did not respond",
    rc,
)
check("wake watchdog block found (delay(wakeTimeoutMs) + no-offer guard)",
      m is not None)
if m:
    # Everything from the watchdog start to its teardown() must contain
    # the terminal write BEFORE teardown().
    block = rc[m.start(): m.start() + 2600]
    seg = block.split("teardown()")[0]
    check("watchdog writes RealtimeSignaling.setStatus(sid, \"failed\")",
          'RealtimeSignaling.setStatus(sid, "failed")' in seg)
    check("write runs on SignalApp appScope (survives teardown)",
          "SignalApp.get(context).appScope.launch" in seg)
    check("write is runCatching-guarded with a log on failure",
          'wake-timeout status write failed' in seg)
    check("fix comment names the v1.23.25 audit (W1)",
          "v1.23.25 (audit W1)" in seg)
    check("fix comment names the owner-visible symptom (HAD woken)",
          "on a phone that HAD woken" in seg)
check("the old silent-teardown shape is gone (no bare onPhase->teardown)",
      re.search(r"app version \(needs v1\.7\.0\+\)\.\"\s*\)\s*teardown\(\)",
                rc) is None)

print("== 3. every pre-existing terminal-write path intact (no regression) ==")
check("fail() still writes failed",
      re.search(r"private fun fail\(message: String\) \{[\s\S]{0,600}"
                r'RealtimeSignaling\.setStatus\(sid, "failed"\)', rc) is not None)
check("stop(byOwner=true) still writes stop",
      re.search(r"fun stop\(byOwner: Boolean\) \{[\s\S]{0,700}"
                r'RealtimeSignaling\.setStatus\(sid, "stop"\)', rc) is not None)
n_failed = len(re.findall(r'RealtimeSignaling\.setStatus\(sid, "failed"\)', rc))
n_stop = len(re.findall(r'RealtimeSignaling\.setStatus\(sid, "stop"\)', rc))
check(f"terminal 'failed' writes: 9 pre-existing + 1 new = {n_failed}",
      n_failed == 10)
check(f"terminal 'stop' writes retained (RTT close + byOwner): {n_stop}", n_stop == 2)
check("camfail / capfail autopsies still write failed",
      "camfail:" in rc and "capfail:" in rc and rc.count("Connected, but the other phone's CAMERA did not start") == 1)
check("DC-watchdog 'never told the kid' fix (v1.21.4) still present",
      "failure path that never told" in rc)

print("== 4. the audit surface — nothing else moved ==")
diff = subprocess.run(
    ["git", "diff", "--name-only", "HEAD"],
    capture_output=True, text=True,
).stdout.split()
kotlin = [f for f in diff if f.endswith(".kt")]
check("exactly ONE Kotlin file changed (RealtimeClient.kt)",
      kotlin == ["app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"])
check("SenderViewModel / SignalHandler / RealtimeService untouched",
      not any(x in diff for x in (
          "SenderViewModel.kt", "SignalHandler.kt", "RealtimeService.kt")))
check("no manifest / rules / worker / gradle-source changes",
      not any("AndroidManifest" in f or "firestore.rules" in f or
              "worker.js" in f or "send.js" in f for f in diff))

print("== 5. README ==")
rd = read("README.md")
check("v1.23.25 section present at the top of the release log",
      rd.find("## v1.23.25") < rd.find("## v1.23.24") and
      "## v1.23.25 — WAKE-TIMEOUT AUTOPSY" in rd)
check("README quotes the owner report",
      "Realtime check failed hoy kno" in rd)
check("README names the screenshot error verbatim",
      "replaced by a newer realtime command" in rd)
check("README documents the fix (setStatus failed on appScope)",
      "setStatus(sid, \"failed\")" in rd and "appScope" in rd)
check("README keeps the v1.23.24 FULL RESTORE section",
      "## v1.23.24 — FULL RESTORE" in rd)

print("== 6. audit facts re-asserted (this pass's checklist spine) ==")
sh = read(f"{APP}/handler/SignalHandler.kt")
sig_src = read(f"{APP}/model/SignalType.kt")
body = re.search(r"enum class SignalType \{(.*?)account_link;", sig_src, re.S).group(1)
body_nc = re.sub(r"/\*[\s\S]*?\*/", "", body)
body_nc = re.sub(r"//.*", "", body_nc)
names = re.findall(r"([a-z_]+)\s*[,;]", body_nc)
n_types = len(names) + 1  # + account_link (the capture's end anchor)
check(f"SignalType enum carries all {n_types} types (32 + account_link)",
      n_types == 33)
check("SignalHandler dispatches every family",
      all(t in sh for t in (
          "SignalType.rt_check, SignalType.rt_audio,", "SignalType.admin_power ->",
          "SignalType.wipe_now ->", "SignalType.set_password ->",
          "SignalType.camera_block ->", "SignalType.account_link ->",
          "SignalType.alarm, SignalType.both ->")))
check("SignalHandler tail acks delivered / failed",
      "markSignalDelivered(signal.signalId)" in sh and
      "markSignalFailed(signal.signalId" in sh)
wj = read("cloudflare-backend/src/worker.js")
check("Worker FCM push is android priority HIGH with 24h ttl",
      "priority: 'HIGH'" in wj and "ttl: '86400s'" in wj)
vj = read("vercel-backend/api/send.js")
check("Vercel backup push is android priority high",
      "priority: 'high'" in vj)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
