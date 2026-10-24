#!/usr/bin/env python3
"""v1.22.0 pre-push STRUCTURE audit — every load-bearing symbol the release
introduced must be present in the file that owns it. Companion to
balance_check_v1220.py (this is the WHAT, that is the SYNTAX)."""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"

CHECKS = [
    ("realtime/RealtimeService.kt", [
        'const val KIND_CONTROL = "control"',
        "val controlDimAwake = MutableStateFlow(false)",
        "private var controlDimWakeLock",
        "override fun onControlCommand(cmd: ControlProtocol.Command)",
        "DimWakeActivity.WATCH_CONTROL",
        "ScreenshotService.requestLockScreen()",
        "control display wake failed",
        "return@coroutineScope",
        'kind == KIND_SCREEN || kind == KIND_SCREEN_AUDIO || kind == KIND_CONTROL',
    ]),
    ("realtime/RealtimeEngine.kt", [
        "fun onControlCommand(cmd: ControlProtocol.Command) {}",
        "ControlProtocol.MSG_PREFIX",
        "fun sendControlText(text: String)",
        "fun sendControlError(reason: String)",
    ]),
    ("realtime/RealtimeClient.kt", [
        "fun onControlAck(seq: Long, outcome: String, detail: String) {}",
        "ControlProtocol.parseAck(message)",
        "fun sendControl(commandJson: String): Boolean",
        "ControlProtocol.ERR_PREFIX",
        "RealtimeService.KIND_CONTROL",
    ]),
    ("realtime/ControlProtocol.kt", [
        'const val MSG_PREFIX = "ctl:"',
        "fun parseCommand(json: String?)",
        "fun parseAck(text: String)",
        'const val ERR_PREFIX = "ctrlerr:"',
        "fun tapJson(seq: Long",
        "fun swipeJson(seq: Long",
        "fun pathJson(seq: Long",
        "fun keyJson(seq: Long",
    ]),
    ("screenshot/ScreenshotService.kt", [
        "fun requestControlGesture(",
        "fun requestLockScreen(): Boolean",
        "private fun performControlCommand(",
        "private fun runKey(",
        "private fun realScreenSize(",
        "StrokeDescription(p, 0L, controlTapMs())",
        "StrokeDescription(p, 0L, d)",
        "override fun onCompleted(gestureDescription: GestureDescription?)",
        "override fun onCancelled(gestureDescription: GestureDescription?)",
    ]),
    ("camera/DimWakeActivity.kt", [
        'const val WATCH_CONTROL = "control"',
        "CONTROL_CAP_MS = 10 * 60_000L + 30_000L",
        "RealtimeService.controlDimAwake",
    ]),
    ("handler/SignalHandler.kt", [
        "SignalType.rt_control -> RealtimeService.KIND_CONTROL",
        "SignalType.rt_back_camera, SignalType.rt_control -> {",
    ]),
    ("model/SignalType.kt", [
        "rt_control,",
    ]),
    ("ui/nav/AppNavHost.kt", [
        'Routes.CONTROL, "Control", Icons.Filled.ScreenShare',
        "composable(Routes.CONTROL) { ScreenControlScreen() }",
    ]),
    ("ui/control/ScreenControlScreen.kt", [
        "fun ScreenControlScreen(",
        "private fun ControlFeed(",
        "detectDragGestures(",
        'vm.sendKey("home")',
        "vm.sendPath(mapped, dur)",
    ]),
    ("ui/control/ScreenControlViewModel.kt", [
        "class ScreenControlViewModel(",
        "fun startControl()",
        "fun sendTap(nx: Double, ny: Double)",
        "fun sendSwipe(",
        "fun sendPath(",
        "fun sendKey(action: String)",
        "SignalType.rt_control",
        "RealtimeService.KIND_CONTROL",
    ]),
]

XML_CHECKS = [
    ("app/src/main/res/xml/screenshot_service_config.xml", [
        'canTakeScreenshot="true"',
        'canPerformGestures="true"',
    ]),
]

GRADLE = [
    ("app/build.gradle.kts", [
        'versionCode = 79',
        'versionName = "1.22.0"',
        'testImplementation("org.json:json:20240303")',
    ]),
]


def run(rel_pairs, base: Path) -> bool:
    ok = True
    for rel, needles in rel_pairs:
        path = base / rel
        if not path.exists():
            print(f"MISSING FILE {rel}")
            ok = False
            continue
        text = path.read_text(encoding="utf-8")
        for n in needles:
            cnt = text.count(n)
            if cnt < 1:
                print(f"MISS  {rel}: {n[:64]!r}")
                ok = False
            else:
                print(f"OK    {rel}: {n[:64]!r} x{cnt}")
    return ok


def main() -> int:
    ok = run(CHECKS, APP)
    ok = run(XML_CHECKS, ROOT) and ok
    ok = run(GRADLE, ROOT) and ok
    print("STRUCT: OK" if ok else "STRUCT: FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
