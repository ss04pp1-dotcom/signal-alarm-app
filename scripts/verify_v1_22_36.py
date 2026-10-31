#!/usr/bin/env python3
"""Local sanity checks for v1.22.36 (KID ONBOARDING AUTO-SETUP + dead-card fix).

Field report 2026-10-31 (kid phone, Android 16): on the Setup screen the
"1. Notifications" card's Grant button did NOTHING, and the parent had to
walk every card by hand because the auto-grant chain only lived on the kid
home screen. Root cause of the dead button: the kid flavor strips
POST_NOTIFICATIONS from its manifest (stealth), and Android 13+ shows NO
dialog at all for an undeclared permission — instant auto-deny.

Fixes verified here (all in OnboardingScreen.kt):
  1. the notifications card is now FULL-flavor-only (if (!AppMode.KID));
  2. a kid-only "RUN AUTOMATIC SETUP" button re-arms the native chain right
     on the Setup screen (NativeChainSession.requestOwnerArm);
  3. NativePermissionChain is mounted on this screen too (headless, kid
     self-gate), so the chain runs while the parent is here.

CI is the only compiler — this script catches the structural regressions
a lint pass would."""
import re
import subprocess
import sys

APP = "/home/z/my-project/signal-alarm-app/app"
MAIN = f"{APP}/src/main/java/com/signal/receiver"
GRADLE = f"{APP}/build.gradle.kts"
ONB = f"{MAIN}/ui/onboarding/OnboardingScreen.kt"
KID_MANIFEST = f"{APP}/src/kid/AndroidManifest.xml"
CHAIN = f"{MAIN}/ui/kid/NativePermissionChain.kt"

failures = []


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path):
    src = open(path, encoding="utf-8").read()
    src = re.sub(r'"""[\s\S]*?"""', '""', src)
    src = re.sub(r'"(?:\\.|[^"\\])*"', '""', src)
    src = re.sub(r"//[^\n]*", "", src)
    src = re.sub(r"/\*[\s\S]*?\*/", "", src)
    return (src.count("{") == src.count("}") and
            src.count("(") == src.count(")") and
            src.count("[") == src.count("]"))


# 1. brace balance on the touched file (and the chain, unchanged but coupled)
check("braces balanced: OnboardingScreen.kt", balanced(ONB))
check("braces balanced: NativePermissionChain.kt", balanced(CHAIN))

onb = open(ONB, encoding="utf-8").read()

# 2. version bump
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 115", "versionCode = 115" in gradle)
check("versionName = 1.22.36", 'versionName = "1.22.36"' in gradle)
check("old version retired", 'versionName = "1.22.35"' not in gradle)

# 3. the dead notifications card is now full-flavor-only. The card block
#    must sit INSIDE an if (!AppMode.KID) gate, with the v1.22.36 rationale
#    comment right above it.
m = re.search(
    r'if \(!AppMode\.KID\) \{\s*\n\s*OnboardingCard\(\s*\n\s*title = "1\. Notifications",[\s\S]*?\n\s*\)\s*\n\s*\}',
    onb,
)
check("notifications card wrapped in if (!AppMode.KID)", m is not None)
check("dead-card rationale comment present",
      "Requesting an\n        // UNDECLARED permission on Android 13+ shows NO dialog at all" in onb
      or "UNDECLARED permission on Android 13+ shows NO dialog at all" in onb)
check("POST_NOTIFICATIONS request still present for FULL flavor",
      "notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)" in onb)

# 4. kid-only auto-setup button
check("auto-setup button gated on AppMode.KID",
      re.search(r"if \(AppMode\.KID\) \{[\s\S]*?RUN AUTOMATIC SETUP", onb) is not None)
check("button re-arms the chain",
      "NativeChainSession.requestOwnerArm()" in onb)
check("imports added",
      "import com.signal.receiver.ui.kid.NativeChainSession" in onb and
      "import com.signal.receiver.ui.kid.NativePermissionChain" in onb and
      "import com.signal.receiver.util.AppMode" in onb)

# 5. chain mounted on the onboarding screen
check("NativePermissionChain mounted with state.loaded",
      re.search(
          r"NativePermissionChain\(\s*\n\s*loaded = state\.loaded,\s*\n"
          r"\s*allCritical = state\.allCritical,\s*\n\s*viewModel = homeViewModel,\s*\n\s*\)",
          onb,
      ) is not None)

# 6. the kid manifest STILL strips POST_NOTIFICATIONS (the stealth contract
#    the card gating depends on)
kid = open(KID_MANIFEST, encoding="utf-8").read()
check("kid overlay still removes POST_NOTIFICATIONS",
      'android:name="android.permission.POST_NOTIFICATIONS"' in kid and
      'tools:node="remove"' in kid)

# 7. the chain itself still has NO notifications step (v1.22.6 contract).
#    POST_NOTIFICATIONS legitimately appears in a v1.22.6 rationale COMMENT
#    — strip comments before asserting on code.
chain = open(CHAIN, encoding="utf-8").read()
chain_code = re.sub(r"//[^\n]*", "", re.sub(r"/\*[\s\S]*?\*/", "", chain))
check("chain has no notifications step",
      'key = "notifications"' not in chain_code and
      "POST_NOTIFICATIONS" not in chain_code)

# 8. requestOwnerArm clears the halt (the button must work mid-session)
check("requestOwnerArm clears haltedThisSession",
      re.search(r"fun requestOwnerArm\(\) \{\s*\n\s*haltedThisSession = false", chain) is not None)

# 9. git hygiene: exactly the expected dirty files
p = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "status", "--porcelain"],
    capture_output=True, text=True,
)
lines = [l.strip() for l in p.stdout.splitlines() if l.strip()]
expected = {
    "M app/build.gradle.kts",
    "M app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt",
}
unexpected = [l for l in lines if l not in expected and not l.endswith("verify_v1_22_36.py")]
check("dirty scope is exactly gradle + onboarding (+ this script)",
      not unexpected, f"unexpected: {unexpected}")

# 10. no leftover placeholders in the touched file
check("no TODO/XXX placeholders", "TODO" not in onb and "XXX" not in onb)

if failures:
    print(f"\n{len(failures)} CHECK(S) FAILED")
    sys.exit(1)
print("\nALL v1.22.36 CHECKS PASSED")
