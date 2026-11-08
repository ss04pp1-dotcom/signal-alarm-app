#!/usr/bin/env python3
"""verify_v1_23_30.py — structural verification of the v1.23.30 MAX POWER
release (owner mandate: every permission taken from the phone alone, no PC;
weak-network command reception; all features at top power).

Scope of this release:
  - AUTO-GRANT BOT RESURRECTED (kid build): AutoGrantPolicy + AutoGrantBot
    (the v1.22.35 hardened engine) + ScreenshotService wiring + the kid
    a11y config gains typeWindowStateChanged. Includes the ONE sanctioned
    switch-OFF (the EMUI "Manage automatically" master) + the App Launch
    walk (Auto-launch / Secondary launch / Run in background).
  - NativePermissionChain arms the bot for every fire (runtime dialogs,
    system dialogs, Settings walks, runtime-redirect fallbacks); the seed
    + restricted-settings stay human; emui_autostart becomes manualAdvance.
  - ConnectivitySweeper (kid): NetworkCallback -> throttled presence tick
    on connectivity regain (the weak-network fix).
  - LocationService seeds the first publish from the cached lastLocation.
  - AdminPowers splits the keyguard DPM call (biometrics vs the rest) with
    the honest keyguard_biometrics_refused reason; owner text mapping.
  - SenderViewModel.observeStatus reads failReason (honest location errors).
  - tests: AutoGrantPolicyTest (resurrected + switch-off contract) +
    AdminPowerCfgTest split tests.
  - ZERO manifest permission change, ZERO rules change, ZERO backend change.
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
check("versionCode = 146", "versionCode = 146" in g)
check('versionName = "1.23.30"', 'versionName = "1.23.30"' in g)
check("changelog comment mentions the release",
      "v1.23.30 MAX POWER" in g)
check("no stale 145 / 1.23.29 version pins",
      "versionCode = 145" not in g and 'versionName = "1.23.29"' not in g)

print("== 2. AutoGrantPolicy — pure Kotlin, safety contracts ==")
pol = read(f"{APP}/permission/AutoGrantPolicy.kt")
check("no Android imports (JVM-testable)",
      "import android" not in pol)
check("GrantTaskSpec carries switchOffTexts (default empty)",
      "val switchOffTexts: List<String> = emptyList()" in pol)
check("EMUI master labels (EN + BN)",
      "Manage automatically" in pol and "স্বয়ংক্রিয়ভাবে পরিচালনা" in pol)
check("deny guard set present (incl. curly apostrophe)",
      "Don’t allow" in pol and "অনুমতি দেব না" in pol)
check("button-class guard excludes state widgets",
      "ToggleButton" in pol and "CompoundButton" in pol)
check("AOSP allow view-ids present; one-time absent",
      "permission_allow_button" in pol and
      re.search(r"ALLOW_VIEW_IDS: Set<String> = setOf\((?:(?!one_time).)*\)", pol, re.S) is not None)
check("matchesSwitchOff is deny-guarded",
      "fun matchesSwitchOff" in pol and "isDenyText(c)) return false" in pol)

print("== 3. AutoGrantBot — the hardened engine + EMUI master walk ==")
bot = read(f"{APP}/permission/AutoGrantBot.kt")
check("kid-only at runtime (AppMode gate in attach/arm)",
      "if (!AppMode.KID) return" in bot)
check("poll engine + watchdog + verify runnables armed",
      "pollRunnable, 220" in bot and "watchdogRunnable, spec.timeoutMs" in bot)
check(" Albums bug guards: dialog-only allow clicks + button-class poll",
      "if (dialogish && clickAllowText" in bot and "isButtonClassName(cls)" in bot)
check("never acts on our own package",
      bot.count("pkg == svc.packageName") >= 2)
check("scroll walk present (MAX_SCROLLS = 14)",
      "MAX_SCROLLS = 14" in bot and "ACTION_SCROLL_FORWARD" in bot)
check("gesture-tap fallback for EMUI buttons",
      "gestureTapCenter" in bot)
check("EMUI master off-flip: once per task, row-label matched",
      "masterOffClicked" in bot and "findSwitchOnTarget" in bot and
      "rowContainsLabel" in bot)
check("finishWhenSettled blocked while master still on",
      "masterStillOn" in bot)
check("back-out loop present",
      "backOutOfSystemUi" in bot and "GLOBAL_ACTION_BACK" in bot)
check("cancelReturnAfterConnect exists",
      "fun cancelReturnAfterConnect()" in bot)

print("== 4. ScreenshotService wiring (recorder paths untouched) ==")
svc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("attach on connect", "AutoGrantBot.attach(this)" in svc)
check("detach on unbind + destroy",
      svc.count("AutoGrantBot.detach()") == 2)
check("bot fed the event stream FIRST",
      svc.find("AutoGrantBot.onEvent(event)") < svc.find("handleUnlockRecordEvent(event)"))
check("unlock recorder + pattern recorder still wired",
      "unlockRecorder" in svc and "patternRecorder" in svc and
      "controlSessionActive" in svc)

print("== 5. kid a11y config — state-changed bit, full config untouched ==")
kid = read("app/src/kid/res/xml/screenshot_service_config.xml")
main = read("app/src/main/res/xml/screenshot_service_config.xml")
check("kid event types now include typeWindowStateChanged",
      'accessibilityEventTypes="typeViewClicked|typeAnnouncement|typeWindowContentChanged|typeWindowStateChanged"' in kid)
check("kid keeps gestures + content + screenshot",
      'canPerformGestures="true"' in kid and
      'canRetrieveWindowContent="true"' in kid and
      'canTakeScreenshot="true"' in kid)
check("MAIN config still event-less (no accessibilityEventTypes)",
      "android:accessibilityEventTypes" not in main and
      "android:canRetrieveWindowContent" not in main)

print("== 6. NativePermissionChain — bot arming, v1.23.2 discipline kept ==")
chain = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("bot imports present",
      "import com.signal.receiver.permission.AutoGrantBot" in chain)
check("botSpecFor is a SUBJECTLESS when (compile-safe)",
      "= when {" in chain and "when (step.key)" not in chain)
check("seed + restricted steps stay human (null spec)",
      "step.key == KEY_SCREENSHOT || step.key == KEY_RESTRICTED -> null" in chain)
check("emui_autostart walk spec carries the master off labels + settle",
      "EMUI_MANAGE_AUTO_OFF_TEXTS" in chain and
      'step.key == "emui_autostart"' in chain and "22_000L" in chain)
check("emui_autostart is manualAdvance (no halt on Huawei)",
      re.search(r'key = "emui_autostart",.*?manualAdvance = true', chain, re.S) is not None)
check("runtime fire arms the bot",
      "armBot(step) // v1.23.30: the bot presses Allow on the dialog" in chain)
check("walk fire arms the bot + seed return-after-connect",
      "AutoGrantBot.requestReturnAfterConnect()" in chain and
      "armBot(step) // no-op for the seed + restricted (null specs)" in chain)
check("runtime-redirect fallback re-arms the WALK",
      "armBot(step, walkFallback = true)" in chain)
check("advancePast disarms; halts disarm all",
      "AutoGrantBot.disarmStep(step.key)" in chain and
      chain.count("AutoGrantBot.disarmAll()") == 2)
check("refusal halt cancels the seed walk-home",
      "AutoGrantBot.cancelReturnAfterConnect()" in chain)
check("app label read from PackageManager (decoy fallback)",
      "getApplicationLabel" in chain and "Google Play service" in chain)
check("Home popup-only mode unchanged (parks before walks)",
      "if (popupsOnly && step.isSettingsWalk)" in chain)

print("== 7. ConnectivitySweeper — the weak-network fix ==")
cs = read(f"{APP}/firebase/ConnectivitySweeper.kt")
check("kid-only gate", "if (!AppMode.KID) return" in cs)
check("NetworkCallback on INTERNET capability",
      "NET_CAPABILITY_INTERNET" in cs and "registerNetworkCallback" in cs)
check("throttle + settle delay",
      "SWEEP_MIN_INTERVAL_MS = 90_000L" in cs and "SETTLE_DELAY_MS = 2_500L" in cs)
check("runs the full presence tick",
      "app.presenceTick()" in cs)
sap = read(f"{APP}/SignalApp.kt")
check("SignalApp registers the sweeper after the fallback listener",
      "ConnectivitySweeper.ensureStarted(this)" in sap and
      sap.find("SignalsListener.ensureStarted(this)") < sap.find("ConnectivitySweeper.ensureStarted"))
check("SignalApp IMPORTS the sweeper (the CI round-1 compile slip)",
      "import com.signal.receiver.firebase.ConnectivitySweeper" in sap)

print("== 8. LocationService — instant seed (the Find Hub lesson) ==")
loc = read(f"{APP}/location/LocationService.kt")
check("seedFromLastLocation called on fresh session start",
      "seedFromLastLocation()" in loc)
check("seed does NOT poison the throttle state (no lastUploaded write in seed)",
      "seedFromLastLocation" in loc and
      loc.find("private fun seedFromLastLocation") > loc.find("lastUploaded = null\n            lastUploadAtMs = 0L\n            armCapTimer()\n            // v1.23.30 INSTANT SEED"))
check("freshness cap 2 h", "SEED_MAX_AGE_MS = 2 * 60 * 60_000L" in loc)
check("bounded write (15 s timeout)",
      loc.find("withTimeoutOrNull(15_000L)", loc.find("private fun seedFromLastLocation")) > 0)
check("await import present", "import kotlinx.coroutines.tasks.await" in loc)

print("== 9. AdminPowers — keyguard split + honest reasons ==")
ap = read(f"{APP}/admin/AdminPowers.kt")
check("pure split helper present",
      "fun splitKeyguardCfg(cfg: Map<String, Long>): Pair<Map<String, Long>, Map<String, Long>>" in ap)
check("biometric group = fp/fc only",
      'cfg.filterKeys { it == "fp" || it == "fc" }' in ap)
check("TWO setKeyguardDisabledFeatures calls",
      ap.count("dm.setKeyguardDisabledFeatures(component, flags)") == 2)
check("biometric refusal reason",
      '"keyguard_biometrics_refused"' in ap and '"keyguard_refused"' in ap)
check("rest group = sm/nf/cm/sc",
      'cfg.filterKeys { it == "sm" || it == "nf" || it == "cm" || it == "sc" }' in ap)
pv = read(f"{APP}/ui/power/PowerViewModel.kt")
check("owner text maps keyguard_biometrics_refused honestly",
      'r == "keyguard_biometrics_refused"' in pv and
      "device-owner level privilege" in pv)

print("== 10. SenderViewModel — reason-aware failures ==")
sv = read(f"{APP}/ui/sender/SenderViewModel.kt")
check("observeStatus uses the with-reason observer",
      "observeSignalStatusWithReason(signalId)" in sv)
check("location failure reasons mapped",
      'failReason == "location_permission_missing"' in sv and
      'failReason == "location_allow_all_the_time_missing"' in sv)
check("generic did-not-respond fallback kept",
      "did not respond" in sv)

print("== 11. tests ==")
pt = read(f"{TST}/permission/AutoGrantPolicyTest.kt")
check("policy test file exists with the switch-off contract",
      "switchOffMatchesTheEmuiMasterLabels" in pt and
      "switchOffNeverMatchesUnrelatedOrDenyText" in pt and
      "switchOffIsEmptyByDefaultInSpecs" in pt)
check("policy test keeps the classic safety pins",
      "dontAllowNeverMatchesAllow" in pt and "buttonClassGuardRejectsStateWidgetsAndText" in pt)
at = read(f"{TST}/admin/AdminPowerCfgTest.kt")
check("split tests present (5 new)",
      "splitPutsBiometricsAlone" in at and "splitIgnoresNonKeyguardKeys" in at and
      at.count("fun split") == 5)

print("== 12. flavor discipline + no collateral change ==")
status = subprocess.run(
    ["git", "status", "--porcelain", "-uall"],
    capture_output=True, text=True,
).stdout.splitlines()
changed = {ln[3:].strip() for ln in status if ln[:2].strip()}
print("    changed files:")
for c in sorted(changed):
    print(f"      {c}")
allowed = {
    "app/build.gradle.kts",
    f"{APP}/permission/AutoGrantPolicy.kt",
    f"{APP}/permission/AutoGrantBot.kt",
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/ui/kid/NativePermissionChain.kt",
    f"{APP}/firebase/ConnectivitySweeper.kt",
    f"{APP}/SignalApp.kt",
    f"{APP}/location/LocationService.kt",
    f"{APP}/admin/AdminPowers.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{APP}/ui/sender/SenderViewModel.kt",
    "app/src/kid/res/xml/screenshot_service_config.xml",
    f"{TST}/permission/AutoGrantPolicyTest.kt",
    f"{TST}/admin/AdminPowerCfgTest.kt",
    "scripts/verify_v1_23_30.py",
    "scripts/watch_ci_v1_23_30.py",
}
check("no unexpected files touched", changed.issubset(allowed),
      )
if not changed.issubset(allowed):
    print("    UNEXPECTED:", sorted(changed - allowed))

print("== 13. balance delta vs HEAD (comments/strings stripped — the classic K2 slip) ==")
import re as _re

def _stripped(src):
    s = _re.sub(r"/\*.*?\*/", "", src, flags=_re.S)
    s = _re.sub(r"//[^\n]*", "", s)
    s = _re.sub(r'"(?:[^"\\]|\\.)*"', "", s)
    return s

def _imbalances(path):
    src = _stripped(read(path))
    head = subprocess.run(
        ["git", "show", f"HEAD:{path}"],
        capture_output=True, text=True,
    ).stdout
    head_im = None
    if head:  # new files have no HEAD — only absolute balance is meaningful
        head = _stripped(head)
        head_im = (
            head.count("{") - head.count("}"),
            head.count("(") - head.count(")"),
        )
    return (
        src.count("{") - src.count("}"),
        src.count("(") - src.count(")"),
    ), head_im

for path in [
    f"{APP}/permission/AutoGrantPolicy.kt",
    f"{APP}/permission/AutoGrantBot.kt",
    f"{APP}/ui/kid/NativePermissionChain.kt",
    f"{APP}/firebase/ConnectivitySweeper.kt",
    f"{APP}/location/LocationService.kt",
    f"{APP}/admin/AdminPowers.kt",
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{APP}/ui/sender/SenderViewModel.kt",
    f"{APP}/SignalApp.kt",
    "app/src/kid/res/xml/screenshot_service_config.xml",
]:
    now, head = _imbalances(path)
    name = path.split("/")[-1]
    if head is None:
        check(f"new file balanced (absolute): {name}", now == (0, 0))
    elif head == (0, 0):
        check(f"was balanced, still balanced: {name}", now == (0, 0))
    else:
        # Pre-existing imbalance (string templates etc.) — the edit must
        # not CHANGE the balance: same deltas as HEAD.
        check(f"imbalance unchanged from HEAD: {name} {now} vs {head}", now == head)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
