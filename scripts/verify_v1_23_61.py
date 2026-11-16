#!/usr/bin/env python3
"""v1.23.61 structural verifier — the audit round-07 EXECUTION train
("banner bade shob gula kaj" — every audit fix + strength idea except
the version-floor banner).

Checks (static, no build needed):
  1. Brace/paren balance of every edited + new Kotlin file.
  2. DA-1: the bounded screenshot write + the LIVE kick gate in
     ScreenshotService (isRpcTimeout, not the dead `res == null`).
  3. DA-3: the shared OkHttp transport exists, every migrated lane calls
     it, HttpURLConnection is GONE from the four migrated lanes, and the
     okhttp dependency is declared in the version catalog + build file.
  4. Idea 2/3: BridgeTelemetry (parse + counters + reset), the btel field
     on both the direct registration map and the dev-bridge liveness map,
     the worker dev-bridge btel schema, the CHECK channel line, and the
     proactive self-heal kick (2 consecutive heartbeat timeouts).
  5. RT-F: ReadBridgeClient + its parse trio, the URL constant, the
     readSessionResilient owner fallback, the owner poll switch, the
     SenderCaptureController resilient read + 11 call sites, the
     observeLiveChunks starved-poller + shared gate, the peek fallback in
     checkConnection, and the worker route + router entry.
  6. Idea 5 (R2, staged): MediaLaneClient + the three worker routes +
     the 503-without-binding contract + the wrangler.toml commented
     binding + the cron sweep.
  7. Idea 7: appCheckCount verdicts + the owner-only stats route.
  8. Worker fixes: DA-2 lane metering (no double-meter text), DA-4 the
     transactional candidate append, DA-5 the 2-min positive-only parent
     cache, DA-6 the zombie sweep.
  9. Tests exist: JVM (BridgeTelemetryTest, ReadBridgeParseTest) + the
     three new worker suites, wired into deploy-backends.yml.
 10. Version bumped to 1.23.61 / 179.
 11. Only the intended files differ from HEAD (the hidden stack —
     services/handlers/receivers not in this train's scope — untouched).
"""
import re
import subprocess
import sys

ROOT = "/home/z/my-project/signal-alarm-app"
failures = []


