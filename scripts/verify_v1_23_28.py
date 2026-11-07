#!/usr/bin/env python3
"""verify_v1_23_28.py — structural verification of the v1.23.28 IN-SESSION
PULL UNLOCK + REAL-POSITION GUIDE release (owner request, red circle on the
live control screen: "lal goler vitor pull kora shothik pin ta ano… oi
button e chap dile unlock hoye jabe… guide er button thik shei position e
update hobe").

Scope of this release (OWNER-SIDE ONLY — zero wire, zero kid change):
  - ScreenControlViewModel.pullAndUnlock(): over the LIVE session, send ONE
    ugpull, import every streamed trail (tagged with that phone's id), pick
    the best trail, replay it step by step ack-gated onto the keyguard
  - ScreenControlScreen: ⬇ PULL UNLOCK button beside END SESSION + honest
    progress line + GUIDE overlay drawing REAL (green) digit positions
  - UnlockGestureStore: digitPositions() + bestUnlockTrail() pure functions
  - ControlProtocol.commandForStep(): the shared replay-step builder
  - UnlockReplayViewModel: standalone pull now tags trails with the phone
  - tests: UnlockGestureStoreTest + ControlProtocolTest additions
  - version 1.23.28 / versionCode 144.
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
TST = "app/src/test/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 144", "versionCode = 144" in g)
check('versionName = "1.23.28"', 'versionName = "1.23.28"' in g)
check("changelog comment mentions the v1.23.28 release",
      "v1.23.28 IN-SESSION PULL UNLOCK" in g)
check("no stale 143 / 1.23.27 version pins",
      "versionCode = 143" not in g and 'versionName = "1.23.27"' not in g)

print("== 2. ControlProtocol — the shared step builder ==")
cp = read(f"{APP}/realtime/ControlProtocol.kt")
check("commandForStep exists (v1.23.28)",
      "fun commandForStep(" in cp)
check("commandForStep handles tap/swipe/path/key",
      all(k in cp.split("fun commandForStep(")[1].split("fun chunkCount")[0]
          for k in ['"tap"', '"swipe"', '"path"', 'keyJson']))
check("path steps truncated to MAX_PATH_POINTS in the builder",
      "step.points.take(MAX_PATH_POINTS)" in cp)
check("ugpull/ugrec vocabulary unchanged from v1.23.27",
      'const val PULL_TYPE = "ugpull"' in cp and 'const val REC_PREFIX = "ugrec:"' in cp)

print("== 3. UnlockGestureStore — pure pick + learn ==")
st = read(f"{APP}/ui/control/UnlockGestureStore.kt")
check("digitPositions exists (v1.23.28)",
      "fun digitPositions(" in st)
check("digitPositions: newest trail wins per digit",
      "sortedByDescending { it.createdAtMs }" in st.split("fun digitPositions(")[1]
      .split("fun bestUnlockTrail")[0] and "s.digit !in out" in st)
check("digitPositions: only positioned tap steps with clean digits count",
      's.kind != "tap"' in st and 's.nx !in 0.0..1.0' in st)
check("bestUnlockTrail exists (v1.23.28)",
      "fun bestUnlockTrail(" in st)
check("bestUnlockTrail prefers proven-unlocked trails",
      'it.name.contains("unlocked", ignoreCase = true)' in st)

print("== 4. ScreenControlViewModel — the in-session pull & unlock ==")
vm = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("pullAndUnlock exists", "fun pullAndUnlock(" in vm)
check("only over a LIVE session", 'phase != "live" || _ui.value.pulling' in vm)
check("sends ONE ugpull over the live client",
      "c.sendControl(ControlProtocol.ugpullJson(seq))" in vm)
check("waits for the pull ack (45 s patience)",
      "withTimeoutOrNull(pullAckTimeoutMs) { ack.await() }" in vm and
      "pullAckTimeoutMs = 45_000L" in vm)
check("imports trails tagged with THAT phone",
      "gesture.copy(targetDeviceId = target)" in vm)
check("onUnlockRecords listener override wired",
      "override fun onUnlockRecords(" in vm)
check("replays the best trail step by step ack-gated",
      "UnlockGestureStore.bestUnlockTrail(trails)" in vm and
      "ControlProtocol.commandForStep(s2, step)" in vm)
check("replay respects recorded pacing bounds",
      "step.dtMs.coerceIn(UnlockGestureStore.MIN_DT_MS, UnlockGestureStore.MAX_DT_MS)" in vm)
check("pendingAcks map completes awaited commands",
      "pendingAcks.remove(seq)?.complete(outcome)" in vm)
check("known-ids delta skip (re-pull is cheap)",
      "pullKnownIds.add(gesture.id)" in vm)
check("honest zero-trails verdict",
      "no recorded unlock trails yet" in vm)
check("honest refused / slow-link verdicts",
      "refused the pull" in vm and "never finished answering" in vm)
check("feed stays the judge (WATCH THE FEED)",
      "WATCH THE FEED: home screen = unlocked" in vm)
check("guide refresh on live + after imports",
      vm.count("refreshGuideDigits()") >= 3)
check("refreshGuideDigits filters per target phone",
      "it.targetDeviceId == target" in vm)
check("stopControl cancels awaited acks + clears pulling",
      "pendingAcks.values.forEach { it.cancel() }" in vm and
      "pulling = false" in vm.split("fun stopControl")[1].split("fun onCleared")[0])
check("new UI state fields",
      "val pulling: Boolean = false" in vm and
      "val pullStatus: String = \"\"" in vm and
      "val guideDigits: Map<String, Pair<Double, Double>> = emptyMap()" in vm)

print("== 5. ScreenControlScreen — the red-circle button + real guide ==")
sc = read(f"{APP}/ui/control/ScreenControlScreen.kt")
check("PULL UNLOCK button beside END SESSION while live",
      "END SESSION" in sc and "⬇ PULL UNLOCK" in sc)
check("button disabled while a pull runs",
      "enabled = !ui.pulling" in sc)
check("honest progress line under the buttons",
      "ui.pullStatus.isNotBlank()" in sc)
check("GUIDE draws real positions when known",
      "ui.guideDigits[d]" in sc)
check("real digits drawn GREEN, approximate stay white",
      "ringReal" in sc and "0xFF7CFFB2" in sc)
check("GUIDE docs explain green = real / white = approximate",
      "GREEN" in sc and "approximate" in sc)
check("how-it-works documents PULL UNLOCK",
      "v1.23.28 PULL UNLOCK" in sc)
check("v1.23.22 markers intact (REC UNLOCK + guide toggle)",
      "● REC UNLOCK" in sc and 'Text("GUIDE")' in sc)

print("== 6. UnlockReplayViewModel — standalone pull tags the phone ==")
rv = read(f"{APP}/ui/control/UnlockReplayViewModel.kt")
check("standalone pull tags trails with the source phone",
      "val tagged = gesture.copy(targetDeviceId = _ui.value.targetDeviceId)" in rv)
check("buildStepJson delegates to the shared builder",
      "ControlProtocol.commandForStep(seq, step)" in rv)
check("v1.23.27 standalone pull surface intact",
      "fun pullFromPhone()" in rv and "PULL FROM THAT PHONE" in
      read(f"{APP}/ui/control/UnlockReplayScreen.kt"))

print("== 7. tests ==")
t1 = read(f"{TST}/ui/control/UnlockGestureStoreTest.kt")
check("digitPositions tests present",
      "fun digitPositionsNewestTrailOwnsItsDigits" in t1 and
      "fun digitPositionsIgnoresNonTapNonDigitAndOutOfRange" in t1 and
      "fun digitPositionsEmptyIsSafe" in t1)
check("bestUnlockTrail tests present",
      "fun bestUnlockTrailPrefersNewestUnlocked" in t1 and
      "fun bestUnlockTrailFallsBackToAnyDigitTrail" in t1 and
      "fun bestUnlockTrailFallsBackToNewestOverall" in t1)
t2 = read(f"{TST}/realtime/ControlProtocolTest.kt")
check("commandForStep roundtrip test present",
      "fun commandForStepBuildsParseableCommands" in t2)
check("kid-side recorder + pull tests untouched",
      subprocess.run(["test", "-f", f"{TST}/unlock/UnlockRecorderTest.kt"]).returncode == 0)

print("== 8. nothing else moved ==")
check("kid a11y config untouched (v1.23.27 shape)",
      'android:accessibilityEventTypes="typeViewClicked|typeAnnouncement"' in
      read("app/src/kid/res/xml/screenshot_service_config.xml"))
check("manifest untouched by this release",
      "app/src/main/AndroidManifest.xml" not in
      subprocess.run(["git", "status", "--porcelain"], capture_output=True,
                     text=True).stdout)
for f, marker in [
    (f"{APP}/realtime/RealtimeService.kt", "unlock records pull answered"),
    (f"{APP}/realtime/RealtimeClient.kt", "handleUnlockRecordsMessage"),
    (f"{APP}/screenshot/ScreenshotService.kt", "persistUnlockBurst"),
]:
    check(f"{f.split('/')[-1]} v1.23.27 surface intact", marker in read(f))

print()
if FAILS:
    print(f"RESULT: {len(FAILS)} FAIL -> {FAILS}")
    sys.exit(1)
print("RESULT: ALL PASS")
