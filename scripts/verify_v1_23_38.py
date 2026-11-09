#!/usr/bin/env python3
"""verify_v1_23_38.py — structural verification of the v1.23.38
FINGERPRINT BLOCK, KEPT release.

The owner's field report (kid CLK-LX2 / EMUI 10): "red
keyguard_biometrics_refused box — eta actually app thik-i bolche…
kintu kaj korsilo block" — the red box was honest (EMUI really refuses
biometric-disable for a plain admin) AND the fingerprint block really
was working. Both facts together named the bug:

  1. the ROM APPLIES the biometric bits and THEN throws
     SecurityException (apply-then-refuse);
  2. setKeyguardDisabledFeatures REPLACES the admin's whole keyguard
     policy (a setter, not an OR), and the v1.23.30 split ran the
     biometric call FIRST — so the rest call landed SECOND and wiped
     the just-applied fingerprint bit, every ~15-min tick.

This release (ported onto the v1.23.37 base — AdminPowers and its
tests were untouched by the v1.23.33-37 trains):
  1. reorders the two calls — REST FIRST (the call EMUI-type ROMs
     accept; it also carries the "biometrics back ON" transition),
     FULL SET (restFlags or bioFlags) LAST so nothing can wipe it;
  2. adds the READ-BACK VERDICT: when the biometric call throws, the
     phone's stored state (getKeyguardDisabledFeatures) decides —
     bits present = applied-then-refused = counted as ON (green),
     bits genuinely missing = the honest keyguard_biometrics_refused;
  3. updates the owner text (a red box now means the phone ITSELF
     confirmed the switch did not stick);
  4. pure verdict helper + 4 JVM tests; version 1.23.38 / code 156.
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
check("versionCode = 156", "versionCode = 156" in g)
check('versionName = "1.23.38"', 'versionName = "1.23.38"' in g)
check("changelog comment mentions the release",
      "v1.23.38 FINGERPRINT BLOCK, KEPT" in g)
check("no stale 155 / 1.23.37 version pins",
      "versionCode = 155" not in g and 'versionName = "1.23.37"' not in g)

print("== 2. AdminPowers: rest-first order + full-set-last call ==")
ap = read(f"{APP}/admin/AdminPowers.kt")
check("keyguard split helper still present",
      "fun splitKeyguardCfg" in ap)
check("exactly two setKeyguardDisabledFeatures calls",
      ap.count("dm.setKeyguardDisabledFeatures(component,") == 2)
rest_call = "dm.setKeyguardDisabledFeatures(component, restFlags)"
full_call = "dm.setKeyguardDisabledFeatures(component, restFlags or bioFlags)"
check("call 1 carries the rest-only flags", rest_call in ap)
check("call 2 carries the FULL set (rest or bio)", full_call in ap)
check("REST call runs FIRST (order is the fix)",
      ap.find(rest_call) < ap.find(full_call))
check("old biometrics-first shape is gone",
      "dm.setKeyguardDisabledFeatures(component, flags)" not in ap)
check("biometric-off transition folds into the rest call",
      "(wantBio && !bioOn)" in ap)

print("== 3. AdminPowers: the read-back verdict ==")
check("pure verdict helper defined",
      "fun biometricsAppliedDespiteRefusal(readBack: Int, bioFlags: Int): Boolean" in ap)
check("read-back uses getKeyguardDisabledFeatures",
      "dm.getKeyguardDisabledFeatures(component)" in ap)
check("read failure degrades to the honest refusal (-1 sentinel)",
      ".getOrDefault(-1)" in ap)
check("refusal is decided AFTER the read-back, not by the exception",
      ap.find("biometricsAppliedDespiteRefusal(now, bioFlags)")
      < ap.find('fail("keyguard_biometrics_refused")'))
check("honest refusal reason kept",
      '"keyguard_biometrics_refused"' in ap)
check("applied-then-refused is logged, not silent",
      "applied-then-refused" in ap and "Log.w(" in ap)
check("verdict helper contract (all demanded bits present)",
      re.search(
          r"fun biometricsAppliedDespiteRefusal.*?=.*?\n.*?readBack >= 0 && bioFlags != 0 && \(readBack and bioFlags\) == bioFlags",
          ap, re.S) is not None)

print("== 4. owner text: red box now means phone-confirmed ==")
pv = read(f"{APP}/ui/power/PowerViewModel.kt")
check("reason mapping kept",
      'r == "keyguard_biometrics_refused"' in pv)
check("text says the phone itself confirmed the refusal",
      "did not stick" in pv and "read back" in pv)
check("text says an applying ROM is now reported ON",
      "reported as ON" in pv)
check("rest-of-toolbox reassurance kept",
      "notifications / camera / widgets blocks" in pv)

print("== 5. JVM tests ==")
t = read(f"{TST}/admin/AdminPowerCfgTest.kt")
for name in [
    "verdictTrueWhenAllDemandedBitsPresent",
    "verdictFalseWhenAnyDemandedBitMissing",
    "verdictFalseWhenTheReadItselfFailed",
    "verdictFalseForZeroDemandedBits",
]:
    check(f"test {name} present", f"fun {name}()" in t)
check("tests call the real helper",
      t.count("AdminPowers.biometricsAppliedDespiteRefusal") >= 6)
check("split tests still present (v1.23.30 contract)",
      "fun splitPutsBiometricsAlone()" in t)

print("== 6. changelog documents the release ==")
cl = read("docs/CHANGELOG.md")
check("v1.23.38 section present",
      "## v1.23.38 — FINGERPRINT BLOCK, KEPT" in cl)
check("section names the setter-not-OR root cause",
      "setter, not an OR" in cl)
check("section sits above v1.23.27 (newest-first order)",
      cl.find("## v1.23.38") < cl.find("## v1.23.27"))
check("README still points at the changelog (no per-release registry)",
      "docs/CHANGELOG.md" in read("README.md"))

print("== 7. flavor discipline + no collateral change ==")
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
    "docs/CHANGELOG.md",
    f"{APP}/admin/AdminPowers.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{TST}/admin/AdminPowerCfgTest.kt",
    "scripts/verify_v1_23_38.py",
}
check("no unexpected files touched", changed.issubset(allowed))
if not changed.issubset(allowed):
    print("    UNEXPECTED:", sorted(changed - allowed))

print("== 8. balance delta vs HEAD (comments/strings stripped) ==")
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
    f"{APP}/admin/AdminPowers.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{TST}/admin/AdminPowerCfgTest.kt",
    "app/build.gradle.kts",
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
