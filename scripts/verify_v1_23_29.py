#!/usr/bin/env python3
"""verify_v1_23_29.py — structural verification of the v1.23.29 KID-SIDE
PATTERN CAPTURE release (owner asked to research it: "ektu gobeshona kore
try koro… kno pattern er system kora jabe na… touch detect korte parbe
amader app").

The research verdict baked into this release: AOSP's LockPatternView
(android-10.0.0_r41 source verified) leaks the draw through its own
accessibility surface — the pad is an ExploreByTouchHelper host whose 9
virtual dot nodes (a) exist only while the finger is down, (b) carry each
dot's REAL hit-rect bounds, and (c) lose ACTION_CLICK the moment the
pattern uses it; every dot added fires a TYPE_WINDOW_CONTENT_CHANGED.

Scope of this release:
  - unlock/PatternRecorder.kt (NEW, pure Kotlin): snapshot-diff state
    machine -> drawn sequence -> one "path" step (DRAW-mode shape), with
    the honesty rules (2+ flips poison, mid-draw join poisons, <4 dots no
    step, detour around skipped intermediates, control-session discard)
  - screenshot/ScreenshotService.kt: pattern event routing + 120 ms pad
    ticker + persistPattern (kid flavor only)
  - kid config: +typeWindowContentChanged (code-filtered)
  - UnlockGestureStore.bestUnlockTrail: ANY proven "unlocked" trail first
  - UI verdict texts updated (pattern capture exists)
  - tests: PatternRecorderTest (20) + UnlockGestureStoreTest (+1)
  - version 1.23.29 / versionCode 145.
"""
import re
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
check("versionCode = 145", "versionCode = 145" in g)
check('versionName = "1.23.29"', 'versionName = "1.23.29"' in g)
check("changelog comment mentions the v1.23.29 release",
      "v1.23.29 KID-SIDE PATTERN CAPTURE" in g)
check("no stale 144 / 1.23.28 version pins",
      "versionCode = 144" not in g and 'versionName = "1.23.28"' not in g)

print("== 2. PatternRecorder — the new pure-Kotlin state machine ==")
pr = read(f"{APP}/unlock/PatternRecorder.kt")
check("class exists with injectable clock",
      "class PatternRecorder(" in pr and "clock: () -> Long" in pr)
check("no Android imports (pure JVM)", "import android" not in pr)
check("honesty: MIN_CELLS is 4 (Android's own minimum)",
      "const val MIN_CELLS = 4" in pr)
check("honesty: mid-draw join poisons", "joined mid-draw: order lost" in pr)
check("honesty: multi-flip poisons", "missed events: order lost" in pr)
check("detour constant outside AOSP's 0.6-cell hit extent",
      "const val DETOUR_CELL_MULT = 0.85" in pr)
check("detour built for skipped intermediates only",
      "fun skippedIntermediates(" in pr and "fun detourPoint(" in pr)
check("first snapshot with exactly ONE used dot is the honest first cell",
      "The first dot's own add event" in pr)
check("clear-and-reseed in the same snapshot",
      "reopens the burst" in pr)
check("control session discards everything",
      "if (UnlockRecorder.controlSessionActive)" in pr)
check("wrong-try detector reused from the PIN recorder",
      "UnlockRecorder.looksLikeWrongTry" in pr)
check("output is a DRAW-mode path step", 'kind = "path"' in pr)
check("durations clamped to a human band",
      "durationMs.coerceIn(400L, 3_000L)" in pr)
check("localized dot text parses (ASCII + Bengali)",
      "'০'..'৯'" in pr)
check("grid fallback assigns row-major ids from positions",
      "fun gridNumbers(" in pr)

print("== 3. ScreenshotService — kid-side wiring ==")
ss = read(f"{APP}/screenshot/ScreenshotService.kt")
check("pattern recorder field exists", "private val patternRecorder = PatternRecorder()" in ss)
check("TYPE_WINDOW_CONTENT_CHANGED branch routes pattern views",
      "AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {" in ss and
      'cls.contains("pattern")' in ss)
check("content-change gated to a LOCKED keyguard",
      ss.count("km?.isKeyguardLocked != true") >= 3)
check("announcement arm snapshots the pad (locale-independent trigger)",
      'the localized "Pattern started" cue' in ss)
check("120 ms pattern ticker with PATTERN_TICK_MS",
      "private const val PATTERN_TICK_MS = 120L" in ss and "fun schedulePatternTick()" in ss)
check("ticker closes on unlock / wrong / gap",
      "patternRecorder.onKeyguardLocked(false)" in ss and "patternRecorder.closeIfIdle()" in ss)
check("pad snapshot reads virtual children bounds + ACTION_CLICK",
      "child.actionList.any {" in ss and "child.getBoundsInScreen(r)" in ss)
