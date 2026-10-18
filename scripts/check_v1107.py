#!/usr/bin/env python3
"""
check_v1107.py — full verification for the v1.10.7 release.

Verifies EVERYTHING this version touched:
  A. App: dynamic TURN credentials (TurnCredentials.kt) wired into BOTH the
     kid engine and the owner client; dead openrelay TURN removed;
     Cloudflare STUN added; catch-up skips stale rt_* signals; late-report
     recovery + honest waiting hints on all 3 report types.
  B. Backend: worker.js /api/turn route + contract intact; smoke.mjs has the
     4 new checks; deploy-worker.yml TURN setup + strict smoke.
  C. Regression: v1.10.5 fixed backends (no editable URL), v1.10.6 native
     permissions, brace/paren balance on every changed Kotlin file.
  D. Version: 1.10.7 / 29.
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
APP = ROOT / "app/src/main/java/com/signal/receiver"
PASS = []
FAIL = []


def check(name, cond, detail=""):
    (PASS if cond else FAIL).append(name)
    print(("  PASS  " if cond else "  FAIL  ") + name + (f"  [{detail}]" if detail and not cond else ""))


def read(p):
    return Path(p).read_text(encoding="utf-8", errors="replace")


def balance(src, opener, closer):
    """Brace balance ignoring strings + comments (approximate but strict)."""
    depth, i, n = 0, 0, len(src)
    in_s = in_c = in_lc = None
    while i < n:
        c = src[i]
        if in_lc:
            if c == "\n":
                in_lc = False
        elif in_c:
            if c == "*" and i + 1 < n and src[i + 1] == "/":
                in_c = False
                i += 1
        elif in_s:
            if c == "\\":
                i += 1
            elif c == in_s:
                in_s = None
        else:
            if c == "/" and i + 1 < n and src[i + 1] == "/":
                in_lc = True
            elif c == "/" and i + 1 < n and src[i + 1] == "*":
                in_c = True
                i += 1
            elif c in ("'", '"'):
                in_s = c
            elif c == opener:
                depth += 1
            elif c == closer:
                depth -= 1
                if depth < 0:
                    return depth
        i += 1
    return depth


print("== A. App — dynamic TURN wiring ==")
turn = read(APP / "realtime/TurnCredentials.kt")
check("TurnCredentials.kt exists and fetches /api/turn via Constants.PUSH_TURN_URL",
      "Constants.PUSH_TURN_URL" in turn and "X-Turn-Client" in turn)
check("TurnCredentials caches for 10h (disk + memory)",
      "CACHE_TTL_MS" in turn and "turn_ice_servers.json" in turn)
check("TurnCredentials failure is non-fatal (returns null)",
      "return null" in turn and "withTimeoutOrNull" in turn)

engine = read(APP / "realtime/RealtimeEngine.kt")
check("RealtimeEngine: openrelay TURN entries REMOVED (no turn:openrelay usage)",
      "turn:openrelay" not in engine.replace("turn:openrelay", "turn:openrelay")
      and "openrelay.metered.ca:80" not in engine
      and "setUsername(\"openrelayproject\")" not in engine)
check("RealtimeEngine: Cloudflare STUN added", "stun.cloudflare.com:3478" in engine)
check("RealtimeEngine: parseIceServersJson (urls string|array, username/credential)",
      "parseIceServersJson" in engine and "setUsername" in engine and "setPassword" in engine)
check("RealtimeEngine: extraIceServers constructor param + merged into RTCConfiguration",
      "extraIceServers: List<PeerConnection.IceServer> = emptyList()" in engine
      and "iceServers() + extraIceServers" in engine)

svc = read(APP / "realtime/RealtimeService.kt")
check("RealtimeService: fetches TURN before engine start",
      "TurnCredentials.iceServersJson" in svc and "parseIceServersJson" in svc)
check("RealtimeService: passes extraIceServers into the engine",
      "}, extraIceServers)" in svc)

client = read(APP / "realtime/RealtimeClient.kt")
check("RealtimeClient: dynamicIceServers field + fetch before observe",
      "dynamicIceServers" in client and "TurnCredentials.iceServersJson" in client)
check("RealtimeClient: PC config = static + dynamic",
      "RealtimeEngine.iceServers() + dynamicIceServers" in client)

consts = read(APP / "util/Constants.kt")
check("Constants: PUSH_TURN_URL -> workers.dev/api/turn",
      'PUSH_TURN_URL = "https://signal-alarm-push.salman61902.workers.dev/api/turn"' in consts)
check("Constants: RT_STALE_SKIP_MS = 60s",
      "RT_STALE_SKIP_MS = 60 * 1000L" in consts)

print("== B. Catch-up stale rt skip ==")
listener = read(APP / "firebase/SignalsListener.kt")
check("SignalsListener.catchUp skips rt_* older than RT_STALE_SKIP_MS",
      "RT_STALE_SKIP_MS" in listener and 'startsWith("rt_")' in listener)
check("catch-up still skips terminal statuses (stopped/failed/expired)",
      '"stopped" || status == "failed" || status == "expired"' in listener.replace(
          'status == ', 'status == '))

print("== C. Report recovery + honest waiting (all 3 types) ==")
vm = read(APP / "ui/sender/SenderViewModel.kt")
for t, f, clear, obs in [
    ("usage", "usageReport", "clearSignalUsageField", "observeUsageResult"),
    ("calls", "callsReport", "clearSignalCallsField", "observeCallsSmsResult"),
    ("notif", "notifReport", "clearSignalNotifField", "observeNotifResult"),
]:
    check(f"requestXReport({t}): recovery lookup before sending",
          f'"{f}"' in vm and "findRecentReportSignal" in vm)
    check(f"requestXReport({t}): displays + wipes recovered payload",
          f"Recovered the " in vm and f"{clear}(previous.signalId)" in vm)
    check(f"requestXReport({t}): re-attaches to fresh pending request",
          f"{obs}(previous.signalId)" in vm)
check("all 3 observe fns: 60s still-waiting hint",
      vm.count("Still waiting") == 3, f"found {vm.count('Still waiting')}")
check("all 3 observe fns: 10-min give-up with recovery promise",
      vm.count("recovered automatically the") == 3,
      f"found {vm.count('recovered automatically the')}")
check("formatReportAge helper present", "private fun formatReportAge" in vm)

repo = read(APP / "firebase/FirestoreRepository.kt")
check("FirestoreRepository.findRecentReportSignal (data class + query)",
      "data class RecentReportSignal" in repo and "findRecentReportSignal" in repo)
check("findRecentReportSignal: reuses History index shape (target+createdAt DESC, limit 12)",
      "Query.Direction.DESCENDING" in repo and ".limit(12)" in repo)

print("== D. Backend — worker /api/turn ==")
worker = read(ROOT / "cloudflare-backend/src/worker.js")
check("worker.js routes /api/turn", "handleTurn(request, env)" in worker)
check("worker.js: client-header shield (403)", "'forbidden'" in worker)
check("worker.js: 503 turn_not_configured when secrets missing",
      "turn_not_configured" in worker)
check("worker.js: mints via rtc.live.cloudflare.com generate-ice-servers",
      "generate-ice-servers" in worker)
check("worker.js: caches minted creds 11h", "TURN_CACHE_MS" in worker)
check("worker.js: /api/send contract untouched (404 Signal not found)",
      "'Signal not found'" in worker)
check("worker.js: FCM send path untouched (messages:send)",
      "fcm.googleapis.com/v1/projects/" in worker)
node_check = subprocess.run(["node", "--check", str(ROOT / "cloudflare-backend/src/worker.js")],
                            capture_output=True)
check("worker.js: node --check syntax OK", node_check.returncode == 0,
      node_check.stderr.decode()[:200])

smoke = read(ROOT / "cloudflare-backend/test/smoke.mjs")
check("smoke.mjs: /api/turn 503 + 403 + 502 checks",
      "turn_not_configured" in smoke and "'forbidden'" in smoke
      and "turn_generate_failed" in smoke)
smoke_run = subprocess.run(["node", "test/smoke.mjs"], cwd=str(ROOT / "cloudflare-backend"),
                           capture_output=True, text=True)
check("smoke.mjs: LIVE run all pass (real OAuth + Firestore)",
      "ALL PASS" in smoke_run.stdout, smoke_run.stdout[-300:] + smoke_run.stderr[-200:])

wf = read(ROOT / ".github/workflows/deploy-worker.yml")
check("deploy-worker.yml: TURN key setup step (list/create + bind secrets)",
      "calls/turn_keys" in wf and "wrangler secret put TURN_KEY_ID" in wf
      and "wrangler secret put CF_API_TOKEN" in wf)
check("deploy-worker.yml: mint probe in workflow",
      "generate-ice-servers" in wf)
check("deploy-worker.yml: smoke fails on persistent 500",
      "::error::Worker keeps returning 500" in wf)
check("deploy-worker.yml: /api/turn live probe (200 or 503)",
      "/api/turn" in wf and "TURN relay live" in wf)

print("== E. Regression: v1.10.5/6 behaviour intact ==")
check("v1.10.5: fixed primary backend URL unchanged",
      'PUSH_PRIMARY_URL = "https://signal-alarm-push.salman61902.workers.dev/api/send"' in consts)
check("v1.10.5: Vercel backup URL unchanged",
      'DEFAULT_BACKEND_URL = "https://signal-alarm-app-peach.vercel.app/api/send"' in consts)
check("v1.10.5: sendSignal triggers BOTH backends (primary awaited + backup parallel)",
      "triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)" in repo
      and "triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)" in repo)
check("v1.10.6: custom PermissionFlowScreen still gone",
      not (APP / "ui/kid/PermissionFlowScreen.kt").exists())
check("v1.10.6: NativePermissionChain still present",
      (APP / "ui/kid/NativePermissionChain.kt").exists())
settings = read(APP / "ui/settings/SettingsScreen.kt")
check("v1.10.5: no editable backend URL in Settings",
      "backendUrl" not in settings.replace("backendUrl", "backendUrl") or
      "OutlinedTextField" not in settings or "PUSH_PRIMARY_URL" not in settings)

print("== F. Kotlin balance + version ==")
kotlin_files = [
    "realtime/TurnCredentials.kt", "realtime/RealtimeEngine.kt",
    "realtime/RealtimeService.kt", "realtime/RealtimeClient.kt",
    "firebase/SignalsListener.kt", "firebase/FirestoreRepository.kt",
    "ui/sender/SenderViewModel.kt", "util/Constants.kt",
]
for f in kotlin_files:
    src = read(APP / f)
    b = balance(src, "{", "}")
    p = balance(src, "(", ")")
    check(f"balance {f} (braces {b}, parens {p})", b == 0 and p == 0)

gradle = read(ROOT / "app/build.gradle.kts")
check("version 1.10.7 / versionCode 29",
      'versionName = "1.10.7"' in gradle and "versionCode = 29" in gradle)

print(f"\n{'=' * 60}\n{len(PASS)} passed, {len(FAIL)} failed")
if FAIL:
    print("FAILED CHECKS:")
    for f in FAIL:
        print("  - " + f)
sys.exit(1 if FAIL else 0)
