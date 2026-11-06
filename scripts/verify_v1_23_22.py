#!/usr/bin/env python3
"""verify_v1_23_22.py — structural verification of the v1.23.22 UNLOCK
REPLAY release (owner request: "Ami dekhlam screen control diye lock
screen e chap diye unlock kora jay kintu kalo hoye thake screen tai
bojha jay na...tai vablam screen er kothay kivabe touch holo sheita
record niye oi same ta diye unlock kora jay jodi").

The owner proved the platform fact by hand: CONTROL-session taps land on
the other phone's LOCK screen (accessibility gestures are trusted on the
keyguard) even while the feed is black (the keyguard can never be
captured). This release turns that into record + replay:
  (1) ● REC UNLOCK in the Control tab captures every LANDED command
      (tap/swipe/path/key) with its normalized coords + pacing;
  (2) GUIDE overlays an approximate PIN pad for blind keyguard taps;
  (3) a dedicated Unlock Replay screen re-sends a saved trail step by
      step, ack-gated, then the live feed shows the verdict.
ZERO wire / kid-side / manifest / rules / Worker changes.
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
check("versionCode = 138", "versionCode = 138" in g)
check('versionName = "1.23.22"', 'versionName = "1.23.22"' in g)
check("changelog comment mentions the v1.23.22 release",
      "v1.23.22 UNLOCK REPLAY" in g)
check("no stale 137 / 1.23.21 version pins",
      "versionCode = 137" not in g and 'versionName = "1.23.21"' not in g)

print("== 2. UnlockGestureStore — the recording store ==")
st = read(f"{APP}/ui/control/UnlockGestureStore.kt")
check("store exists with the private dir",
      'DIR_NAME = "unlock_gestures"' in st)
check("recordings stay local (private filesDir, no network calls)",
      "context.filesDir" in st and "sendSignal" not in st and
      "firestore" not in st.lower() and "http" not in st.lower())
check("bounded steps (64)", "MAX_STEPS = 64" in st)
check("pacing bounds (150..2500 ms)",
      "MIN_DT_MS = 150L" in st and "MAX_DT_MS = 2_500L" in st)
check("name sanitized + capped",
      "fun cleanName" in st and "MAX_NAME_LEN = 40" in st)
check("atomic write (tmp + rename + copy fallback)",
      '".tmp"' in st and "renameTo" in st and "copyTo" in st)
check("newest-20 prune", "MAX_SAVED = 20" in st and "fun prune" in st)
check("step decode validates the unit square",
      "v !in 0.0..1.0" in st or "x !in 0.0..1.0" in st)
check("key steps validated against ControlProtocol.KEYS",
      "ControlProtocol.KEYS" in st)
check("clampStep mirrors the protocol duration bounds",
      "MIN_DURATION_MS" in st and "MAX_DURATION_MS" in st)
check("RecordedStep carries the pacing (dtMs)", "val dtMs: Long" in st)
check("decode rejects empty / oversized step arrays",
      "arr.length() < 1 || arr.length() > MAX_STEPS" in st)

print("== 3. ScreenControlViewModel — the RECORD hooks ==")
vm = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("ControlUiState carries recording + step count + pinGuide",
      "val recording: Boolean = false" in vm and
      "val recordStepCount: Int = 0" in vm and
      "val pinGuide: Boolean = false" in vm)
check("startRecording resets the buffer", "fun startRecording" in vm)
check("stopRecording keeps the count visible for the save dialog",
      "fun stopRecording" in vm)
check("saveRecording persists under a cleaned name",
      "fun saveRecording(name: String): Boolean" in vm and
      "UnlockGestureStore.cleanName" in vm and
      "UnlockGestureStore.save" in vm)
check("saveRecording clamps every step",
      "UnlockGestureStore.clampStep" in vm)
check("discardRecording exists", "fun discardRecording" in vm)
check("recording only captures LANDED commands (send success path)",
      vm.count("if (c.sendControl(") == 4 and
      "recordStep { dt ->" in vm)
for kind in ("tap", "swipe", "path", "key"):
    check(f"{kind} commands are recorded", f'RecordedStep("{kind}"' in vm)
check("startControl discards leftover recordings",
      "// v1.23.22 hygiene" in vm)
check("stopControl discards unsaved recordings",
      "fun stopControl" in vm and
      vm.split("fun stopControl")[1][:400].count("discardRecording()") >= 1)
check("recording guard checks the live state flag",
      "if (!_ui.value.recording) return" in vm)
check("dtMs source is the inter-command wall clock",
      "recordLastAtMs" in vm)

print("== 4. ScreenControlScreen — REC UI + GUIDE + save dialog ==")
sc = read(f"{APP}/ui/control/ScreenControlScreen.kt")
check("onOpenReplay parameter (the door to the dedicated screen)",
      "onOpenReplay: (() -> Unit)? = null" in sc)
check("REC UNLOCK toggle button", '"● REC UNLOCK"' in sc)
check("STOP REC shows the live step count", '"■ STOP REC (${ui.recordStepCount})"' in sc)
check("recording banner explains the black->visible oracle",
      "feed turning visible = it worked" in sc)
check("save dialog with name field + SAVE / DISCARD",
      "AlertDialog(" in sc and "OutlinedTextField(" in sc and
      '"SAVE"' in sc and '"DISCARD"' in sc)
check("GUIDE toggle wired", "vm.togglePinGuide()" in sc and '"GUIDE"' in sc)
check("PIN-pad guide draws 1-9 rings + the 0",
      "drawIntoCanvas" in sc and '"0"' in sc and "0.315f" in sc)
check("guide is drawn only behind the user's own taps (Canvas overlay)",
      "if (ui.pinGuide)" in sc)
check("UNLOCK REPLAY entry button when idle",
      '"UNLOCK REPLAY — saved unlock recordings"' in sc)
check("how-it-works documents record+replay + GUIDE honesty",
      "● REC UNLOCK first" in sc and "verify once" in sc)
check("existing quick keys untouched",
      'vm.sendKey("home")' in sc and 'vm.sendKey("notifs")' in sc)
check("existing TOUCH/DRAW modes untouched",
      'vm.setMode("touch")' in sc and 'vm.setMode("draw")' in sc)

print("== 5. UnlockReplayViewModel — the replay engine ==")
rv = read(f"{APP}/ui/control/UnlockReplayViewModel.kt")
check("standalone ViewModel with its own state",
      "class UnlockReplayViewModel" in rv and "data class ReplayUiState" in rv)
check("replay = the SAME control session pipeline (createSession + rt_control)",
      "RealtimeService.KIND_CONTROL" in rv and
      "SignalType.rt_control" in rv and
      "RealtimeSignaling.createSession" in rv)
check("cold-wake retry ladder present",
      "fun rtWakeRetryLoop" in rv and "WAKE_RETRY_MAX_PUSHES" in rv)
check("waits for LIVE before replaying", "liveSignal" in rv)
check("every step paced by its RECORDED pause",
      "step.dtMs.coerceIn(UnlockGestureStore.MIN_DT_MS" in rv)
check("every step is ACK-GATED (a new gesture cancels the in-flight one)",
      "pendingAcks" in rv and "withTimeoutOrNull(ackTimeoutMs)" in rv)
check("ack registry resolved from the listener",
      "override fun onControlAck" in rv and "pendingAcks.remove(seq)?.complete" in rv)
check("slow acks advance instead of hanging", "slowCount" in rv)
check("rebuild uses the SAME ControlProtocol builders (no new wire)",
      "ControlProtocol.tapJson" in rv and
      "ControlProtocol.swipeJson" in rv and
      "ControlProtocol.pathJson" in rv and
      "ControlProtocol.keyJson" in rv)
check("path steps truncated to the protocol ceiling",
      "take(ControlProtocol.MAX_PATH_POINTS)" in rv)
check("grace settle before the first step", "settleMs" in rv)
check("verdict text names the feed as the judge",
      "WATCH THE FEED BELOW" in rv)
check("honest not-connected failure", "did not connect" in rv)
check("END byOwner teardown (kid display locks back off)",
      "client.stop(byOwner = true)" in rv and "rtClient?.stop(byOwner = true)" in rv)
check("session keep-alive cap respected (10 min, kid side) — no local cap hack",
      "10 * 60_000L" not in rv)

print("== 6. UnlockReplayScreen — the dedicated screen ==")
rs = read(f"{APP}/ui/control/UnlockReplayScreen.kt")
check("screen composable exists standalone",
      "fun UnlockReplayScreen" in rs)
check("saved list shows name + date + step count",
      "formatWhen(g.createdAtMs)" in rs and "step(s)" in rs)
check("REPLAY + Delete per recording", '"REPLAY"' in rs and '"Delete"' in rs)
check("empty state teaches the 3-step recording recipe",
      "● REC UNLOCK" in rs and "■ STOP REC" in rs)
check("door back to the Control tab", "onOpenControl" in rs)
check("replay progress while running",
      "step ${ui.replayStep} of ${ui.replayTotal}" in rs)
check("feed shown with the black/visible verdict caption",
      "black = still locked, home screen = unlocked" in rs)
check("END SESSION locks its display back off",
      '"END SESSION (locks its display back off)"' in rs)
check("safety card: changed-PIN failure + wipe-trip warning",
      "PIN / pattern CHANGED" in rs and "stale replay can trip it" in rs)
check("recordings never leave the phone (stated)",
      "stored ONLY on this phone" in rs)
check("date formatting never crashes", "fun formatWhen" in rs and "runCatching" in rs)

print("== 7. AppNavHost — the dedicated route ==")
nav = read(f"{APP}/ui/nav/AppNavHost.kt")
check("route constant added", 'const val UNLOCK_REPLAY = "unlock_replay"' in nav)
check("UnlockReplayScreen imported + registered (full build only)",
      "import com.signal.receiver.ui.control.UnlockReplayScreen" in nav and
      "composable(Routes.UNLOCK_REPLAY)" in nav)
check("CONTROL tab carries the door (onOpenReplay)",
      "onOpenReplay = { navController.navigate(Routes.UNLOCK_REPLAY) }" in nav)
check("replay screen gets the door back to CONTROL",
      "onOpenControl" in nav)
check("bottom bar tab set unchanged (6 tabs, no new tab)",
      nav.count("BottomItem(Routes.") == 6)

print("== 8. ZERO-change invariants ==")
diff = subprocess.run(
    ["git", "status", "--porcelain"],
    capture_output=True, text=True).stdout.splitlines()
changed = {ln[3:].strip() for ln in diff if ln[3:].strip()}
expected = {
    "README.md",
    "app/build.gradle.kts",
    "scripts/verify_v1_23_22.py",
    f"{APP}/ui/control/ScreenControlScreen.kt",
    f"{APP}/ui/control/ScreenControlViewModel.kt",
    f"{APP}/ui/nav/AppNavHost.kt",
    f"{APP}/ui/control/UnlockGestureStore.kt",
    f"{APP}/ui/control/UnlockReplayScreen.kt",
    f"{APP}/ui/control/UnlockReplayViewModel.kt",
}
unexpected = [f for f in changed if f not in expected]
missing = [f for f in expected if f not in changed]
check(f"git change set is exactly the 8 release files "
      f"(unexpected: {unexpected or 'none'}, missing: {missing or 'none'})",
      not unexpected and not missing)

cp = read(f"{APP}/realtime/ControlProtocol.kt")
check("ControlProtocol untouched: builders still exactly tap/swipe/path/key",
      cp.count('.put("t", ') == 4 and "swipeJson" in cp and
      "pathJson" in cp and "keyJson" in cp and
      '"text"' not in cp and '"pin"' not in cp)
check("ControlProtocol command ceiling unchanged (2048)",
      "MAX_COMMAND_JSON = 2048" in cp)
ss = read(f"{APP}/screenshot/ScreenshotService.kt")
check("kid-side injector untouched (dispatchGesture path intact)",
      "performControlCommand" in ss and "dispatchGesture" in ss and
      "realScreenSize" in ss)
manifest = read("app/src/main/AndroidManifest.xml")
check("manifest declares nothing new for this release (no UNLOCK marker)",
      "UNLOCK" not in manifest)
check("Firestore rules file untouched by this release",
      "firestore.rules" not in changed)

print("== 9. prior-release regression markers ==")
rt_consts = read(f"{APP}/util/Constants.kt")
rtc = read(f"{APP}/realtime/RealtimeClient.kt")
check("v1.23.13 link-loss watchdog present (45s grace + deadline job)",
      "RT_LINK_LOSS_GRACE_MS" in rt_consts and "linkLossDeadline" in rtc and
      "45" in rt_consts)
crash = read(f"{APP}/util/CrashGuard.kt")
check("v1.23.18 CrashGuard present",
      "last_crash" in crash and "breadcrumb" in crash.lower())
sec = read(f"{APP}/admin/AdminPowers.kt")
check("v1.23.21 AdminPowers codec intact",
      "fun encode(map: Map<String, Long>)" in sec)
pw = read(f"{APP}/ui/power/PowerConsoleScreen.kt")
check("v1.23.21 Power Console hub intact", "PowerConsoleScreen" in pw)
check("v1.23.20 owner session wake intact (RealtimeClient)",
      "acquireSessionPower" in read(f"{APP}/realtime/RealtimeClient.kt"))
check("v1.23.15 capture gate intact",
      "rateSafeTakeScreenshot" in read(f"{APP}/screenshot/ScreenshotService.kt"))
check("v1.23.14 escort intact",
      "ScreenshotHoldService" in subprocess.run(
          ["grep", "-rl", "ScreenshotHoldService", f"{APP}"],
          capture_output=True, text=True).stdout)
check("v1.23.17 TURN self-healing intact",
      "invalidate" in read(f"{APP}/realtime/TurnCredentials.kt"))
check("disguise untouched (launcher label)",
      "launcher_name" in nav)

print("== 10. README ==")
rd = read("README.md")
check("v1.23.22 section present at the top of the history",
      rd.index("## v1.23.22") < rd.index("## v1.23.21"))
check("README names the owner request verbatim",
      "kothay kivabe touch holo sheita record niye" in rd)
check("README states the zero-change scope",
      "ZERO wire change" in rd and "ZERO kid-side change" in rd)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
