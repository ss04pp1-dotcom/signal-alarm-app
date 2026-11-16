#!/usr/bin/env python3
"""v1.23.63 BLACKOUT — local structural checks (pre-push, round 2).

Verifies the train's load-bearing structure without a device: the new
signal type + handler branch, the controller/service/activity trio and
their manifest + config wiring, the settings/repo/DeviceInfo plumbing,
the session interplay in RealtimeService (the companion control-line
sink — round 1's local currentEngine reference was out of scope there),
the protocol additions, the owner UI on both screens, the version bump,
and the honest-refusal paths. Round 2 note: the see-through curtain was
RETIRED — no public capture-exclusion API exists (verified against
AOSP: setExcludeFromScreenCapture is Chromium's Windows/macOS name,
SurfaceControl's SKIP_SCREENSHOT is @hide, MotionEvent's injected flag
postdates this compileSdk) — so the checks pin its ABSENCE too.

Run from the repo root:  python3 scripts/check_v1_23_63.py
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
        "enum class Mode { NONE, ARMED }",
        "TYPE_APPLICATION_OVERLAY",
        "setOnTouchListener { _, _ -> true }",
        "fun apply(app: SignalApp, on: Boolean, lockNow: Boolean)",
        "suspend fun ensure(app: SignalApp, deviceId: String)",
        "fun sessionCurtain(app: SignalApp, active: Boolean)",
        "fun armFromKey(app: SignalApp): Boolean",
        "fun armFromScreenOff(app: SignalApp)",
                "dpm.lockNow()",
        "BlackoutService.ensureStarted",
        "BlackoutService.stopIt",
        "BlackoutActivity.ensureUp",
        "val modeFlow = MutableStateFlow(Mode.NONE)",
        "NO public API to exclude a window from screen",
        "RealtimeService\n                        .notifyControlLine(ARM_LINE)",
    ]),
    ("blackout/BlackoutService.kt", [
        "FOREGROUND_SERVICE_TYPE_SPECIAL_USE",
        "class BlackoutService : Service()",
        "START_STICKY",
        "EXTRA_ARMED",
        "fun stopIt(context: Context)",
    ]),
    ("blackout/BlackoutActivity.kt", [
        "setShowWhenLocked(true)",
        "modeFlow.first { it != BlackoutController.Mode.ARMED }",
        "FLAG_ACTIVITY_NEW_TASK",
        "NO public capture-exclusion API",
    ]),
    # ---- persistence + slow path ------------------------------------
    ("storage/SettingsStore.kt", [
        'val BLACKOUT_ARMED = booleanPreferencesKey("blackout_armed")',
        "blackoutArmed = p[Keys.BLACKOUT_ARMED] ?: false",
        "suspend fun setBlackoutArmed(armed: Boolean)",
        "val blackoutArmed: Boolean = false",
    ]),
    ("firebase/FirestoreRepository.kt", [
        "suspend fun setDeviceBlackoutOn(deviceId: String, on: Boolean)",
        "suspend fun readDeviceBlackoutOn(deviceId: String): Boolean?",
        'blackoutOn = doc.getBoolean("blackoutOn")',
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
        '"arm"',
        "armFromKey(SignalApp.get(this))",
    ]),
    # ---- the session interplay --------------------------------------
    ("realtime/RealtimeService.kt", [
        "fun notifyControlLine(line: String): Boolean",
        "controlLineSink",
        "screenOffTripwire",
        "Intent.ACTION_SCREEN_OFF",
        "armFromScreenOff(",
        "sessionCurtain(SignalApp.get(this@RealtimeService), true)",
        "sessionCurtain(SignalApp.get(this@RealtimeService), false)",
    ]),
    ("realtime/ControlProtocol.kt", [
        'const val ARM_PREFIX = "ctlarm"',
        'fun isArmLine(text: String): Boolean = text == ARM_PREFIX',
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
        "fun armBlackoutNow()",
        "blackoutArmed = false,",
    ]),
    ("ui/control/ScreenControlScreen.kt", [
        "BLACKOUT ARMED",
        "vm.releaseBlackout()",
        "vm.armBlackoutNow()",
        "ARM BLACKOUT",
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
        'android:foregroundServiceType="specialUse"',
        "PROPERTY_SPECIAL_USE_FGS_SUBTYPE",
    ]),
    ("kid a11y config stays minimal", KID_XML.read_text(), [
        'android:accessibilityEventTypes="typeViewClicked|typeAnnouncement|typeWindowContentChanged"',
        "NO config change after all",
    ]),
    ("full a11y config stays minimal (no motion events)", FULL_XML.read_text(), [
        'canTakeScreenshot="true"',
    ]),
    ("gradle version", GRADLE.read_text(), [
        "versionCode = 181",
        'versionName = "1.23.63"',
        "setMotionEventSources consumes",
    ]),
    ("control protocol tests", (TESTS / "realtime" / "ControlProtocolTest.kt").read_text(), [
        "armKeyIsLegalAndPinned",
        "armLineIsExactAndBare",
        '"curtain" in ControlProtocol.KEYS',
    ]),
]

# ---- negative checks (round 2: the retired curtain must stay gone) ----
# Comment-aware: the research outcome is DOCUMENTED in comments (the name
# is quoted there deliberately); only CODE references are banned.
def code_text(text: str) -> str:
    return "\n".join(
        ln for ln in text.splitlines()
        if not ln.lstrip().startswith(("*", "//", "/*", "*/"))
    )

negative = [
    ("kid config must NOT carry the phantom motion flag", KID_XML.read_text(),
     'android:accessibilityFlags="flagRequestMotionEvents"'),
    ("full-flavor config must NOT request motion events", FULL_XML.read_text(),
     "flagRequestMotionEvents"),
    ("the controller must NOT call the nonexistent exclusion API",
     code_text((APP / "blackout" / "BlackoutController.kt").read_text()),
     "setExcludeFromScreenCapture"),
    ("the activity must NOT call the nonexistent exclusion API",
     code_text((APP / "blackout" / "BlackoutActivity.kt").read_text()),
     "setExcludeFromScreenCapture"),
    ("the controller must NOT reference the post-37 injected flag in code",
     code_text((APP / "blackout" / "BlackoutController.kt").read_text()),
     "FLAG_IS_ACCESSIBILITY_EVENT"),
    ("curtain is NOT a control key anymore",
     (APP / "realtime" / "ControlProtocol.kt").read_text(),
     '"bright", "curtain"'),
]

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

for name, text, banned in negative:
    if banned in text:
        print(f"FAIL {name}: found banned {banned!r}")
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
print("v1.23.63 structural checks (round 2): ALL PASS")
