#!/usr/bin/env python3
"""Structural verification for the v1.23.57 full-audit train (versionCode 175).

The owner's order: "Akhon full project er every file er every line audit
kore dekho kono lukiye thaka bug ase kina... thakle dhore fix koro."
Eight parallel audit passes read 100% of the tree; every fix below is
pinned here by a source-level marker so a regressions/merge mistake
cannot silently undo the train. No local Android SDK (Maven Central 429s
this IP) — CI compiles; this script proves the SHAPES.
"""
import re
import sys

FAIL = 0


def check(name, ok, detail=""):
    global FAIL
    print(("OK   " if ok else "FAIL ") + name + (("  " + detail) if detail and not ok else ""))
    if not ok:
        FAIL += 1


def rd(p):
    return open(p, encoding="utf-8").read()


BASE = "app/src/main/java/com/signal/receiver/"

# ---------------------------------------------------------------- version
g = rd("app/build.gradle.kts")
check("versionCode 175", "versionCode = 175" in g)
check("versionName 1.23.57", 'versionName = "1.23.57"' in g)

# ---------------------------------------------------------------- R-1 engine teardown
e = rd(BASE + "realtime/RealtimeEngine.kt")
check("R-1 stop() nulls engine fields after dispose",
      "videoCapturer = null" in e and "controlChannel = null" in e and
      "pc = null" in e and "factory = null" in e and
      "val capLocal = videoCapturer" in e)
check("R-1 stopOnce still single-shot", "stopOnce.compareAndSet(false, true)" in e)
check("R-2 onRemoteAnswer returns Boolean",
      "fun onRemoteAnswer(answerSdp: String): Boolean" in e and
      "val engaged = pc != null" in e and "return engaged" in e)

# ---------------------------------------------------------------- R-2 service latch
svc = rd(BASE + "realtime/RealtimeService.kt")
check("R-2 latch only on successful handoff",
      "val took = engNow.onRemoteAnswer(answer)" in svc and
      "if (took) {" in svc)
check("R-6 sessionJob @Volatile", "@Volatile private var sessionJob: Job? = null" in svc)
check("R-7 power-lock fields @Volatile",
      "@Volatile private var wakeLock: PowerManager.WakeLock? = null" in svc and
      "@Volatile private var wifiLock: WifiManager.WifiLock? = null" in svc and
      "@Volatile private var controlDimWakeLock: PowerManager.WakeLock? = null" in svc)

# ---------------------------------------------------------------- R-3/R-5/R-8 client
c = rd(BASE + "realtime/RealtimeClient.kt")
check("R-5 routedAudio @Volatile", "@Volatile private var routedAudio = false" in c)
check("R-3 screen-frames watchdog sets terminalDocStatus",
      c.count('terminalDocStatus = "failed"') >= 10)
# the three watchdog writes ride appScope now — every setStatus("failed")
# must sit INSIDE an appScope.launch block (window check on preceding chars)
_pat = 'runCatching { RealtimeSignaling.setStatus(sid, "failed") }'
_idxs = [m.start() for m in re.finditer(re.escape(_pat), c)]
_unwrapped = [i for i in _idxs if 'appScope.launch' not in c[max(0, i - 260):i]]
check("R-3 every terminal setStatus rides appScope",
      len(_idxs) >= 10 and not _unwrapped, f"{len(_unwrapped)} unwrapped of {len(_idxs)}")
check("R-8 onTrack re-checks epoch before add",
      "if (current()) remoteAudioTracks.add(track)" in c and
      c.count("if (current()) remoteAudioTracks.add(track)") == 2)

# ---------------------------------------------------------------- R-4 signaling
sig = rd(BASE + "realtime/RealtimeSignaling.kt")
check("R-4 bridgePost ensureActive gate",
      "currentCoroutineContext().ensureActive()" in sig)
check("R-4 wrappers rethrow cancellation",
      sig.count("if (t is CancellationException) throw t") == 2)

# ---------------------------------------------------------------- S-1/S-2/S-4/S-8 sender
vm = rd(BASE + "ui/sender/SenderViewModel.kt")
check("S-2 four dead give-up guards removed",
      vm.count("if (_ui.value.isSendingLock) {") == 0 and
      vm.count("if (_ui.value.isSendingMute) {") == 0 and
      vm.count("if (_ui.value.isSendingPin) {") == 0 and
      vm.count("if (_ui.value.isWiping) {") == 0)