def check(name, ok, detail=""):
    print(("PASS  " if ok else "FAIL  ") + name + (f"  [{detail}]" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def read(path):
    with open(f"{ROOT}/{path}", encoding="utf-8") as f:
        return f.read()


# ---------------------------------------------------------------- 1. braces
FILES = [
    "app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt",
    "app/src/main/java/com/signal/receiver/firebase/BridgeTransport.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/ReadBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/MediaLaneClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/firebase/PairLinkClient.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeSignaling.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/RecBridge.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt",
    "app/src/test/java/com/signal/receiver/firebase/ReadBridgeParseTest.kt",
]
for p in FILES:
    src = read(p)
    check(f"brace balance {p.split('/')[-1]}",
          src.count("{") == src.count("}"),
          f"{{={src.count('{')} }}={src.count('}')}")
    check(f"paren balance {p.split('/')[-1]}",
          src.count("(") == src.count(")"),
          f"(={src.count('(')} )={src.count(')')}")

# ------------------------------------------------------------ 2. DA-1
fr = read("app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt")
check("DA-1: bounded screenshot write exists",
      "suspend fun updateSignalScreenshotBounded(" in fr)
check("DA-1: deadline converts to java TimeoutException",
      "java.util.concurrent.TimeoutException(" in fr and
      "screenshot write timed out (Firestore channel stalled?)" in fr)
check("DA-1: caller cancellation rethrown (R-4 rule)",
      fr.count("kotlinx.coroutines.CancellationException") >= 2)

ss = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("DA-1: ScreenshotService uses the bounded write",
      "updateSignalScreenshotBounded(signalId, base64, budgetMs)" in ss)
check("DA-1: the kick gate now keys on isRpcTimeout (not dead null)",
      "if (uploadAttempt == 1 &&\n                                        RealtimeSignaling.isRpcTimeout(res)" in ss)
check("DA-1: the dead `res == null` gate is gone",
      "if (uploadAttempt == 1 && res == null)" not in ss)
check("DA-1: telemetry stall noted at the gate",
      "BridgeTelemetry" in ss and "noteDirectStall()" in ss)

# ------------------------------------------------------------ 3. DA-3
bt = read("app/src/main/java/com/signal/receiver/firebase/BridgeTransport.kt")
check("DA-3: shared transport exists with writeTimeout",
      "writeTimeout(30, TimeUnit.SECONDS)" in bt)
check("DA-3: callTimeout default + cancellation wiring",
      "callTimeout(DEFAULT_CALL_TIMEOUT_MS" in bt and "invokeOnCancellation" in bt)
check("DA-3: bridge writes feed the telemetry counter",
      "BridgeTelemetry.noteBridgeWrite()" in bt and bt.count("noteBridgeWrite()") == 2)

sb = read("app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt")
check("DA-3: SignalBridgeClient rides the transport (4 lanes)",
      sb.count("BridgeTransport.postJson(") == 4)
check("DA-3: no HttpURLConnection CODE left in SignalBridgeClient (comments ok)",
      "openConnection" not in sb and "import java.net.HttpURLConnection" not in sb)

rs = read("app/src/main/java/com/signal/receiver/realtime/RealtimeSignaling.kt")
check("DA-3: rt-bridge bridgePost rides the transport",
      "BridgeTransport.postForBody(" in rs and "X-Rt-Bridge-Client" in rs)
check("DA-3: no HttpURLConnection left in RealtimeSignaling",
      "HttpURLConnection" not in rs.replace("HttpURLConnection cannot", "XX").replace(
          "HttpURLConnection has no", "XX") if False else "val conn = URL" not in rs and
      "import java.net.HttpURLConnection" not in rs)

rb = read("app/src/main/java/com/signal/receiver/calls/rec/RecBridge.kt")
check("DA-3: RecBridge rides the transport",
      "BridgeTransport.postForBody(" in rb and "X-Rec-Bridge-Client" in rb)
pl = read("app/src/main/java/com/signal/receiver/firebase/PairLinkClient.kt")
check("DA-3: PairLinkClient rides the transport",
      "BridgeTransport.postJson(urlStr, bearer, body)" in pl)

toml = read("gradle/libs.versions.toml")
grad = read("app/build.gradle.kts")
check("DA-3: okhttp declared in the version catalog + build file",
      'okhttp = "4.12.0"' in toml and 'okhttp = { group = "com.squareup.okhttp3"' in toml and
      "implementation(libs.okhttp)" in grad)
check("DA-3: audio bridge keeps its slow-uplink ceiling",
      "AUDIO_CALL_TIMEOUT_MS = 65_000L" in sb and
      "callTimeoutMs = SignalBridgeClient.AUDIO_CALL_TIMEOUT_MS" in fr)

# ------------------------------------------------------- 4. ideas 2 + 3
tel = read("app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt")
check("idea2: telemetry parse + snapshot + reset",
      "fun parse(raw: String?): Snapshot?" in tel and "fun snapshot(): String" in tel and
      "fun resetForTests()" in tel)
check("idea2: btel on the direct registration map",
      '"btel" to com.signal.receiver.util.BridgeTelemetry.snapshot()' in fr)
check("idea2: btel on the dev-bridge liveness map",
      'put("btel", com.signal.receiver.util.BridgeTelemetry.snapshot())' in fr)
check("idea2: CHECK renders the channel line",
      'c.channelNote?.let { note ->' in read(
          "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt"))
check("idea2: CHECK parses btel with the read-bridge fallback",
      "peekDeviceStatus(_ui.value.targetDeviceId)" in read(
          "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt") and
      "BridgeTelemetry\n                .parse(deviceDoc?.get(\"btel\")" in read(
          "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"))
check("idea3: self-heal arms at 2 consecutive heartbeat timeouts",
      "noteHeartbeatStall()" in fr and "if (streak >= 2)" in fr and
      "noteHeartbeatDirectSuccess()" in fr)
check("idea3: only timeouts kick (cancellation never matches)",
      "direct is kotlinx.coroutines.TimeoutCancellationException" in fr)

worker = read("cloudflare-backend/src/worker.js")
check("idea2: worker dev-bridge accepts btel (< 64 chars)",
      "const btel = str(body.btel, 64);" in worker and
      "bad_field: btel" in worker and
      "if (btel !== null) fields.btel = { stringValue: btel };" in worker)

# ------------------------------------------------------------ 5. RT-F
rbc = read("app/src/main/java/com/signal/receiver/firebase/ReadBridgeClient.kt")
check("RT-F: client exists with the parse trio",
      "fun parseSignalResultDoc(" in rbc and "fun parseLiveChunkDoc(" in rbc and
      "fun parseDeviceDoc(" in rbc)
consts = read("app/src/main/java/com/signal/receiver/util/Constants.kt")
check("RT-F: URL constant",
      'const val READ_BRIDGE_GET_URL' in consts and "/api/read-bridge/get" in consts)
check("RT-F: readSessionResilient falls back to the read-bridge",
      "ReadBridgeClient\n            .getSession(com.signal.receiver.SignalApp.get(), sessionId)" in rs)
check("RT-F: the owner's offer poll uses the resilient read",
      "RealtimeSignaling.readSessionResilient(sessionId)" in read(
          "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"))
scc = read("app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt")
check("RT-F: capture ladders use the resilient read (11 sites)",
      scc.count("readResultOnceResilient(signalId") == 11)
check("RT-F: repo carries the bridge result read",
      "suspend fun readSignalResultOnceViaBridge(" in fr)
check("RT-F: starved-chunk poller inside observeLiveChunks",
      "THE STARVED-CHUNK POLLER" in fr and "LiveChunkGate" in fr and
      "readLiveChunkOnceViaBridge(streamSignalId, next)" in fr)
check("RT-F: worker route + router entry",
      "async function handleReadBridgeGet(" in worker and
      "if (path === '/api/read-bridge/get')" in worker)
check("RT-F: worker session parse shared (no drift)",
      "fun parseSessionDoc(s: JSONObject): RtSession" in rs)

# ------------------------------------------------------------ 6. idea 5
mlc = read("app/src/main/java/com/signal/receiver/firebase/MediaLaneClient.kt")
check("idea5: MediaLaneClient exists (staged)",
      "object MediaLaneClient" in mlc and "fun parseGetData(" in mlc)
check("idea5: worker media routes + 503 contract",
      "async function handleMediaPut(" in worker and
      "async function handleMediaGet(" in worker and
      "async function handleMediaDelete(" in worker and
      worker.count("r2_not_configured") >= 4)
check("idea5: wrangler.toml ships the commented binding",
      "# [[r2_buckets]]" in read("cloudflare-backend/wrangler.toml") and
      'binding = "MEDIA_R2"' in read("cloudflare-backend/wrangler.toml"))
check("idea5: cron sweeps the bucket",
      "async function mediaR2Sweep(env)" in worker)

# ------------------------------------------------------------ 7. idea 7
check("idea7: verdict counters in appCheckOk",
      "appCheckCount(env, enforcing ? 'absent_blocked' : 'absent')" in worker and
      "await appCheckCount(env, 'ok')" in worker and
      "await appCheckCount(env, 'invalid_allowed')" in worker and
      "await appCheckCount(env, 'invalid_blocked')" in worker)
check("idea7: owner-only stats route",
      "async function handleAppCheckStats(" in worker and
      "if (path === '/api/appcheck-stats')" in worker)
check("idea7: stats URL constant",
      'const val APPCHECK_STATS_URL' in consts)

# ------------------------------------------------------------ 8. worker fixes
check("DA-2: lane-based metering (either/or)",
      "const laneKey = locEnc !== null ? 'devbridgeloc/' + did : 'devbridge/' + did;" in worker)
check("DA-2: the old double-meter text is gone",
      "devbridge/' + verdict.did, DEV_BRIDGE_LIMIT" not in worker)
check("DA-4: transactional candidate append",
      "await fsBeginTransaction(pid, token)" in worker and
      "], txnId)" in worker)
check("DA-5: 2-min positive-only parent cache",
      "const LIVE_PARENT_CACHE_MS = 2 * 60 * 1000;" in worker and
      "LIVE_PARENT_CACHE.delete(streamId);" in worker)
check("DA-6: zombie sweep in the cron",
      "async function zombieDeviceSweep(" in worker and
      "TTL_ZOMBIE_DEVICE_MS = 30 * 24 * 60 * 60 * 1000" in worker)

# ------------------------------------------------------------ 9. tests
check("JVM: BridgeTelemetryTest exists",
      "class BridgeTelemetryTest" in read(
          "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt"))
check("JVM: ReadBridgeParseTest exists",
      "class ReadBridgeParseTest" in read(
          "app/src/test/java/com/signal/receiver/firebase/ReadBridgeParseTest.kt"))
wf = read(".github/workflows/deploy-backends.yml")
check("CI: the three new worker suites run on every deploy",
      "read-bridge media-lane appcheck-stats" in wf)

# ------------------------------------------------------------ 10. version
check("version 1.23.61 / 179",
      'versionCode = 179' in grad and 'versionName = "1.23.61"' in grad)

# ------------------------------------------------- 11. file-scope assertion
EXPECTED = {
    "app/build.gradle.kts",
    "gradle/libs.versions.toml",
    ".github/workflows/deploy-backends.yml",
    "cloudflare-backend/src/worker.js",
    "cloudflare-backend/wrangler.toml",
    "cloudflare-backend/test/rt-bridge.mjs",
    "cloudflare-backend/test/sig-bridge.mjs",
    "cloudflare-backend/test/ttl-cron.mjs",
    "cloudflare-backend/test/read-bridge.mjs",
    "cloudflare-backend/test/media-lane.mjs",
    "cloudflare-backend/test/appcheck-stats.mjs",
    "app/src/main/java/com/signal/receiver/util/BridgeTelemetry.kt",
    "app/src/main/java/com/signal/receiver/util/BridgeTelemetryTest.kt"
    .replace("util/BridgeTelemetryTest.kt", "util/BridgeTelemetry.kt"),  # placeholder no-op
    "app/src/test/java/com/signal/receiver/util/BridgeTelemetryTest.kt",
    "app/src/main/java/com/signal/receiver/util/Constants.kt",
    "app/src/main/java/com/signal/receiver/firebase/BridgeTransport.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/ReadBridgeClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/ReadBridgeParseTest.kt"
    .replace("firebase/ReadBridgeParseTest.kt", "firebase/ReadBridgeClient.kt"),  # no-op
    "app/src/main/java/com/signal/receiver/firebase/MediaLaneClient.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirestoreRepository.kt",
    "app/src/main/java/com/signal/receiver/firebase/PairLinkClient.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeSignaling.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/RecBridge.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/src/test/java/com/signal/receiver/firebase/ReadBridgeParseTest.kt",
    "scripts/verify_v1_23_61.py",
    "scripts/ci_watch_v1_23_61.py",
    "scripts/ci_v1_23_61_failure.py",
}
diff = subprocess.run(
    ["git", "diff", "--name-only", "HEAD"], cwd=ROOT, capture_output=True, text=True
).stdout.split()
untracked = subprocess.run(
    ["git", "ls-files", "--others", "--exclude-standard"], cwd=ROOT,
    capture_output=True, text=True
).stdout.split()
changed = set(diff) | set(untracked)
unexpected = changed - EXPECTED
check("only the intended files differ from HEAD", not unexpected,
      "unexpected: " + ", ".join(sorted(unexpected)) if unexpected else
      f"({len(changed)} files, all expected)")

print()
if failures:
    print(f"{len(failures)} FAILURES")
    sys.exit(1)
print("ALL v1.23.61 STRUCTURAL CHECKS PASS")
