#!/usr/bin/env python3
"""Structural verification for the v1.23.48 F-38 revert.

The change is deliberately tiny (one file + the version bump), so the
checks are correspondingly surgical:
  1. Version block: versionCode 166 / versionName 1.23.48.
  2. KidHomeScreen.kt: the red shield FAB is ONE-TAP again — onClick
     carries requestOwnerArm + navigate(ONBOARDING); the F-38 machinery
     (combinedClickable, empty onClick, @OptIn ExperimentalFoundationApi,
     its imports) is fully gone.
  3. The hide-when-done condition (!allPermissionsGranted) still gates
     the FAB; allPermissionsGranted = allCritical && onboardingDone.
  4. F-35/F-36/F-37 from v1.23.47 are UNTOUCHED (arm window, saveable
     cursor, KidStatusScreen full-build only).
  5. Nothing else in the tree changed vs v1.23.47 (file-scope assert).
  6. Brace/paren balance for the edited file.
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
fails = []
passes = 0


def ok(label, cond):
    global passes
    if cond:
        passes += 1
        print(f"  PASS  {label}")
    else:
        fails.append(label)
        print(f"  FAIL  {label}")


# ---- 1. version block -------------------------------------------------
gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
ok("versionCode = 166", "versionCode = 166" in gradle)
ok('versionName = "1.23.48"', 'versionName = "1.23.48"' in gradle)
ok("v1.23.48 comment present", "v1.23.48 (owner field report): F-38 REVERTED" in gradle)

# ---- 2. the FAB is one-tap again --------------------------------------
khs = (ROOT / "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt").read_text(encoding="utf-8")
ok("F-38 machinery gone: no combinedClickable", "combinedClickable" not in khs)
ok("F-38 machinery gone: no ExperimentalFoundationApi import/optin",
   "ExperimentalFoundationApi" not in khs)
ok("no guarded empty onClick left", "guarded — see onLongClick" not in khs and "guarded — long-press below" not in khs)
fab = khs[khs.index("floatingActionButton = {"):khs.index("bottomBar = {")]
ok("FAB onClick arms the chain", "NativeChainSession.requestOwnerArm()" in fab)
ok("FAB onClick navigates to ONBOARDING", "Routes.ONBOARDING" in fab and "launchSingleTop = true" in fab)
ok("FAB still hidden when all granted", "if (!allPermissionsGranted) {" in fab)
ok("one-tap spec comment restored", "ONE press opens the Setup screen AND re-arms the chain" in khs)
ok("revert provenance comment", "v1.23.48 (F-38 REVERT" in khs)

# ---- 3. hide condition source unchanged -------------------------------
ok("allPermissionsGranted = state.allCritical && state.onboardingDone",
   "val allPermissionsGranted = state.allCritical && state.onboardingDone" in khs)

# ---- 4. F-35/F-36/F-37 untouched --------------------------------------
npc = (ROOT / "app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt").read_text(encoding="utf-8")
ok("F-35 arm window still present", "lastOwnerArmAtMs" in npc)
ok("F-35 window still set on arm",
   "lastOwnerArmAtMs = android.os.SystemClock.elapsedRealtime()" in npc)
ok("F-36 saveable cursors still present", "rememberSaveable" in npc)
nav = (ROOT / "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt").read_text(encoding="utf-8")
ok("F-37 KidStatusScreen still full-build only",
   "if (!AppMode.KID) {" in nav and "Routes.STATUS" in nav)

# ---- 5. file-scope: only the two intended files changed ---------------
diff = subprocess.run(
    ["git", "-C", str(ROOT), "status", "--porcelain"],
    capture_output=True, text=True,
).stdout.splitlines()
changed = {ln[3:].strip() for ln in diff if ln.strip()}
expected = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt",
    "scripts/verify_v1_23_48.py",  # this verifier itself, committed with the train
}
ok(f"only intended files changed ({sorted(changed)})", changed == expected)

# ---- 6. brace/paren balance -------------------------------------------
for ch, open_c, close_c in (("braces", "{", "}"), ("parens", "(", ")")):
    bal = khs.count(open_c) - khs.count(close_c)
    ok(f"KidHomeScreen.kt {ch} balanced (delta {bal})", bal == 0)

print(f"\n===== {'ALL PASS' if not fails else 'FAIL: ' + '; '.join(fails)} "
      f"({passes} checks) =====")
sys.exit(1 if fails else 0)