check("BFS fallback bounded", "seen < 200" in ss)
check("persistPattern names trails with the cell sequence",
      'fun persistPattern(' in ss and '"$time pattern $cells$verdict"' in ss)
check("looser systemui-ish package gate for the pattern arm",
      "fun isKeyguardishPackage(" in ss)
check("service detach saves an open pattern burst",
      "patternRecorder.closeNow()" in ss)
check("the whole arm is kid-flavor only (AppMode.KID gate intact)",
      "if (!AppMode.KID) return // compile-time dead in the full flavor" in ss)

print("== 4. kid a11y config — the one new event type ==")
xml = read("app/src/kid/res/xml/screenshot_service_config.xml")
check("kid config subscribes content changes",
      'android:accessibilityEventTypes="typeViewClicked|typeAnnouncement|typeWindowContentChanged"' in xml)
check("config comment explains the pattern capture",
      "v1.23.29 PATTERN CAPTURE" in xml)
check("canRetrieveWindowContent still on",
      'android:canRetrieveWindowContent="true"' in xml)

print("== 5. owner side — best-trail ladder + verdicts ==")
st = read(f"{APP}/ui/control/UnlockGestureStore.kt")
seg = st.split("fun bestUnlockTrail(")[1].split("// ------------------------------------------------------------ v1.23.27 wire")[0]
check("ANY proven-unlocked trail is tier 1 (patterns promoted)",
      'val proven = gestures.filter { it.name.contains("unlocked", ignoreCase = true) }' in seg and
      "if (proven.isNotEmpty()) return proven.maxByOrNull { it.createdAtMs }" in seg)
check("digit trails remain tier 2", "val withDigits = gestures.filter" in seg)
check("newest-any fallback intact", "gestures.maxByOrNull { it.createdAtMs }" in seg)

vm = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("zero-trails verdict mentions pattern capture (v1.23.29)",
      "unlocks with a PIN (v1.23.27+) or a pattern (v1.23.29+" in vm)
ur = read(f"{APP}/ui/control/UnlockReplayScreen.kt")
check("docs card explains PIN vs pattern recording versions",
      "PINs record on v1.23.27+; PATTERNs record on v1.23.29+" in ur)
check("stale 'pattern leaves no trail' text gone everywhere",
      "leaves no trail" not in vm and "leave no recordable trail" not in ur)

print("== 6. regression markers still in place ==")
check("PIN recorder untouched (v1.23.27)",
      "class UnlockRecorder(" in read(f"{APP}/unlock/UnlockRecorder.kt"))
check("ugpull/ugrec vocabulary unchanged",
      'const val PULL_TYPE = "ugpull"' in read(f"{APP}/realtime/ControlProtocol.kt") and
      'const val REC_PREFIX = "ugrec:"' in read(f"{APP}/realtime/ControlProtocol.kt"))
check("commandForStep shared replay builder intact (v1.23.28)",
      "fun commandForStep(" in read(f"{APP}/realtime/ControlProtocol.kt"))
check("in-session PULL UNLOCK intact (v1.23.28)",
      "fun pullAndUnlock(" in vm)
check("GUIDE real-position learning intact (v1.23.28)",
      "fun digitPositions(" in st)

print("== 7. tests ==")
pt = read(f"{TST}/unlock/PatternRecorderTest.kt")
n_tests = len(re.findall(r"@Test", pt))
check("PatternRecorderTest exists with 20 tests", n_tests == 20)
for marker in [
    "capturesDrawOrderAndBuildsReplayablePath",
    "joiningMidDrawPoisonsTheTrail",
    "twoNewFlipsInOneSnapshotPoisonTheTrail",
    "clearClosesWrongTryAndSeedsTheNextAttempt",
    "skippedIntermediateGetsADetour",
    "laterDrawnIntermediateStillGetsDetoured",
    "prefixIntermediateIsCrossedNotDetoured",
    "capturedStepSurvivesStoreAndWireRoundtrips",
    "controlSessionDiscardsAndBlocksRecording",
]:
    check(f"test: {marker}", marker in pt)
gt = read(f"{TST}/ui/control/UnlockGestureStoreTest.kt")
check("store test: proven pattern beats newer digit trail",
      "bestUnlockTrailPromotesProvenPatternOverNewerDigitTrail" in gt)
n_store = len(re.findall(r"@Test", gt))
check(f"UnlockGestureStoreTest grew (23 -> {n_store} tests)", n_store == 24)
check("no TODO / placeholder markers in the new surface",
      "TODO" not in pt and "XXX" not in pt)

print()
if FAILS:
    print(f"RESULT: {len(FAILS)} FAIL(S)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("RESULT: ALL PASS")