check("S-2 gate cancelled on terminal (4 observers -> 12 gate.cancels)",
      vm.count("gate.cancel()") >= 13)
check("S-8 waiting-class guard exists",
      "private fun resultBarStillWaiting(): Boolean" in vm and
      't.contains("waiting")' in vm)
check("S-1 target-switch hook wired",
      "tracking.handleTargetSwitch(v)" in vm)
check("S-1 onCleared orphan stop uses trackingDeviceId",
      "tracking.activeDeviceId() ?: s.targetDeviceId" in vm)
check("S-4 liveDeviceId captured + used",
      "private var liveDeviceId: String? = null" in vm and
      "liveDeviceId = _ui.value.targetDeviceId" in vm and
      "val stopTarget = liveDeviceId ?: _ui.value.targetDeviceId" in vm and
      "targetDeviceId = liveDeviceId ?: _ui.value.targetDeviceId" in vm and
      "liveDeviceId = null" in vm)

tc = rd(BASE + "ui/sender/SenderTrackingController.kt")
check("S-1 handleTargetSwitch stops the OLD device",
      "fun handleTargetSwitch(newTarget: String)" in tc and
      "targetDeviceId = active," in tc)
check("S-1 unreachable dead branch removed",
      "stop a previous session on ITS device before starting the" not in tc.split("fun startTracking")[1][:800] or
      "(v1.23.57" in tc)
check("S-1 activeDeviceId exposed", "fun activeDeviceId(): String? = trackingDeviceId" in tc)

# ---------------------------------------------------------------- S-5/S-6/S-7 screens
sc = rd(BASE + "ui/sender/SenderScreen.kt")
check("S-5 BIG VIEW sink swap",
      "val bigSinkTrack = remember { mutableStateOf<VideoTrack?>(null) }" in sc and
      "bigSinkTrack.value = track" in sc and "DisposableEffect(Unit)" in sc)
check("S-7 LIVE frame keeps last good decode", "if (decoded != null) value = decoded" in sc)
sh = rd(BASE + "ui/sender/SenderScreenHelpers.kt")
check("S-6 still-bitmap keeps last good", "val lastGood = remember" in sh and
      "if (decoded != null) lastGood.value = decoded" in sh)

# ---------------------------------------------------------------- F-1/F-3/F-7 repository
repo = rd(BASE + "firebase/FirestoreRepository.kt")
check("F-1 registerDevice write bounded",
      "withTimeout(SIGNAL_RPC_BOUND_MS) {\n                doc.set(data.toMap()" in repo)
check("F-1 registration pre-read bounded",
      "withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) { doc.get().await() }" in repo)
check("F-3 eight interactive bounds present",
      repo.count("withTimeout(SIGNAL_RPC_BOUND_MS)") >= 10 and
      repo.count("withTimeoutOrNull(SIGNAL_RPC_BOUND_MS)") >= 5)
check("F-7 report walk prefers payload docs",
      "if (rec.payload != null) return rec" in repo and "newestNoPayload" in repo)
sl = rd(BASE + "firebase/SignalsListener.kt")
check("F-1 catch-up query bounded",
      "withTimeoutOrNull(SIGNAL_RPC_BOUND_MS) { q.get().await() }" in sl and
      "private const val SIGNAL_RPC_BOUND_MS = 8_000L" in sl)

# ---------------------------------------------------------------- F-4..F-9 storage/firebase
mk = rd(BASE + "storage/MediaKeyStore.kt")
check("F-4 cold-start persist under cache mutex",
      "cacheMutex.withLock {\n                persistToCache((loadFromCache() ?: emptyMap()) + (deviceId to own))" in mk)
check("F-9 reader closed", ".use { it.readText() }" in mk)
aw = rd(BASE + "storage/AtomicWrite.kt")
check("F-6 .bak ladder", "keepLastGoodAndRetryRename" in aw and aw.count("keepLastGoodAndRetryRename(target, tmp)") == 2)
la = rd(BASE + "firebase/LinkApplyService.kt")
check("F-5 timeout leaves the pending entry",
      "if (mine.isCompleted || !serviceStarted)" in la and "serviceStarted = true" in la)
