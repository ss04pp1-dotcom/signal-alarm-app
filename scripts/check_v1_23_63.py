#!/usr/bin/env python3
"""v1.23.63 BLACKOUT — local structural checks (pre-push).

Verifies the train's load-bearing structure without a device: the new
signal type + handler branch, the controller/service/activity trio and
their manifest + config wiring, the settings/repo/DeviceInfo plumbing,
the session interplay in RealtimeService, the protocol additions, the
owner UI on both screens, the version bump, and the honest-refusal
paths. Run from the repo root:  python3 scripts/check_v1_23_63.py
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"
KID_XML = ROOT / "app" / "src" / "kid" / "res" / "xml" / "screenshot_service_config.xml"
FULL_XML = ROOT / "app" / "src" / "main" / "res" / "xml" / "screenshot_service_config.xml"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
GRADLE = ROOT / "app" / "build.gradle.kts"
TESTS = ROOT / "app" / "src" / "test" / "java" / "com" / "signal" / "receiver"

checks = [
    # ---- the wire + the handler ------------------------------------
    ("model/SignalType.kt", [
        "blackout_toggle",
        "owner tule na dewa porjonto",
    ]),
    ("handler/SignalHandler.kt", [
        "SignalType.blackout_toggle ->",
        "overlay_permission_missing",
        "BlackoutController.apply",
        "blackout_toggle_failed",
    ]),
    # ---- the controller trio ----------------------------------------
    ("blackout/BlackoutController.kt", [
        "object BlackoutController",
        "enum class Mode { NONE, STEALTH, ARMED }",
        "TYPE_APPLICATION_OVERLAY",
        "FLAG_NOT_TOUCHABLE",
        "setExcludeFromScreenCapture(true)",
        "setOnTouchListener { _, _ -> true }",
        "fun apply(app: SignalApp, on: Boolean, lockNow: Boolean)",
        "suspend fun ensure(app: SignalApp, deviceId: String)",
        "fun sessionCurtain(app: SignalApp, active: Boolean)",
        "fun curtainKey(app: SignalApp): String?",
        "fun onHolderTouch(app: SignalApp)",
        "fun noteInjectedGesture()",
        "fun looksInjected(event: MotionEvent)",
        "FLAG_IS_ACCESSIBILITY_EVENT",
        "dpm.lockNow()",
        "BlackoutService.ensureStarted",
        "BlackoutActivity.ensureUp",
        "val modeFlow = MutableStateFlow(Mode.NONE)",
    ]),
    ("blackout/BlackoutService.kt", [
        "FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
        "class BlackoutService : Service()",
        "START_STICKY",
    ]),
    ("blackout/BlackoutActivity.kt", [
        "setShowWhenLocked(true)",
        "setExcludeFromScreenCapture(true)",
        "modeFlow.first { it != BlackoutController.Mode.ARMED }",
        "FLAG_ACTIVITY_NEW_TASK",
    ]),
    # ---- persistence + slow path ------------------------------------
    ("storage/SettingsStore.kt", [
        "val BLACKOUT_ARMED = booleanPreferencesKey(\"blackout_armed\")",
        "blackoutArmed = p[Keys.BLACKOUT_ARMED] ?: false",
        "suspend fun setBlackoutArmed(armed: Boolean)",
        "val blackoutArmed: Boolean = false",
    ]),
    ("firebase/FirestoreRepository.kt", [
        "suspend fun setDeviceBlackoutOn(deviceId: String, on: Boolean)",
        "suspend fun readDeviceBlackoutOn(deviceId: String): Boolean?",
        "blackoutOn = doc.getBoolean(\"blackoutOn\")",
    ]),
    ("model/DeviceInfo.kt", [
        "val blackoutOn: Boolean? = null",
    ]),
    # ---- the tick + the boot re-arm ---------------------------------
    ("SignalApp.kt", [
        "BlackoutController.ensure(",
        "blackout ensure deferred",
    ]),
    ("receiver/BootReceiver.kt", [
        "BlackoutService.ensureStarted(context)",
        "blackout boot re-arm deferred",
        "blackoutArmed",
    ]),
    # ---- the accessibility service ----------------------------------
    ("screenshot/ScreenshotService.kt", [
        "override fun onMotionEvent(event: MotionEvent?)",
        "ACTION_POINTER_DOWN",
        "looksInjected(e)",
        "BlackoutController.onHolderTouch(",
        "noteInjectedGesture()",
        "\"curtain\"",
        "blackout_armed",
    ]),
    # ---- the session interplay --------------------------------------
    ("realtime/RealtimeService.kt", [
        "sessionCurtain(SignalApp.get(this@RealtimeService), true)",
        "sessionCurtain(SignalApp.get(this@RealtimeService), false)",
        "fun notifyCurtainArmed()",
        "curtainVisualOff(SignalApp.get(this))",
    ]),
    ("realtime/ControlProtocol.kt", [
        "\"curtain\"",
        "const val ARM_PREFIX = \"ctlarm\"",
        "fun isArmLine(text: String): Boolean = text == ARM_PREFIX",
    ]),
    ("realtime/RealtimeClient.kt", [
        "fun onControlArmed() {}",
        "ControlProtocol.isArmLine(message)",
    ]),
    # ---- the owner UI ------------------------------------------------
    ("ui/control/ScreenControlViewModel.kt", [
        "val blackoutArmed: Boolean = false",
        "val releasingBlackout: Boolean = false",
        "override fun onControlArmed()",
        "fun releaseBlackout()",
        "blackoutArmed = false,",
    ]),
    ("ui/control/ScreenControlScreen.kt", [
        "BLACKOUT ARMED",
        "vm.releaseBlackout()",
        "vm.sendKey(\"curtain\")",
    ]),
    ("ui/sender/SenderViewModel.kt", [
        "fun toggleBlackoutPhone(deviceId: String, on: Boolean)",
        "private fun observeBlackoutResult",
        "SignalType.blackout_toggle",
        "setDeviceBlackoutOn(deviceId, on)",
    ]),
    ("ui/sender/SenderScreen.kt", [
        "viewModel.toggleBlackoutPhone(",
        "BLACKOUT THIS PHONE",
        "RELEASE BLACKOUT (phone usable again)",
        "d.blackoutOn == true",
    ]),
    ("ui/sender/SenderUiModels.kt", [
        "val isSendingBlackout: Boolean = false",
    ]),
]

extra = [
    ("manifest special-use service", MANIFEST.read_text(), [
        "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
        "blackout.BlackoutActivity",
        "blackout.BlackoutService",
        "android:foregroundServiceType=\"specialUse\"",
        "PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
    ]),
    ("kid a11y config motion events", KID_XML.read_text(), [
        "android:accessibilityFlags=\"flagRequestMotionEvents\"",
    ]),
    ("full a11y config stays minimal (no motion events)", FULL_XML.read_text(), [
        "canTakeScreenshot=\"true\"",
    ]),
    ("gradle version", GRADLE.read_text(), [
        "versionCode = 181",
        'versionName = "1.23.63"',
    ]),
    ("control protocol tests", (TESTS / "realtime" / "ControlProtocolTest.kt").read_text(), [
        "curtainKeyIsLegalAndPinned",
        "armLineIsExactAndBare",
        "\"curtain\" in ControlProtocol.KEYS",
    ]),
]

# The full config must NOT request motion events (owner phone observes
# nothing) — a negative check the tuple shape above cannot express.
full_xml_text = FULL_XML.read_text()
if "flagRequestMotionEvents" in full_xml_text:
    print("FAIL: full-flavor config must NOT request motion events")
    sys.exit(1)

failed = 0
for rel, needles in checks:
    path = APP / rel
    if not path.exists():
        print(f"FAIL missing file: {rel}")
        failed += 1
        continue
    text = path.read_text()
    for needle in needles:
        if needle not in text:
            print(f"FAIL {rel}: missing {needle!r}")
            failed += 1

for name, text, needles in extra:
    for needle in needles:
        if needle not in text:
            print(f"FAIL {name}: missing {needle!r}")
            failed += 1

# Brace balance on the three new files (the cheap parse sanity net).
for rel in ["blackout/BlackoutController.kt", "blackout/BlackoutService.kt",
            "blackout/BlackoutActivity.kt"]:
    text = (APP / rel).read_text()
    if text.count("{") != text.count("}"):
        print(f"FAIL {rel}: unbalanced braces ({text.count('{')} vs {text.count('}')})")
        failed += 1

if failed:
    print(f"\n{failed} check(s) FAILED")
    sys.exit(1)
print("v1.23.63 structural checks: ALL PASS")
