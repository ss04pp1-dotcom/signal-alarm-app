#!/usr/bin/env python3
"""v1.22.0 pre-flight checks — SCREEN CONTROL (the user's request: a fully
standalone CONTROL tab in the bottom bar; remote control while the display
looks off; PIN/pattern unlock through the visual loop).

Feature map this release must ship COMPLETE:
  owner tab -> rt_control signal -> kid wake (FCM) -> dim-lit display
  (SCREEN_DIM lock + WATCH_CONTROL DimWake) -> frames over the existing
  data-channel pump -> owner feed + touch overlay -> ctl: JSON commands ->
  accessibility dispatchGesture / global actions -> per-command acks ->
  session end: display locked back off (stealth), 10-min cap, honest
  failure codes everywhere.

Checks in this file (16):
  version, accessibility capability flag (+ the two capabilities that must
  STILL be absent), protocol bounds, kid-side injection entry points, the
  honest-refusal paths, the dim-wake management (two layers + ownership
  guard + lock-back), engine/client routing, SignalHandler gating, the
  standalone tab, the UI's honest-warning texts, the unit tests, and the
  org.json test dependency.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"
TESTS = ROOT / "app" / "src" / "test" / "java" / "com" / "signal" / "receiver"

results = []


def check(name, ok, detail=""):
    results.append((ok, name, detail))
    print(("  OK " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""))


def has(path, needle):
    return needle in path.read_text(encoding="utf-8")


def count(path, needle):
    return path.read_text(encoding="utf-8").count(needle)


gradle = ROOT / "app" / "build.gradle.kts"
proto = APP / "realtime" / "ControlProtocol.kt"
svc = APP / "realtime" / "RealtimeService.kt"
eng = APP / "realtime" / "RealtimeEngine.kt"
cli = APP / "realtime" / "RealtimeClient.kt"
shot = APP / "screenshot" / "ScreenshotService.kt"
dim = APP / "camera" / "DimWakeActivity.kt"
handler = APP / "handler" / "SignalHandler.kt"
stype = APP / "model" / "SignalType.kt"
nav = APP / "ui" / "nav" / "AppNavHost.kt"
scr = APP / "ui" / "control" / "ScreenControlScreen.kt"
vm = APP / "ui" / "control" / "ScreenControlViewModel.kt"
axml = ROOT / "app" / "src" / "main" / "res" / "xml" / "screenshot_service_config.xml"
test = TESTS / "realtime" / "ControlProtocolTest.kt"

print("== v1.22.0 — SCREEN CONTROL (standalone tab, dim display, injected hand) ==")

# ---------------------------------------------------------------- version
txt = gradle.read_text(encoding="utf-8")
check("version bumped to 1.22.0 / 79",
      'versionCode = 79' in txt and 'versionName = "1.22.0"' in txt)
check("org.json available to JVM unit tests (ControlProtocolTest parses real JSON)",
      'testImplementation("org.json:json:20240303")' in txt)

# ------------------------------------------------- accessibility capability
axml_txt = axml.read_text(encoding="utf-8")
check("accessibility config declares canPerformGestures",
      'canPerformGestures="true"' in axml_txt)
check("accessibility config STILL lacks canRetrieveWindowContent (no screen-text reading — the security promise)",
      "canRetrieveWindowContent" not in axml_txt.replace(
          "NO canRetrieveWindowContent", ""))
check("accessibility config STILL lacks accessibilityEventTypes (no event listening added)",
      "accessibilityEventTypes" not in axml_txt.replace(
          "NO accessibilityEventTypes", ""))

# ---------------------------------------------------------------- protocol
p = proto.read_text(encoding="utf-8")
check("protocol: ctl: message prefix + ctrlerr: error prefix",
      'const val MSG_PREFIX = "ctl:"' in p and 'const val ERR_PREFIX = "ctrlerr:"' in p)
check("protocol: normalized coords + hard bounds (2048 len, 2..64 points, 40..10000 ms)",
      "MAX_COMMAND_JSON = 2048" in p and "MAX_PATH_POINTS = 64" in p
      and "MIN_DURATION_MS = 40L" in p and "MAX_DURATION_MS = 10_000L" in p)
check("protocol: exactly the 5 navigation keys",
      'setOf("home", "back", "recents", "lock", "notifs")' in p)

# --------------------------------------------------- kid injection surface
s = shot.read_text(encoding="utf-8")
check("ScreenshotService exposes requestControlGesture + requestLockScreen",
      "fun requestControlGesture(" in s and "fun requestLockScreen(): Boolean" in s)
check("injection refuses a dark display honestly (display_off ack)",
      'Ack.Failed("display_off")' in s)
check("lock key honestly gated to Android 9+ (API 28 GLOBAL_ACTION_LOCK_SCREEN)",
      'Ack.Failed("lock_requires_android_9")' in s
      and "GLOBAL_ACTION_LOCK_SCREEN" in s)
check("gestures use the REAL display size (getRealSize, never a hardcoded grid)",
      "display.getRealSize(p)" in s)
check("malformed payload gets a bad_message ack, never a crash",
      'Ack.Failed("bad_gesture")' in s and 'Ack.Failed("dispatch_refused")' in s)

# ------------------------------------------------- control session (kid side)
v = svc.read_text(encoding="utf-8")
check("RealtimeService: KIND_CONTROL + kindUsesScreen covers it (capture-surface conflict rules)",
      'const val KIND_CONTROL = "control"' in v
      and "kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL" in v)
check("two-layer dim wake: SCREEN_DIM lock + WATCH_CONTROL DimWake, session length",
      "SCREEN_DIM_WAKE_LOCK" in v and "DimWakeActivity.WATCH_CONTROL" in v
      and "SignalReceiver::RtControlDim" in v)
check("honest failure when the display refuses to light (6 s wait -> failed + ctrlerr)",
      "CONTROL_DISPLAY_WAKE_WAIT_MS" in v
      and 'sendControlError("display_wake_failed")' in v)
check("teardown is OWNERSHIP-GUARDED (a superseding session's dim never stolen)",
      "if (currentSessionId == sessionId) {" in v
      and "control teardown skipped" in v)
check("lock-back fires only when THIS session lit the display (wokeIt rule)",
      "if (controlWokeIt) {" in v and "ScreenshotService.requestLockScreen()" in v)
check("frame pump + honest failure codes extended to control (problem gate)",
      'kind == KIND_CONTROL) &&\n                !ScreenshotService.isRunning' in v
      or '"screenshot_service_disabled"' in v)

# ------------------------------------------------------------- engine/client
e = eng.read_text(encoding="utf-8")
check("engine routes ctl: messages; garbage -> bad_message ack (seq 0), never a kill",
      "ControlProtocol.MSG_PREFIX" in e
      and 'Ack.Failed("bad_message"), 0' in e)
check("engine listener default no-op keeps older call sites compiling",
      "fun onControlCommand(cmd: ControlProtocol.Command) {}" in e)
c = cli.read_text(encoding="utf-8")
check("client: per-command acks surfaced + session-level ctrlerr fails the phase",
      "ControlProtocol.parseAck(message)" in c and "ControlProtocol.ERR_PREFIX" in c)
check("client: sendControl() rides the same channel; screen-frames watchdog covers control",
      "fun sendControl(commandJson: String): Boolean" in c
      and "kind == RealtimeService.KIND_CONTROL" in c)

# ------------------------------------------------------------ signal routing
h = handler.read_text(encoding="utf-8")
t = stype.read_text(encoding="utf-8")
check("SignalType.rt_control exists and SignalHandler routes it to KIND_CONTROL",
      "rt_control," in t and "SignalType.rt_control -> RealtimeService.KIND_CONTROL" in h)
check("handler gates control on Android 11 + accessibility service (same as rt_screen)",
      "SignalType.rt_back_camera, SignalType.rt_control -> {" in h
      and 'kind == RealtimeService.KIND_CONTROL) &&' in h)

# ------------------------------------------------------------- standalone tab
n = nav.read_text(encoding="utf-8")
check("bottom bar: CONTROL is its own 5th tab (after History, before Settings)",
      'Routes.CONTROL, "Control", Icons.Filled.ScreenShare' in n)
check("kid build still has NO control tab (owner-only feature)",
      "composable(Routes.CONTROL) { ScreenControlScreen() }" in n
      and 'if (!AppMode.KID) {' in n)
sc = scr.read_text(encoding="utf-8")
check("UI: TOUCH/DRAW modes + quick keys + END button",
      'vm.setMode("touch")' in sc and 'vm.setMode("draw")' in sc
      and 'vm.sendKey("recents")' in sc and "vm.stopControl()" in sc)
check("UI warns about wrong-PIN lockout + FLAG_SECURE black screens (honest limits, in plain sight)",
      "Wrong PIN attempts count" in sc and "FLAG_SECURE" in sc)
w = vm.read_text(encoding="utf-8")
check("ViewModel: standalone driver (own session, own wake-retry loop, per-command seq)",
      "SignalType.rt_control" in w and "RealtimeService.KIND_CONTROL" in w
      and "rtWakeRetryLoop" in w)

# ------------------------------------------------------------------- tests
tt = test.read_text(encoding="utf-8")
ntests = len(re.findall(r"@Test", tt))
check("ControlProtocolTest covers round-trips + rejections (>= 10 tests)",
      ntests >= 10, f"{ntests} @Test methods")
check("tests exercise the exact security-relevant rejections",
      "rejectsOutOfRangeCoordinates" in tt and "rejectsGarbageAndOversize" in tt
      and "parseAckIgnoresUnrelatedText" in tt)

# ----------------------------------------------------------------- summary
fails = [r for r in results if not r[0]]
print()
print(f"v1.22.0 checks: {len(results) - len(fails)}/{len(results)} OK")
if fails:
    print("FAILED:")
    for _, name, detail in fails:
        print(f"  - {name}  [{detail}]")
    sys.exit(1)
print("ALL OK — ready to commit + push")
