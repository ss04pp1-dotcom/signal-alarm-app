#!/usr/bin/env python3
"""v1.23.47 structural verification — every MEDIUM-train fix, checked in-tree.

Run from the repo root:  python3 scripts/verify_v1_23_47.py
Pure text checks (no Android SDK in this sandbox; CI is the compile gate).
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java"

PASS = 0
FAIL = 0


def check(name: str, cond: bool, detail: str = ""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  PASS  {name}")
    else:
        FAIL += 1
        print(f"  FAIL  {name}  {detail}")


def read(p: str) -> str:
    return (ROOT / p).read_text(encoding="utf-8")


print("== version ==")
g = read("app/build.gradle.kts")
check("versionCode 165", "versionCode = 165" in g)
check("versionName 1.23.47", 'versionName = "1.23.47"' in g)

print("== F-13 bounded RPCs (FirestoreRepository) ==")
f = read(APP / "com/signal/receiver/firebase/FirestoreRepository.kt")
check("withTimeout imported", "import kotlinx.coroutines.withTimeout" in f)
check("peekDeviceStatus bounded", "withTimeout(SIGNAL_RPC_BOUND_MS)" in f and
      f.count("withTimeout(SIGNAL_RPC_BOUND_MS)") >= 6,
      f"count={f.count('withTimeout(SIGNAL_RPC_BOUND_MS)')}")
check("sendAccountLinkSignal .set bounded", ".let { task ->" in f and
      "withTimeout(SIGNAL_RPC_BOUND_MS) { task.await() }" in f)
check("peekSignal timeout->Failure comment", "timeout mapped onto null" in f)

print("== F-14 retryPendingDelivered ==")
sh = read(APP / "com/signal/receiver/handler/SignalHandler.kt")
check("Result inspected", "getOrNull()?.isSuccess == true" in sh)
check("re-queue on failure", "re-queued for the next presence tick" in sh)

print("== F-16 AccountLinker memory-only ==")
al = read(APP / "com/signal/receiver/firebase/AccountLinker.kt")
check("no plaintext writeBytes fallback", "file.writeBytes(pk8)" not in al)
check("memory-only log present", "NOT persisted (memory-only" in al)

print("== F-17 observeDoc re-attach ==")
check("re-attach loop", "attempts < 6" in f and "re-attaching" in f)
check("drop logged", "observer value dropped" in f)
check("CompletableDeferred imported", "import kotlinx.coroutines.CompletableDeferred" in f)
check("delay imported", "import kotlinx.coroutines.delay" in f)

print("== F-19 RealtimeService lock order ==")
rs = read(APP / "com/signal/receiver/realtime/RealtimeService.kt")
i_bump = rs.find("val myGen = generation.incrementAndGet()")
i_lock = rs.find("acquireWakeLock()")
check("generation bump precedes acquireWakeLock", 0 < i_bump < i_lock,
      f"bump@{i_bump} lock@{i_lock}")
check("exactly one bump site", rs.count("generation.incrementAndGet()") == 1)

print("== F-20 pong watchdog epoch ==")
rc = read(APP / "com/signal/receiver/realtime/RealtimeClient.kt")
check("epoch captured at ping", "val epochAtPing = pcEpoch.get()" in rc)
check("epoch checked after delay", "if (pcEpoch.get() != epochAtPing) return@launch" in rc)
check("teardown retires pcEpoch", "pcEpoch.incrementAndGet()\n        releaseSessionPower()" in rc)

print("== F-21 stopControl acks ==")
sc = read(APP / "com/signal/receiver/ui/control/ScreenControlViewModel.kt")
check('complete("cancelled") not cancel', 'pendingAcks.values.forEach { it.complete("cancelled") }' in sc
      and "pendingAcks.values.forEach { it.cancel() }" not in sc)

print("== F-22 unlock-replay ports ==")
ur = read(APP / "com/signal/receiver/ui/control/UnlockReplayViewModel.kt")
check("shared setupWake", "RealtimeSignaling.setupWake(" in ur)
check("hand-rolled copy gone", "createSession(sessionId, RealtimeService.KIND_CONTROL, target)" not in ur)
check("session token field", "@Volatile private var liveRtSessionId: String? = null" in ur)
check("token checked in loop", "if (liveRtSessionId != sessionId) return" in ur)
check("shared active flag gone from loop", "if (!_ui.value.active) return" not in ur)

print("== F-23 TURN cache sealed ==")
tc = read(APP / "com/signal/receiver/realtime/TurnCredentials.kt")
check("sealed read", "readEnvelope(f, TURN_CACHE_ALIAS)" in tc)
check("sealed write", "writeEncrypted(" in tc and "TURN_CACHE_ALIAS" in tc)
check("no plaintext writeText cache", 'CACHE_FILE).writeText(' not in tc)

print("== F-24 stats walker + settle pause ==")
re_ = read(APP / "com/signal/receiver/realtime/RealtimeEngine.kt")
check("walker uses scan", "SelectedPairStats.scan(stats)" in re_ and
      "describeSide(localLabel, local = true)" in re_)
check("old hand-rolled predicate gone", 's.getType() != "candidate-pair"' not in re_)
check("owner flush settle pause", rc.count("delay(5_000L)") >= 1 and
      "hot-loops the" in rc)

print("== F-26 drop policy ==")
au = read(APP / "com/signal/receiver/audio/AudioService.kt")
check("queueForRetry drops", "NOT queued in plaintext" in au and
      "if (!ok) f.writeText(base64)" not in au)
crs = read(APP / "com/signal/receiver/calls/rec/CallRecStore.kt")
check("finalize meta drops", "meta NOT written in plaintext" in crs and
      "if (!ok) f.writeBytes(plain)" not in crs)

print("== F-27 sealed callrec audio ==")
pac = read(APP / "com/signal/receiver/audio/PendingAudioCrypto.kt")
check("sealFileLarge", "fun sealFileLarge(" in pac)
check("openSealedFileLarge", "fun openSealedFileLarge(" in pac)
check("CRSEAL01 magic", 'CRSEAL01' in pac)
check("store seal on finalize", "sealAudioAtRest(ctx, entry.recId)" in crs)
check("readableAudio", "fun readableAudio(" in crs)
cw = read(APP / "com/signal/receiver/calls/rec/CallRecUploadWorker.kt")
check("worker unseals", "CallRecStore.readableAudio(applicationContext, entry.recId, reportedFile)" in cw)
check("sealed sweep", 'f.name.removeSuffix(".enc").removeSuffix(AUDIO_EXT)' in crs)

print("== F-28 wake locks ==")
fs = read(APP / "com/signal/receiver/files/FileService.kt")
check("acquire before capture", "if (action == ACTION_DOWNLOAD || action == ACTION_PEEK) {\n            acquireWakeLock()\n        }\n        val myLock = wakeLock" in fs)
check("no in-coroutine acquire left", "acquireWakeLock()\n                    runDownload" not in fs)
check("AudioService holds through upload", "the wake lock is NOT released" in au)

print("== F-29 GPS interval ==")
ls = read(APP / "com/signal/receiver/location/LocationService.kt")
check("10s request", "PRIORITY_HIGH_ACCURACY, 10_000" in ls)
check("5s min", "setMinUpdateIntervalMillis(5_000)" in ls)

print("== F-30/31/32 SenderViewModel ==")
sv = read(APP / "com/signal/receiver/ui/sender/SenderViewModel.kt")
check("orphan tracking stop", 'SignalType.location_stop' in sv and "the ORPHAN STOPS" in sv)
check("orphan live stop", '"Stopping live broadcast"' in sv)
check("fresh-live frame reset", "_liveFrame.value = RtFramePayload()" in sv)
check("give-up watchdog", "delay(10 * 60_000L)" in sv and "readSignalResultOnce(signalId, 5_000L)" in sv)

print("== F-33 photo read-before-wipe ==")
cap = read(APP / "com/signal/receiver/ui/sender/SenderCaptureController.kt")
check("last-chance before wipe", cap.find("readSignalResultOnce(signalId, 5_000L)") <
      cap.find("finish(missingPhotoNote(c.frontError, c.backError), error = false, wipe = true)"))

print("== F-35/36 permission chain ==")
npc = read(APP / "com/signal/receiver/ui/kid/NativePermissionChain.kt")
check("arm window", "withinArmWindow" in npc and "10 * 60_000L" in npc)
check("arm timestamp", "lastOwnerArmAtMs" in npc)
check("App-Info wedge exit", "ACTION_APPLICATION_DETAILS_SETTINGS" in npc)
check("rememberSaveable", npc.count("rememberSaveable") >= 6,
      f"count={npc.count('rememberSaveable')}")

print("== F-37/38/39 kid UI ==")
nav = read(APP / "com/signal/receiver/ui/nav/AppNavHost.kt")
check("STATUS gated to full build", "if (!AppMode.KID) {\n                composable(Routes.STATUS)" in nav)
kh = read(APP / "com/signal/receiver/ui/kid/KidHomeScreen.kt")
check("FAB long-press", "onLongClick" in kh and "combinedClickable" in kh)
check("combinedClickable imported", "import androidx.compose.foundation.combinedClickable" in kh)
check("ExperimentalFoundationApi imported", "import androidx.compose.foundation.ExperimentalFoundationApi" in kh)
qb = read(APP / "com/signal/receiver/ui/kid/islamic/screens/QiblaScreen.kt")
check("declination", "GeomagneticField" in qb and "declination" in qb)

print("== F-40/41 backend ==")
check("health endpoint exists", (ROOT / "vercel-backend/api/health.js").exists())
wj = read(".github/workflows/deploy-backends.yml")
check("smoke probes /api/health", "/api/health" in wj and "HCODE" in wj)
sj = read("vercel-backend/api/send.js")
check("opaque 500", "error: 'internal_error'" in sj and "{ error: error.message }" not in sj)
check("doc createdAt ts", "docCreatedAtMs(data) || Date.now()" in sj)

print("== F-43 vercel pin + lockfile ==")
pj = read("vercel-backend/package.json")
check("exact pin", '"firebase-admin": "12.7.0"' in pj)
check("lockfile exists", (ROOT / "vercel-backend/package-lock.json").exists())

print("== F-44 gradle opt-in fallback ==")
check("GradleException gate", "throw GradleException(" in g)
check("opt-in flag", "allowDebugSignedRelease" in g)

print("== LOW: TTL missing createdAt ==")
sig = read(APP / "com/signal/receiver/model/Signal.kt")
check("missing createdAt = expired", "createdAt <= 0L ||" in sig)

print("== F-42 docs ==")
rm = read("README.md")
check("no committed-keystore claim", "signed with the committed" not in rm)
check("no functions/ in tree listing", "← Cloud Functions (Node 20, Admin SDK)" not in rm)
check("target 37", "Target SDK:** 37" in rm)
fsd = read("docs/FIREBASE_SETUP.md")
check("real applicationId", "com.self.signalalarm" in fsd)
check("commit google-services policy", "COMMITS `app/google-services.json`" in fsd)
check("placeholder warning", "NEVER run `firebase deploy --only firestore:rules`" in fsd)
br = read("docs/BUILD_RELEASE.md")
check("env-var model", "RELEASE_STORE_PASSWORD" in br)
check("no keystore.properties recipe", "keystore.properties (do NOT commit this file!)" not in br)

print()
print(f"===== {PASS} PASS / {FAIL} FAIL =====")
sys.exit(1 if FAIL else 0)
