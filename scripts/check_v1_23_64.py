#!/usr/bin/env python3
"""v1.23.64 — local structural checks (pre-push).

THE OWNER'S THREE ASKS, verified without a device:
  (1) BLACKOUT IS GONE — the whole v1.23.63 feature reverted. The checks
      pin the ABSENCE of every touchpoint (package files, manifest
      entries, the signal type, the device-doc field + repo functions,
      the settings key, the boot re-arm, the presence ensure, the "arm"
      key, the "ctlarm" line, both owner UIs) — comment-aware so honest
      doc mentions of the retirement do not false-positive.
  (2) CONTROL NORMAL-BY-DEFAULT — the control session's display runs at
      its own normal brightness (SCREEN_BRIGHT|ACQUIRE_CAUSES_WAKEUP +
      BRIGHTNESS_OVERRIDE_NONE), the new controlDisplayDim flow drives
      the DimWakeActivity live, and the owner's DIM/LIGHT pair ("dim" /
      "bright" keys) + the control screen toggle ship.
  (3) THE "captures still arrive slower" FIX — BridgeTelemetry's
      stalledRecently, the screenshot upload's degraded FAST lane
      (6 s probe + kick + 12 s bridge), and SignalsListener's degraded
      15 s pending poll (force-past the 60 s gate, inside the Worker's
      60/5-min sigbridge budget).

Run from the repo root:  python3 scripts/check_v1_23_64.py
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
GRADLE = ROOT / "app" / "build.gradle.kts"
TESTS = ROOT / "app" / "src" / "test" / "java" / "com" / "signal" / "receiver"
KID_XML = ROOT / "app" / "src" / "kid" / "res" / "xml" / "screenshot_service_config.xml"

PASS = 0
FAIL = 0


def rel(p: Path) -> str:
    return str(p.relative_to(ROOT))


def check(p: Path, needles, absent=()):
    """Needles must appear; absent must NOT appear OUTSIDE comments."""
    global PASS, FAIL
    text = p.read_text(encoding="utf-8") if p.exists() else None
    if text is None:
        print(f"FAIL {rel(p)}: file missing")
        for _ in needles:
            globals().__setitem__("FAIL", FAIL + 1)
        return
    # Comment-aware view: strip // and /* */ comments and doc bodies.
    stripped = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    stripped = re.sub(r"//[^\n]*", "", stripped)
    for n in needles:
        if n in text:
            print(f"PASS {rel(p)}: has {n[:64]!r}")
            globals()["PASS"] += 1
        else:
            print(f"FAIL {rel(p)}: MISSING {n!r}")
            globals()["FAIL"] += 1
    for n in absent:
        if n in stripped:
            print(f"FAIL {rel(p)}: STILL PRESENT (code) {n!r}")
            globals()["FAIL"] += 1
        else:
            print(f"PASS {rel(p)}: absent-in-code {n[:64]!r}")
            globals()["PASS"] += 1


BLACKOUT_TOKENS = [
    "blackout", "Blackout", "BLACKOUT", "ctlarm",
    "blackoutOn", "blackoutArmed", "blackout_toggle",
]

# ---------------------------------------------------------------- (1) gone
check(
    MANIFEST,
    ["FOREGROUND_SERVICE_MEDIA_PLAYBACK"],
    absent=["FOREGROUND_SERVICE_SPECIAL_USE", ".blackout.BlackoutActivity",
            ".blackout.BlackoutService", "PROPERTY_SPECIAL_USE_FGS_SUBTYPE"],
)
check(APP / "model" / "SignalType.kt", ["mute_toggle,"],
      absent=["blackout_toggle"])
check(APP / "handler" / "SignalHandler.kt", ["SignalType.mute_toggle ->"],
      absent=["SignalType.blackout_toggle", "BlackoutController"])
check(APP / "model" / "DeviceInfo.kt", ["val phoneMuted: Boolean? = null,"],
      absent=["val blackoutOn: Boolean? = null"])
check(APP / "storage" / "SettingsStore.kt", ["val PHONE_MUTED_SAVED_NOTIF"],
      absent=["BLACKOUT_ARMED", "setBlackoutArmed", "val blackoutArmed"])
check(APP / "receiver" / "BootReceiver.kt", ["HeartbeatScheduler.scheduleNext"],
      absent=["BlackoutService.ensureStarted", "blackoutArmed"])
check(APP / "SignalApp.kt", ["PhoneMuteController.ensure"],
      absent=["BlackoutController.ensure"])
check(APP / "firebase" / "FirestoreRepository.kt", ["setDevicePhoneMuted"],
      absent=["setDeviceBlackoutOn", "readDeviceBlackoutOn",
              'blackoutOn = doc.getBoolean("blackoutOn")'])
for gone in [
    APP / "blackout" / "BlackoutController.kt",
    APP / "blackout" / "BlackoutService.kt",
    APP / "blackout" / "BlackoutActivity.kt",
]:
    if gone.exists():
        print(f"FAIL {rel(gone)}: still exists")
        globals()["FAIL"] += 1
    else:
        print(f"PASS {rel(gone)}: deleted")
        globals()["PASS"] += 1

# The kid a11y config is back to the v1.23.31 recorder minimum.
check(KID_XML, ["typeViewClicked|typeAnnouncement|typeWindowContentChanged"],
      absent=["flagRequestMotionEvents", "v1.23.63"])

# --------------------------------------------------- (2) normal-by-default
check(APP / "realtime" / "RealtimeService.kt", [
    "val controlDisplayDim = MutableStateFlow(false)",
    "fun brightenControlDisplay(): Boolean {",
    "fun dimControlDisplay(): Boolean {",
    "controlDisplayDim.value = false",
    "controlDisplayDim.value = true",
    "controlDisplayBright = true",
    'PowerManager.SCREEN_BRIGHT_WAKE_LOCK or\n                        PowerManager.ACQUIRE_CAUSES_WAKEUP',
    "control display lit (normal brightness)",
    # the previous near-black session default is GONE from the start path
], absent=[
    "controlLineSink", "screenOffTripwire", "sessionCurtain",
    "notifyControlLine", "BlackoutController",
])
check(APP / "camera" / "DimWakeActivity.kt", [
    "RealtimeService.controlDisplayDim",
    "BRIGHTNESS_OVERRIDE_NONE",
    "applyControlBrightness",
], absent=[])
check(APP / "screenshot" / "ScreenshotService.kt", [
    'if (action == "dim") {',
    "?.dimControlDisplay() == true",
], absent=[
    'if (action == "arm") {', "BlackoutController",
])
check(APP / "realtime" / "ControlProtocol.kt", [
    'val KEYS = setOf("home", "back", "recents", "lock", "notifs", "bright", "dim")',
], absent=["ARM_PREFIX", "isArmLine"])
check(APP / "realtime" / "RealtimeClient.kt", ["fun onUnlockTotal(count: Int) {}"],
      absent=["onControlArmed", "isArmLine"])
check(APP / "ui" / "control" / "ScreenControlViewModel.kt", [
    "val displayDimmed: Boolean = false",
    "fun dimScreenNow()",
    "fun lightScreenNow()",
    'ControlProtocol.keyJson(nextSeq(), "dim")',
], absent=["releaseBlackout", "armBlackoutNow", "blackoutArmed"])
check(APP / "ui" / "control" / "ScreenControlScreen.kt", [
    '"🌑 DIM (stealth)"',
    '"☀ LIGHT (un-dim)"',
    "vm.dimScreenNow()",
    "vm.lightScreenNow()",
], absent=["ARM BLACKOUT", "BLACKOUT ARMED", "releaseBlackout"])
check(APP / "ui" / "sender" / "SenderUiModels.kt", ["val isSendingMute: Boolean = false,"],
      absent=["isSendingBlackout"])
check(APP / "ui" / "sender" / "SenderViewModel.kt", ["observeMuteResult"],
      absent=["toggleBlackoutPhone", "observeBlackoutResult"])
check(APP / "ui" / "sender" / "SenderScreen.kt", ["TAKE STEALTH SNAPSHOT"],
      absent=["BLACKOUT THIS PHONE", "toggleBlackoutPhone", "blackoutOn"])

# --------------------------------------------------- (3) the capture fix
check(APP / "util" / "BridgeTelemetry.kt", [
    "fun stalledRecently(windowMs: Long): Boolean",
], absent=[])
check(APP / "firebase" / "SignalBridgeClient.kt", [
    "force: Boolean = false,",
    "if (!force && now - lastPendingPollAt.get() < PENDING_POLL_MIN_GAP_MS)",
], absent=[])
check(APP / "firebase" / "SignalsListener.kt", [
    "private const val DEGRADED_POLL_CADENCE_MS = 15_000L",
    "private const val DEGRADED_WINDOW_MS = 20 * 60_000L",
    "private suspend fun runDegradedWatch(app: SignalApp)",
    "SignalBridgeClient.fetchPending(app, deviceId, force = true)",
    "scope.launch { runDegradedWatch(app) }",
], absent=[])
check(APP / "screenshot" / "ScreenshotService.kt", [
    "private const val STALL_FAST_LANE_WINDOW_MS = 20 * 60_000L",
    "BridgeTelemetry.stalledRecently(",
    "degraded FAST upload lane (6 s probe + bridge)",
    "updateSignalScreenshotBounded(signalId, base64, 6_000L)",
], absent=[])
check(APP / "ui" / "sender" / "SenderViewModel.kt", [
    "from v1.23.64 they arrive FAST on this lane",
], absent=[])

# ---------------------------------------------------------------- version
check(GRADLE, ["versionCode = 182", 'versionName = "1.23.64"'])

# ------------------------------------------------------------------ tests
check(TESTS / "realtime" / "ControlProtocolTest.kt", [
    "fun dimKeyIsLegalAndPinned()",
    'assertTrue("dim must be in KEYS", "dim" in ControlProtocol.KEYS)',
    'assertFalse("arm must NOT be a key", "arm" in ControlProtocol.KEYS)',
], absent=["armKeyIsLegalAndPinned", "armLineIsExactAndBare", "isArmLine"])
check(TESTS / "util" / "BridgeTelemetryTest.kt", [
    "fun stalledRecentlyWindowIsHonored()",
    "fun snapshotCarriesTheStallAndParseRoundTrips()",
    "fun parseRejectsBadShapesAndClampsNothing()",
], absent=[])

print()
if FAIL:
    print(f"FAILED: {FAIL} check(s) failed ({PASS} passed)")
    sys.exit(1)
print(f"ALL PASS: {PASS} checks")
