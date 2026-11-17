#!/usr/bin/env python3
"""v1.23.69 structural verification — every stability-round fix, one check
per fix, plus brace balance on every touched file and the standing
regression markers (blackout gone, control normal-by-default, fast lanes).

Run from repo root:  python3 scripts/verify_v1_23_69.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OK = 0
FAIL = 0


def check(name, cond, detail=""):
    global OK, FAIL
    if cond:
        OK += 1
        print(f"  PASS  {name}")
    else:
        FAIL += 1
        print(f"  FAIL  {name}  {detail}")


def src(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


def strip_code(text):
    """Remove comments and string/char literals for balance counting.
    Comments strip FIRST — apostrophes inside comments ("owner's") must
    not pair with char literals and eat real code between them."""
    t = re.sub(r'"""[\s\S]*?"""', '""', text)
    t = re.sub(r"//.*", "", t)
    t = re.sub(r"/\*[\s\S]*?\*/", "", t)
    t = re.sub(r'"(?:\\.|[^"\\])*"', '""', t)
    # Kotlin char literal: EXACTLY one escaped or plain char between quotes.
    t = re.sub(r"'(?:\\.|[^'\\])'", "'c'", t)
    return t


print("== 1. AlarmService: null-intent FGS contract + superseded snooze PI ==")
s = src("app/src/main/java/com/signal/receiver/alarm/AlarmService.kt")
m = re.search(r"intent \?: run \{(.*?)\n        \}", s, re.S)
null_branch = m.group(1) if m else ""
check(
    "null-intent branch satisfies the foreground contract before stopping",
    "satisfyForegroundContract()" in null_branch and "stopSelfSafely()" in null_branch,
)
sa = re.search(r"private fun startAlarm\(intent: Intent\) \{(.*?)\n        // v1\.23\.12 \(audit 4\)", s, re.S)
sa_body = sa.group(1) if sa else ""
check(
    "startAlarm cancels the superseded snooze's PendingIntent",
    "supersededId" in sa_body and "AlarmActionReceiver.pendingIntent" in sa_body
    and "am?.cancel" in sa_body or "?.cancel(" in sa_body,
)

print("== 2. FirebaseAuthGate: PBKDF2 off the main thread ==")
s = src("app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt")
check(
    "derivation runs on NonCancellable + Dispatchers.Default",
    "withContext(NonCancellable + Dispatchers.Default)" in s,
)
check("Dispatchers imported", "import kotlinx.coroutines.Dispatchers" in s)

print("== 3. ScreenshotService: executor REE guard + wake cap + dead-service guard ==")
s = src("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check(
    "rejection-swallowing executor handle wraps captureExecutorImpl",
    "private val captureExecutorImpl" in s
    and "private val captureExecutor: Executor" in s
    and "runCatching { captureExecutorImpl.execute(r) }" in s,
)
check("onDestroy shuts down captureExecutorImpl", "captureExecutorImpl.shutdown()" in s)
check("Executor imported", "import java.util.concurrent.Executor" in s)
check(
    "UPLOAD_WAKE_CAP_MS raised to 65 s (internal for the budget test)",
    "internal const val UPLOAD_WAKE_CAP_MS = 65_000L" in s,
)
check(
    "attemptCapture bails when the service instance is gone",
    "if (instance == null)" in s and "capture retry skipped" in s,
)

print("== 4. RealtimeService: native-thread guard + terminal cancels + atomic power ==")
s = src("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt")
check(
    "relay-retry engine build wrapped in runCatching with honest fallback",
    "runCatching {\n                                            val eng2 = buildEngine(true, retryServers)" in s
    and "relay-only retry build failed" in s,
)
check(
    "forceRelay death branch cancels the session scope",
    'sessionScope.cancel("attempt 2 (relay-only) dead")' in s,
)
check(
    "no-relay death branch cancels the session scope",
    'sessionScope.cancel("attempt 1 dead, no relay possible")' in s,
)
check(
    "wifiLockGeneration is an AtomicInteger",
    "private val wifiLockGeneration = java.util.concurrent.atomic.AtomicInteger(0)" in s,
)
check(
    "no plain int generation reads remain",
    "wifiLockGeneration++" not in s and "gen == wifiLockGeneration\n" not in s,
)
check(
    "engine/engineScope are @Volatile",
    "@Volatile private var engine: RealtimeEngine? = null" in s
    and "@Volatile private var engineScope: CoroutineScope? = null" in s,
)
check(
    "unlock pull is paced and aborts on a dead engine",
    "PULL_CHUNKS_PER_BEAT" in s and "PULL_BEAT_MS" in s
    and "currentEngine.get() !== eng" in s,
)

print("== 5. RealtimeEngine: guarded start + honest send Booleans ==")
s = src("app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt")
check(
    "start() rides the rejection-swallowing post()",
    "post {\n            if (stopped) return@post" in s,
)
check(
    "start() no longer uses the bare executor.execute",
    "executor.execute {\n            if (stopped) return@execute" not in s,
)
check(
    "sendText returns the dc.send() Boolean and logs refusals",
    "private fun sendText(message: String): Boolean" in s
    and "rt lane refused a send" in s,
)
check(
    "sendControlText reports a both-lanes refusal",
    "both rtc and rt refused" in s and "if (!sendText(text))" in s,
)

print("== 6. RealtimeClient: volatile locks + atomic generation ==")
s = src("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt")
check(
    "wakeLock/wifiLock are @Volatile",
    "@Volatile private var wakeLock" in s and "@Volatile private var wifiLock" in s,
)
check(
    "wifiLockGeneration is an AtomicInteger with no plain counters",
    "AtomicInteger(0)" in s and "wifiLockGeneration++" not in s,
)
check(
    "releaseSessionPower has no duplicated removeCallbacks",
    s.count("wifiTimeoutHandler.removeCallbacksAndMessages(null)") == 1,
)

print("== 7. PendingAudioCrypto: the legacy ambiguity gate ==")
s = src("app/src/main/java/com/signal/receiver/audio/PendingAudioCrypto.kt")
check(
    "looksLikeLegacyPlaintext exists with the ASCII range",
    "internal fun looksLikeLegacyPlaintext" in s and "0x20..0x7E" in s,
)
check(
    "readEnvelope gates the legacy fallback (binary -> Corrupt)",
    s.count("looksLikeLegacyPlaintext(raw)") >= 2 and "ReadResult.Corrupt" in s,
)
check(
    "openBytes gates the marker-less fallback too",
    s.count("looksLikeLegacyPlaintext(blob)") >= 2,
)

print("== 8. PendingAudioWorker: bridge terminal verdict ==")
s = src("app/src/main/java/com/signal/receiver/audio/PendingAudioWorker.kt")
check(
    "bridge failure captured and inspected",
    "var bridgeFailure" in s and 'bm.contains("sig-bridge rejected")' in s
    and 'bm.contains("not_found")' in s,
)

print("== 9. CallRecUploadWorker: transient open failure retries ==")
s = src("app/src/main/java/com/signal/receiver/calls/rec/CallRecUploadWorker.kt")
check(
    "open failure retries with the 3-day bound",
    "OPEN_FAIL_DROP_MS" in s and "not openable right now (transient?)" in s
    and "remaining++" in s,
)
check(
    "OPEN_FAIL_DROP_MS pinned to 3 days, internal",
    "internal const val OPEN_FAIL_DROP_MS = 3L * 24 * 3_600_000L" in s,
)

print("== 10. HiddenCameraActivity: recreation guard ==")
s = src("app/src/main/java/com/signal/receiver/camera/HiddenCameraActivity.kt")
check(
    "savedInstanceState != null finishes without re-dispatching",
    "if (savedInstanceState != null)" in s
    and "command already dispatched, finishing" in s,
)

print("== 11. SettingsStore: keystore opens off the collecting thread ==")
s = src("app/src/main/java/com/signal/receiver/storage/SettingsStore.kt")
check(
    "data flow ends with flowOn(Dispatchers.IO)",
    "}.flowOn(Dispatchers.IO)" in s,
)
check("flowOn imported", "import kotlinx.coroutines.flow.flowOn" in s)

print("== 12. CallRecSync: honest counters + lying meta eviction + BAOS clamp ==")
s = src("app/src/main/java/com/signal/receiver/calls/rec/CallRecSync.kt")
check(
    "cleanedOnly counts only successful wipes",
    ".deleteCallRecDocs(\n                            meta.recId, meta.chunkCount\n                        ).isSuccess" in s,
)
check(
    "lying chunkCount<=0 meta evicted loudly",
    "meta.chunkCount <= 0 && meta.bytes > 0" in s,
)
check(
    "BAOS initial allocation clamped to 4 MB",
    "coerceIn(1024, 4 * 1024 * 1024)" in s,
)

print("== 13. ConnectivitySweeper: atomic sweep stamp ==")
s = src("app/src/main/java/com/signal/receiver/firebase/ConnectivitySweeper.kt")
check(
    "lastSweepAt is an AtomicLong with CAS claim",
    "AtomicLong(0L)" in s and "compareAndSet(prev, now)" in s,
)

print("== 14. Breadcrumbs: serialized trail append ==")
s = src("app/src/main/java/com/signal/receiver/location/Breadcrumbs.kt")
check(
    "appendMutex guards the RMW",
    "private val appendMutex = Mutex()" in s and "appendMutex.withLock {" in s,
)
check(
    "no bare non-local returns left inside the locked runCatching",
    not re.search(r"runCatching \{[\s\S]{0,2000}?\n                return\n", s),
)

print("== 15. RealtimeConstants: pull pacing pair ==")
s = src("app/src/main/java/com/signal/receiver/util/RealtimeConstants.kt")
check(
    "PULL_CHUNKS_PER_BEAT + PULL_BEAT_MS defined",
    "const val PULL_CHUNKS_PER_BEAT = 8" in s and "const val PULL_BEAT_MS = 40L" in s,
)

print("== 16. Tests: the two new JVM suites ==")
t1 = src("app/src/test/java/com/signal/receiver/util/StabilityBudgetTest.kt")
check(
    "StabilityBudgetTest pins the wake cap + pacing + open-fail bound",
    "uploadWakeCapCoversTheWholeCaptureLadder" in t1
    and "uploadWakeCapStaysPinned" in t1
    and "pullPacingKeepsABigTrailFast" in t1
    and "openFailDropBoundIsDaysNotNeverNotInstant" in t1,
)
t2 = src("app/src/test/java/com/signal/receiver/audio/PendingAudioLegacyGateTest.kt")
check(
    "PendingAudioLegacyGateTest covers ASCII pass + binary fail classes",
    "base64QueuePayloadPassesTheGate" in t2 and "highEntropyCiphertextFailsTheGate" in t2
    and "markerlessEnvelopeShapeFailsTheGate" in t2,
)

print("== 17. Version bump ==")
g = src("app/build.gradle.kts")
check("versionCode 187", "versionCode = 187" in g)
check('versionName "1.23.69"', 'versionName = "1.23.69"' in g)

print("== 18. Brace balance on every touched file ==")
TOUCHED = [
    "app/src/main/java/com/signal/receiver/alarm/AlarmService.kt",
    "app/src/main/java/com/signal/receiver/firebase/FirebaseAuthGate.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/audio/PendingAudioCrypto.kt",
    "app/src/main/java/com/signal/receiver/audio/PendingAudioWorker.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecUploadWorker.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecSync.kt",
    "app/src/main/java/com/signal/receiver/camera/HiddenCameraActivity.kt",
    "app/src/main/java/com/signal/receiver/storage/SettingsStore.kt",
    "app/src/main/java/com/signal/receiver/firebase/ConnectivitySweeper.kt",
    "app/src/main/java/com/signal/receiver/location/Breadcrumbs.kt",
    "app/src/main/java/com/signal/receiver/util/RealtimeConstants.kt",
    "app/src/test/java/com/signal/receiver/util/StabilityBudgetTest.kt",
    "app/src/test/java/com/signal/receiver/audio/PendingAudioLegacyGateTest.kt",
]
for f in TOUCHED:
    t = strip_code(src(f))
    bal = t.count("{") - t.count("}")
    pbal = t.count("(") - t.count(")")
    check(f"balanced {f.split('/')[-1]}", bal == 0 and pbal == 0, f"braces {bal} parens {pbal}")

print("== 19. Standing regression markers ==")
ss = src("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("blackout still gone from ScreenshotService", "blackout" not in ss.lower())
check(
    "v1.23.64 fast-lane markers intact (BridgeTelemetry still referenced)",
    "BridgeTelemetry" in ss,
)
check(
    "dim/LIGHT control markers intact",
    "dimControlDisplay" in src("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt"),
)
bg = src("app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt")
check(
    "sig-bridge pending poll lane intact",
    "/api/sig-bridge/pending" in bg or "sig-bridge/pending" in bg,
)
check(
    "screenshot bridge budgets intact (v1.23.67)",
    "SCREENSHOT_BRIDGE_OUTER_MS = 30_000L" in bg,
)

print()
print(f"RESULT: {OK} passed, {FAIL} failed")
sys.exit(1 if FAIL else 0)
