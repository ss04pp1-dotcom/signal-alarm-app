#!/usr/bin/env python3
"""verify_v1_23_31.py — structural verification of the v1.23.31 OWNER'S
FOUR release.

The owner's exact serial list (this release answers it point by point):
  1. NO auto-permission: the v1.23.30 bot is REMOVED again (files deleted,
     wiring unwired, kid a11y config back to the recorder-minimum event
     set). Every permission stays a hand grant; emui_autostart keeps
     manualAdvance (no halt on Huawei).
  2. Wake/reachability KEPT from v1.23.30: ConnectivitySweeper + the
     LocationService instant seed + honest reason-mapped failures.
  3. Admin features fixed: the keyguard split (biometrics vs the rest)
     + keyguard_biometrics_refused owner text stay live.
  4. AUTO-UNLOCK in Phone Control: the big button replays the target's
     newest PROVEN trail itself (pull fallback), then the new "bright"
     key brings the screen back from near-black to normal brightness
     (DimWake overlay dropped + dim wake lock swapped for a bright one);
     a Light (un-dim) quick key exposes the brightness half by hand.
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
check("versionCode = 147", "versionCode = 147" in g)
check('versionName = "1.23.31"', 'versionName = "1.23.31"' in g)
check("changelog comment mentions the release",
      "v1.23.31 OWNER'S FOUR" in g)
check("no stale 146 / 1.23.30 version pins",
      "versionCode = 146" not in g and 'versionName = "1.23.30"' not in g)

print("== 2. THE BOT IS GONE (owner point 1) ==")
import os
check("AutoGrantPolicy.kt deleted", not os.path.exists(f"{APP}/permission/AutoGrantPolicy.kt"))
check("AutoGrantBot.kt deleted", not os.path.exists(f"{APP}/permission/AutoGrantBot.kt"))
check("AutoGrantPolicyTest.kt deleted", not os.path.exists(f"{TST}/permission/AutoGrantPolicyTest.kt"))
svc = read(f"{APP}/screenshot/ScreenshotService.kt")
check("service wiring removed (no AutoGrant refs)",
      "AutoGrant" not in svc)
chain = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("chain wiring removed (no AutoGrant imports/calls)",
      "AutoGrantBot" not in chain and "AutoGrantPolicy" not in chain)
kid = read("app/src/kid/res/xml/screenshot_service_config.xml")
check("kid event set back to recorder minimum (no state-changed)",
      'android:accessibilityEventTypes="typeViewClicked|typeAnnouncement|typeWindowContentChanged"' in kid and
      "android:accessibilityEventTypes" in kid and
      "typeWindowStateChanged\" " not in kid and
      re.search(r'android:accessibilityEventTypes="[^"]*StateChanged', kid) is None)
check("emui_autostart keeps manualAdvance (no Huawei halt)",
      re.search(r'key = "emui_autostart",.*?manualAdvance = true', chain, re.S) is not None)
check("chain header documents the owner's removal decision",
      "BOT-FREE BY OWNER DECREE" in chain)

print("== 3. reachability keepers (owner point 2) ==")
cs = read(f"{APP}/firebase/ConnectivitySweeper.kt")
check("ConnectivitySweeper exists + kid-only + throttled",
      "SWEEP_MIN_INTERVAL_MS = 90_000L" in cs and "if (!AppMode.KID) return" in cs)
sap = read(f"{APP}/SignalApp.kt")
check("SignalApp imports + registers the sweeper",
      "import com.signal.receiver.firebase.ConnectivitySweeper" in sap and
      "ConnectivitySweeper.ensureStarted(this)" in sap)
loc = read(f"{APP}/location/LocationService.kt")
check("location seed present (2h cap, bounded)",
      "seedFromLastLocation()" in loc and "SEED_MAX_AGE_MS = 2 * 60 * 60_000L" in loc)
sv = read(f"{APP}/ui/sender/SenderViewModel.kt")
check("reason-mapped location failures",
      'failReason == "location_permission_missing"' in sv)

print("== 4. admin keepers (owner point 3) ==")
ap = read(f"{APP}/admin/AdminPowers.kt")
check("keyguard split + two DPM calls",
      "fun splitKeyguardCfg" in ap and
      ap.count("dm.setKeyguardDisabledFeatures(component, flags)") == 2)
check("biometric refusal reason",
      '"keyguard_biometrics_refused"' in ap)
pv = read(f"{APP}/ui/power/PowerViewModel.kt")
check("owner text maps keyguard_biometrics_refused",
      'r == "keyguard_biometrics_refused"' in pv)

print("== 5. AUTO-UNLOCK (owner point 4) ==")
cp = read(f"{APP}/realtime/ControlProtocol.kt")
# v1.23.33 (audit L-84): the first conjunct was a TAUTOLOGY — a constant
# .replace() of itself always compared '' == '' and always passed; the
# regex below was the only real check. The masquerade is gone.
check('KEYS carries "bright"',
      re.search(r'val KEYS = setOf\([^)]*"bright"', cp) is not None)
rt = read(f"{APP}/realtime/RealtimeService.kt")
check("brightenControlDisplay swaps the dim layers",
      "fun brightenControlDisplay()" in rt and
      "SCREEN_BRIGHT_WAKE_LOCK" in rt and "RtControlBright" in rt)
check("brighten is gated on a live CONTROL session",
      "if (runningKind != KIND_CONTROL) return false" in rt)
check("runKey handles bright (kid side)",
      'action == "bright"' in svc and "brightenControlDisplay" in svc and
      '"no_control_session"' in svc)
vm = read(f"{APP}/ui/control/ScreenControlViewModel.kt")
check("autoUnlock() exists with the pull fallback",
      "fun autoUnlock()" in vm and
      "pulling from that phone" in vm)
check("shared replayTrail + brightenAfterUnlock",
      "private suspend fun replayTrail(" in vm and
      "private suspend fun brightenAfterUnlock(" in vm)
check("pullAndUnlock uses the shared helpers too",
      vm.find("replayTrail(c, best)") < vm.find("fun autoUnlock") and
      vm.count("brightenAfterUnlock(c)") == 2)
check("brighten sends the bright key",
      'ControlProtocol.keyJson(bs, "bright")' in vm)
sc = read(f"{APP}/ui/control/ScreenControlScreen.kt")
check("AUTO-UNLOCK button wired",
      "vm.autoUnlock()" in sc and "AUTO-UNLOCK" in sc)
check("Light (un-dim) quick key wired",
      'vm.sendKey("bright")' in sc and "un-dim" in sc)
check("how-it-works documents AUTO-UNLOCK",
      "v1.23.31 AUTO-UNLOCK" in sc)
ct = read(f"{TST}/realtime/ControlProtocolTest.kt")
check("bright key pinned in tests",
      "brightKeyIsLegalAndPinned" in ct and '"bright" in ControlProtocol.KEYS' in ct)

print("== 6. flavor discipline + no collateral change ==")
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
    "app/src/kid/res/xml/screenshot_service_config.xml",
    f"{APP}/SignalApp.kt",
    f"{APP}/admin/AdminPowers.kt",
    f"{APP}/firebase/ConnectivitySweeper.kt",
    f"{APP}/location/LocationService.kt",
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/ui/kid/NativePermissionChain.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{APP}/ui/sender/SenderViewModel.kt",
    f"{APP}/ui/control/ScreenControlScreen.kt",
    f"{APP}/ui/control/ScreenControlViewModel.kt",
    f"{APP}/realtime/ControlProtocol.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{TST}/realtime/ControlProtocolTest.kt",
    "scripts/verify_v1_23_31.py",
    "scripts/watch_ci_v1_23_30.py",
    "scripts/verify_v1_23_30.py",
    # deletions (the bot removal)
    f"{APP}/permission/AutoGrantBot.kt",
    f"{APP}/permission/AutoGrantPolicy.kt",
    f"{TST}/permission/AutoGrantPolicyTest.kt",
}
check("no unexpected files touched", changed.issubset(allowed))
if not changed.issubset(allowed):
    print("    UNEXPECTED:", sorted(changed - allowed))

print("== 7. balance delta vs HEAD (comments/strings stripped) ==")
def _stripped(src):
    s = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    s = re.sub(r"//[^\n]*", "", s)
    s = re.sub(r'"(?:[^"\\]|\\.)*"', "", s)
    return s

def _imbalances(path):
    src = _stripped(read(path))
    head = subprocess.run(
        ["git", "show", f"HEAD:{path}"],
        capture_output=True, text=True,
    ).stdout
    head_im = None
    if head:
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
    f"{APP}/screenshot/ScreenshotService.kt",
    f"{APP}/ui/kid/NativePermissionChain.kt",
    f"{APP}/realtime/ControlProtocol.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/ui/control/ScreenControlScreen.kt",
    f"{APP}/ui/control/ScreenControlViewModel.kt",
    f"{APP}/ui/sender/SenderViewModel.kt",
    f"{APP}/admin/AdminPowers.kt",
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
        check(f"imbalance unchanged from HEAD: {name} {now} vs {head}", now == head)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s)")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS")