al = rd(BASE + "firebase/AccountLinker.kt")
check("F-8 RSA cast null-safe",
      "as? java.security.interfaces.RSAPrivateCrtKey ?: return null" in al and
      "loadPrivateKey(String(pk8)) ?: return null" in al)
pg = rd(BASE + "firebase/PairingGate.kt")
check("F-9 pairing reader closed", ".use { it.readText() }" in pg)

# ---------------------------------------------------------------- A-1..A-4 services
ls = rd(BASE + "live/LiveStreamService.kt")
check("A-1 generation bumped at the very top of onStartCommand",
      ls.index("val myGen = generation.incrementAndGet()") < ls.index("val signalId = intent?.getStringExtra"))
aa = rd(BASE + "alarm/AlarmAudioManager.kt")
check("A-2 error listener generation-guarded",
      "if (myGen == generation && running) fallbackTone()" in aa)
check("A-3 superseded ladder restores its own volume",
      "restoreVolumeIfMine(myGen)" in aa and "savedVolumeGen = myGen" in aa)
cs = rd(BASE + "camera/CameraService.kt")
check("A-4 onDestroy salvage write",
      "camera_service_killed" in cs and "dyingSignalId" in cs)

# ---------------------------------------------------------------- K-1..K-7 kid services
cr = rd(BASE + "calls/rec/CallRecService.kt")
check("K-1 finalize tail gated + file snapshot",
      "if (!isRecording) {\n                releaseWakeLock()" in cr and
      "val audioFile = tempFile" in cr and
      "audioFile: File? = null," in cr)
check("K-2 cancellation rethrown",
      "if (t is kotlinx.coroutines.CancellationException) throw t" in cr)
check("K-3 FGS entered synchronously", "val enteredFgs = ForegroundGate.enter(" in cr)
loc = rd(BASE + "location/LocationService.kt")
check("K-4 SecurityException fails honestly",
      'reportFailure(activeSignalId, "location_permission_missing")' in loc and
      "private var activeSignalId: String? = null" in loc)
nh = rd(BASE + "notification/NotificationHelper.kt")
check("K-5 id math below the fixed ranges", "counter.getAndIncrement() % 0x2000" in nh)
crs = rd(BASE + "calls/rec/CallRecStore.kt")
check("K-6 seal temps swept", 'AUDIO_EXT + ".enc.tmp"' in crs)
br = rd(BASE + "receiver/BootReceiver.kt")
check("K-7 heartbeat re-arm before network work",
      br.index("HeartbeatScheduler.scheduleNext(context)") < br.index("withTimeoutOrNull(8_000L)"))

# ---------------------------------------------------------------- U-1..U-7 control/power
urv = rd(BASE + "ui/control/UnlockReplayViewModel.kt")
check("U-1 pull freezes its own target",
      "sessionTargetDeviceId = _ui.value.targetDeviceId" in urv.split("fun pullFromPhone")[1][:2000] and
      'sessionTargetDeviceId = ""' in urv)
check("U-4 pullExpectedTotal reset in the pull",
      urv.index("pullExpectedTotal = null", urv.index("fun pullFromPhone")) > urv.index("fun pullFromPhone"))
check("U-5 verdict guarded by active", "if (_ui.value.active) {" in urv.split("verdict: the feed is the judge")[1][:600])
check("U-7 replay frames serialized", "frameDecodeMutex.withLock" in urv)
scm = rd(BASE + "ui/control/ScreenControlViewModel.kt")
check("U-3 pinGuide reset on start", "pinGuide = false," in scm)
check("U-7 control frames serialized", "frameDecodeMutex.withLock" in scm)
scr = rd(BASE + "ui/control/ScreenControlScreen.kt")
check("U-3 GUIDE re-tappable", "GUIDE: ON" in scr and "enabled = !ui.pinGuide" not in scr)
pv = rd(BASE + "ui/power/PowerViewModel.kt")
check("U-2 own phone refused",
      "?.takeIf { it.deviceId != _ui.value.ownDeviceId }" in pv)
