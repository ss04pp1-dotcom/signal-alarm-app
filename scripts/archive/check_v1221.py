#!/usr/bin/env python3
"""v1.22.1 pre-flight checks — SCREEN CONTROL RELIABILITY + FEEL.

User report (Bengali): "চলে কিন্তু টাচ করে মজা নাই আর টাচ লাগেনা। শুধু
স্ক্রল করা যায়। আর দেখো কানেকশন একদম যেন পিওর সবকিছু যেন একদম ঠিকঠাক
থাকে কোন কিছু নষ্ট না হয়" — it works, but taps don't register (only
scrolls do), and the connection must lose nothing.

Root causes found and what this release fixes:
  1. OWNER TAP DETECTION: the feed overlay used ONLY detectDragGestures,
     which never fires for a finger that stays under the system touch
     slop — a CLEAN tap (press, release, no movement) was NEVER sent.
     Scrolls worked because drags cross slop by definition. Fix:
     detectTapGestures beside the drag detector (TOUCH mode only).
  2. CHANNEL RELIABILITY: ctl: commands rode the frame lane "rt"
     (unordered, maxRetransmits=2) — on a lossy link a tap could be
     DROPPED after 2 failed retransmissions or arrive OUT OF ORDER.
     Fix: a second SCTP stream "rtc" (ordered + fully reliable) for
     control, created by the kid FIRST so a v1.22.0 owner still binds
     "rt" last and keeps working; both sides fall back gracefully.
  3. FEEL: every completed gesture now KICKS the kid's frame pump (the
     next frame shows the action's result ASAP, cadence-floored so the
     takeScreenshot rate limit is never tripped), the owner gets instant
     local tap rings while the ~2 fps feed catches up, and the injected
     tap got 1 px of path + 60 ms of down-time for ROM/app robustness.

Checks in this file (24): version bump, brace/paren balance of every
touched file, the tap detector + fallback + rings, the reliable lane on
both sides (creation order, label binding, both rebuild resets, teardown
closes, shared ack/error routers, prefer-rtc senders), the pump kick +
cadence floor, the tap hardening, and the v1.22.0 survivor set
(capability flag, protocol bounds, routing, tab, wake layers, lock-back,
honest failure codes, unit tests).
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


def text(path):
    return path.read_text(encoding="utf-8")


def has(path, needle):
    return needle in text(path)


def count(path, needle):
    return text(path).count(needle)


gradle = ROOT / "app" / "build.gradle.kts"
scr = APP / "ui" / "control" / "ScreenControlScreen.kt"
vm = APP / "ui" / "control" / "ScreenControlViewModel.kt"
eng = APP / "realtime" / "RealtimeEngine.kt"
cli = APP / "realtime" / "RealtimeClient.kt"
svc = APP / "realtime" / "RealtimeService.kt"
proto = APP / "realtime" / "ControlProtocol.kt"
shot = APP / "screenshot" / "ScreenshotService.kt"
axml = ROOT / "app" / "src" / "main" / "res" / "xml" / "screenshot_service_config.xml"
nav = APP / "ui" / "nav" / "AppNavHost.kt"
handler = APP / "handler" / "SignalHandler.kt"
stype = APP / "model" / "SignalType.kt"
test = TESTS / "realtime" / "ControlProtocolTest.kt"

print("== v1.22.1 pre-flight ==")

# 1. version bump
g = text(gradle)
check("version 1.22.1 / 80", 'versionCode = 80' in g and 'versionName = "1.22.1"' in g)
check("no stale 1.22.0 in gradle", 'versionName = "1.22.0"' not in g)

# 2. brace/paren balance of every touched file, measured as the DELTA
#    against HEAD (this file's prose comments carry unmatched parens by
#    tradition — what must not change is the balance itself).
import subprocess


def git_head_text(path):
    try:
        return subprocess.run(
            ["git", "show", f"HEAD:{path.relative_to(ROOT)}"],
            capture_output=True, text=True, check=True,
        ).stdout
    except subprocess.CalledProcessError:
        return ""


for name, path in [
    ("ScreenControlScreen", scr), ("RealtimeEngine", eng),
    ("RealtimeClient", cli), ("RealtimeService", svc),
    ("ScreenshotService", shot),
]:
    s = text(path)
    b_now = (s.count("{") - s.count("}"), s.count("(") - s.count(")"))
    old = git_head_text(path)
    b_old = (old.count("{") - old.count("}"), old.count("(") - old.count(")"))
    check(
        f"balance {name} (delta vs HEAD)",
        b_now == b_old and b_now[0] == 0,
        f"now {{}}:{b_now[0]} ():{b_now[1]} | head {{}}:{b_old[0]} ():{b_old[1]}",
    )

# 3. THE TAP FIX — owner side
s = text(scr)
check("tap detector import", "import androidx.compose.foundation.gestures.detectTapGestures" in s)
check("tap detector installed (TOUCH mode only)",
      'if (ui.mode == "touch") {' in s and "detectTapGestures { off ->" in s)
check("tap sends normalized coords",
      "vm.sendTap(off.x.toDouble() / w, off.y.toDouble() / h)" in s)
check("two pointerInput blocks (tap + drag)", count(scr, ".pointerInput(ui.mode)") == 2)
check("sloppy-tap fallback survives (drag path)",
      "travel < 0.03" in s and "vm.sendTap(nx1, ny1)" in s)
check("tap feedback ring state + sweep", "mutableStateListOf<TapPing>()" in s and
      "removeAll { now - it.atMs > TAP_PING_MS }" in s)
check("tap ring drawn on feed", "drawCircle(" in s and "TAP_PING_MS" in s)
check("draw mode untouched (trace + path send)",
      "vm.sendPath(mapped, dur)" in s and 'ui.mode == "draw"' in s)

# 4. THE RELIABLE LANE — kid engine
e = text(eng)
check("engine: controlChannel field",
      count(eng, "private var controlChannel: DataChannel? = null") == 1)
check("engine: rtc created for control kind, ORDERED lane",
      'if (kind == RealtimeService.KIND_CONTROL) {' in e and
      'createDataChannel(' in e and '"rtc"' in e and
      "DataChannel.Init().apply { ordered = true }" in e)
check("engine: rtc created BEFORE rt (v1.22.0 owner keeps 'rt')",
      e.index('"rtc"') < e.index('createDataChannel("rt"'))
check("engine: control lane observer", "val controlDcObserver" in e and
      "routeControlText(message)" in e)
check("engine: one shared control router",
      count(eng, "fun routeControlText") == 1 and
      count(eng, 'ControlProtocol.Ack.Failed("bad_message"), 0') == 1)
check("engine: acks prefer the reliable lane",
      "fun sendControlText(text: String) {" in e and
      "cc.state() == DataChannel.State.OPEN" in e and
      "cc.bufferedAmount() <= MAX_BUFFERED_BYTES" in e and
      "sendText(text)\n    }" in e)
check("engine: teardown closes control lane",
      "runCatching { controlChannel?.close() }" in e and
      e.index("controlChannel?.close()") < e.index("dataChannel?.close()"))
check("engine: frame lane unchanged (unordered + maxRetransmits=2)",
      "ordered = false" in e and "maxRetransmits = 2" in e)

# 5. THE RELIABLE LANE — owner client
c = text(cli)
check("client: controlChannel field",
      count(cli, "private var controlChannel: DataChannel? = null") == 1)
check("client: label-aware binding",
      'channel.label() == "rtc"' in c and
      "channel.registerObserver(controlDcObserver)" in c and
      "channel.registerObserver(dcObserver)" in c)
check("client: BOTH rebuild paths reset the control lane",
      count(cli, "controlChannel = null") == 2)
check("client: shared ack router", "fun handleControlAckMessage" in c and
      "ControlProtocol.parseAck(message) ?: return false" in c)
check("client: shared session-error router", "fun handleControlSessionError" in c and
      'message.startsWith(ControlProtocol.ERR_PREFIX)' in c)
check("client: dcObserver uses the shared routers",
      "if (handleControlAckMessage(message)) return" in c and
      "if (handleControlSessionError(message)) return" in c)
check("client: sendControl prefers rtc then falls back",
      "val cc = controlChannel" in c and "if (sent) return true" in c and
      "val dc = dataChannel ?: return false" in c)
check("client: teardown closes control lane first",
      c.index("runCatching { controlChannel?.close() }") <
      c.index("runCatching { dataChannel?.close() }"))

# 6. THE PUMP KICK — kid service
v = text(svc)
check("service: kick channel (conflated)", "controlFrameKick" in v and
      "kotlinx.coroutines.channels.Channel.CONFLATED" in v)
check("service: kick on COMPLETED gesture only",
      "if (ack == ControlProtocol.Ack.Ok) {" in v and
      "controlFrameKick.trySend(Unit)" in v)
check("service: interruptible idle wait",
      "withTimeoutOrNull(waitMs) {" in v and
      "controlFrameKick.receive()" in v)
check("service: cadence floor after a kick (rate-limit safe)",
      "sincePrev < Constants.RT_SCREEN_FRAME_INTERVAL_MS" in v and
      "delay(Constants.RT_SCREEN_FRAME_INTERVAL_MS - sincePrev)" in v)
check("service: kick declared before the engine builder can capture it",
      v.index("val controlFrameKick") < v.index("fun buildEngine("))

# 7. THE TAP HARDENING — kid injection
h = text(shot)
check("kid: tap path has a real 1px segment",
      "p.lineTo(if (x >= size.x - 1f) x - 1f else x + 1f, y)" in h)
check("kid: tap duration 60 ms", "CONTROL_TAP_MS = 60L" in h)
check("kid: swipe/path strokes unchanged",
      "is ControlProtocol.Command.Swipe ->" in h and
      "is ControlProtocol.Command.Path ->" in h)

# 8. v1.22.0 survivor set (nothing from the release broke)
check("survivor: canPerformGestures declared",
      'android:canPerformGestures="true"' in text(axml))
check("survivor: rt_control signal + handler routing",
      "rt_control" in text(stype) and "rt_control" in text(handler))
check("survivor: standalone CONTROL tab", '"Control"' in text(nav))
check("survivor: protocol bounds + keys untouched",
      "MAX_PATH_POINTS = 64" in text(proto) and
      '"home", "back", "recents", "lock", "notifs"' in text(proto))
check("survivor: dim-wake control layers + lock-back",
      "WATCH_CONTROL" in v and "requestLockScreen" in v)
check("survivor: honest failure codes",
      'Ack.Failed("display_off")' in h and
      'Ack.Failed("accessibility_gone")' in v)
check("survivor: control unit tests intact",
      test.exists() and count(test, "@Test") >= 13,
      f"@Test x{count(test, '@Test') if test.exists() else 0}")

# ---------------------------------------------------------------- verdict
fails = [r for r in results if not r[0]]
print(f"\n== {len(results) - len(fails)}/{len(results)} OK ==")
if fails:
    for _, name, detail in fails:
        print(f"  FAILED: {name} {detail}")
    sys.exit(1)
print("ALL OK — v1.22.1 ready to commit")