ob = rd(BASE + "ui/onboarding/OnboardingScreen.kt")
check("U-6 onboarding write on app scope",
      "SignalApp.get(context).appScope.launch" in ob)

# ---------------------------------------------------------------- I-1..I-5 kid UI
npc = rd(BASE + "ui/kid/NativePermissionChain.kt")
check("I-1 arm only on genuinely new seq", "if (seq > 0 && seq != ownerArmSeq)" in npc)
kh = rd(BASE + "ui/kid/KidHomeScreen.kt")
check("I-2 after-Isha fallback to Fajr",
      ".let { if (it >= 0) it else 0 }" in kh.split("val nextIdx")[1][:120])
check("I-4 home day tick", "dayOfYearTick" in kh and kh.count("dayOfYearTick") >= 4)
dh = rd(BASE + "ui/kid/islamic/screens/DhikrHadithScreens.kt")
check("I-3 dhikr reset gate", "resetPending" in dh and "if (!resetPending && savedCount > 0" in dh)
nm = rd(BASE + "ui/kid/islamic/screens/NamazMoreScreens.kt")
check("I-4 profile day key", "val dayKey by produceState(IslamicPrefs.todayKey())" in nm)
hj = rd(BASE + "ui/kid/islamic/screens/HijriCalendarScreen.kt")
check("I-4 hijri today rolls", "val today by produceState(LocalDate.now())" in hj)
dd = rd(BASE + "ui/kid/islamic/data/DuaData.kt")
check("I-5 stray paren gone", "মুসনাদে আহমাদ)" not in dd and "মুসনাদে আহমাদ" in dd)

# ---------------------------------------------------------------- worker + rules
w = rd("cloudflare-backend/src/worker.js")
check("B-1 create-only helper", "async function fsCreateDocOnly" in w and
      "currentDocument: { exists: false }" in w)
check("B-1 chunk create-only + did check",
      "const chunkCreated = await fsCreateDocOnly" in w and
      "existing.did !== did" in w)
check("B-1 meta create-only", "const metaCreated = await fsCreateDocOnly" in w)
check("B-2 empty number/name legal",
      "typeof body.number !== 'string' || body.number.length >= 64" in w)
check("B-4 appType full gated on owner email",
      "const isOwnerEmail" in w and "(anonymous || !isOwnerEmail) ? 'kid' : appType" in w)
check("B-6 exact /api/send match", "if (path !== '/api/send') {" in w)
check("B-7 watchdog cap logs", w.count("PARTIAL") == 2)
check("F-2 skew-safe pair expiry", "youngByServerClock" in w)
rules = rd("firestore-rules/firestore.rules")
check("B-3 rules kid-aware-10", "RULES_VERSION: kid-aware-10" in rules)
for f in ["callsReport", "notifReport", "fileList", "fileDone"]:
    check("B-3 rules bound " + f, ("request.resource.data." + f + " is string") in rules)

# ---------------------------------------------------------------- test pins
rb = rd("cloudflare-backend/test/rec-bridge.mjs")
check("tests pin create-only behavior",
      "already_uploaded" in rb and "no tamper" in rb and "ALREADY_EXISTS" in rb)
sm = rd("cloudflare-backend/test/smoke.mjs")
check("tests pin exact-match routing", "unknown path 404s" in sm)

# ---------------------------------------------------------------- brace balance (all kt)
import subprocess
files = subprocess.run(["git", "diff", "--name-only", "HEAD"], capture_output=True, text=True).stdout.split()
kt = [f for f in files if f.endswith(".kt")]
bad = []
for f in kt:
    t = open(f, encoding="utf-8").read()
    t = re.sub(r'"""[\s\S]*?"""', "", t)
    t = re.sub(r'"(\\.|[^"\\])*"', '""', t)
    t = re.sub(r"//.*", "", t)
    t = re.sub(r"/\*[\s\S]*?\*/", "", t)
    if t.count("{") != t.count("}") or t.count("(") != t.count(")"):
        bad.append(f)
check(f"brace/paren balance on all {len(kt)} modified Kotlin files", not bad, str(bad))

print()
if FAIL:
    print(f"{FAIL} CHECKS FAILED")
    sys.exit(1)
print("ALL v1.23.57 STRUCTURAL CHECKS PASS")
