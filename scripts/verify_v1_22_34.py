#!/usr/bin/env python3
"""Local sanity checks for v1.22.34 (NEW-ANDROID KID SUPPORT).

CI is the only compiler, so this catches the structural mistakes a lint pass
would: brace balance, the kid-flavor targetSdk 28 (installs on Android
14-17, keeps the legacy model), the restricted-settings hand step + the
storage step in the chain, the manualAdvance engine wiring, the kid
manifest READ re-declaration, and the ADB scripts' storage grant.

NOTE: HEAD is still v1.22.32 — v1.22.33 (whisper setup) shipped uncommitted,
so the dirty-file scope below is the UNION of v1.22.33 + v1.22.34."""
import os
import re
import subprocess
import sys

APP = "/home/z/my-project/signal-alarm-app/app"
MAIN = f"{APP}/src/main/java/com/signal/receiver"
TESTS = f"{APP}/src/test/java/com/signal/receiver"
KID = f"{APP}/src/kid"
GRADLE = f"{APP}/build.gradle.kts"
REPO = "/home/z/my-project/signal-alarm-app"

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


# 1. brace balance on every touched Kotlin file (33 + 34)
for f in [
    f"{MAIN}/permission/AutoGrantPolicy.kt",
    f"{MAIN}/permission/AutoGrantBot.kt",
    f"{MAIN}/permission/PermissionManager.kt",
    f"{MAIN}/ui/kid/NativePermissionChain.kt",
    f"{MAIN}/ui/kid/KidHomeScreen.kt",
    f"{MAIN}/ui/onboarding/OnboardingScreen.kt",
    f"{MAIN}/storage/SettingsStore.kt",
    f"{TESTS}/permission/AutoGrantPolicyTest.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. version bump + kid targetSdk 28
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 113", "versionCode = 113" in gradle)
check("versionName = 1.22.34", 'versionName = "1.22.34"' in gradle)
check("old version retired", 'versionName = "1.22.33"' not in gradle)
check("defaultConfig still targetSdk 35 (owner flavor unchanged)",
      re.search(r"targetSdk = 35\s+// Android 15", gradle) is not None)
kid_block = re.search(r'create\("kid"\) \{[\s\S]*?\n        \}', gradle)
check("kid flavor exists", kid_block is not None)
check("kid flavor targetSdk = 28 (installs on 14+, keeps legacy model)",
      kid_block is not None and "targetSdk = 28" in kid_block.group(0))
check("no targetSdk = 22 left anywhere", "targetSdk = 22" not in gradle)
check("lint guards for the legacy target still present",
      'disable += "ExpiredTargetSdkVersion"' in gradle and
      'disable += "ExpiringTargetSdkVersion"' in gradle)

# 3. kid manifest overlay: POST_NOTIFICATIONS removed + READ re-declared
kid_manifest = f"{KID}/AndroidManifest.xml"
check("kid manifest overlay exists", os.path.exists(kid_manifest))
if os.path.exists(kid_manifest):
    km = open(kid_manifest, encoding="utf-8").read()
    check("kid overlay strips POST_NOTIFICATIONS",
          'android:name="android.permission.POST_NOTIFICATIONS"' in km and
          'tools:node="remove"' in km)
    check("kid overlay re-declares READ_EXTERNAL_STORAGE via replace",
          re.search(
              r'<uses-permission\s+android:name="android\.permission\.READ_EXTERNAL_STORAGE"\s+'
              r'tools:node="replace"\s*/>', km) is not None)
    check("kid overlay READ carries no maxSdkVersion",
          re.search(
              r'<uses-permission\s+android:name="android\.permission\.READ_EXTERNAL_STORAGE"\s+'
              r'tools:node="replace"\s*/>', km) is not None and
          "maxSdkVersion" not in re.search(
              r'<uses-permission\s+android:name="android\.permission\.READ_EXTERNAL_STORAGE"[^>]*/>',
              km).group(0))

# 4. chain: the two new steps + manualAdvance wiring
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("chain: KEY_RESTRICTED constant present",
      'private const val KEY_RESTRICTED = "restricted_settings"' in chain)
check("chain: manualAdvance field on NativePermStep",
      re.search(r"val manualAdvance: Boolean = false", chain) is not None)
check("chain: restricted step is manualAdvance with the 13+/seed-ono check",
      re.search(
          r'key = KEY_RESTRICTED,\s*\n\s*isRuntime = false,\s*\n\s*manualAdvance = true,\s*\n'
          r'\s*check = \{\s*\n\s*Build\.VERSION\.SDK_INT < Build\.VERSION_CODES\.TIRAMISU \|\|\s*\n'
          r'\s*it\.isScreenshotServiceEnabled\(\)\s*\n\s*\},\s*\n\s*open = \{ it\.openAppSettings\(\) \},',
          chain) is not None)
restricted_pos = chain.find('key = KEY_RESTRICTED')
seed_pos = chain.find('key = KEY_SCREENSHOT')
check("chain: restricted unlock comes BEFORE the accessibility seed",
      0 <= restricted_pos < seed_pos)
check("chain: storage step (runtime READ + All-files fallback, optional)",
      re.search(
          r'key = "storage_files",\s*\n\s*isRuntime = true,\s*\n\s*optional = true,\s*\n'
          r'\s*check = \{ it\.hasAllFilesAccess\(\) \},\s*\n'
          r'\s*runtimePermissions = listOf\(\s*\n\s*Manifest\.permission\.READ_EXTERNAL_STORAGE,\s*\n\s*\),\s*\n'
          r'\s*fallbackOpen = \{ it\.openAllFilesAccessSettings\(\) \},',
          chain) is not None)
check("chain: engine handles manualAdvance before the seed special-case",
      chain.find("if (step.manualAdvance) {") < chain.find("} else if (step.key == KEY_SCREENSHOT) {"))
check("chain: ON_RESUME advances manual steps unconditionally (never halts)",
      re.search(
          r"if \(step\.manualAdvance\) \{\s*\n\s*advancePast\(step\)\s*\n\s*return@LifecycleEventObserver\s*\n\s*\}",
          chain) is not None)
check("chain: v1.22.33 invariants intact (one-shot gate + 7-tap + optional filter)",
      "isPermChainArmed()" in chain and "setPermChainArmed(false)" in chain and
      "steps.filter { !it.optional }.all { it.check(pm) }" in chain and
      "requestReturnAfterConnect" in chain)

# 5. PermissionManager: legacy-target storage truth
pm = open(f"{MAIN}/permission/PermissionManager.kt", encoding="utf-8").read()
check("pm: hasAllFilesAccess counts the legacy-target READ grant on 11+",
      "context.applicationInfo.targetSdkVersion < Build.VERSION_CODES.R" in pm and
      "android.os.Environment.isExternalStorageManager()" in pm)
check("pm: openAllFilesAccessSettings fallback page still wired",
      "ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION" in pm)

# 6. onboarding card 0.25 (parent guidance for the hand step)
ob = open(f"{MAIN}/ui/onboarding/OnboardingScreen.kt", encoding="utf-8").read()
check("onboarding: restricted-settings card gated KID + 13+ + seed off",
      re.search(
          r"if \(com\.signal\.receiver\.util\.AppMode\.KID &&\s*\n"
          r"\s*Build\.VERSION\.SDK_INT >= Build\.VERSION_CODES\.TIRAMISU &&\s*\n"
          r"\s*!state\.permScreenshot\s*\n\s*\) \{", ob) is not None)
check("onboarding: card 0.25 explains the ⋮ path and opens App Info",
      '"0.25 Allow Restricted Settings (Android 13+)"' in ob and
      '"Allow restricted settings"' in ob and
      "permissionManager.openAppSettings()" in ob)

# 7. ADB scripts: storage grant + restricted-settings unblock
for script in ["scripts/adb_silent_grant.sh", "scripts/adb_silent_grant.ps1"]:
    path = os.path.join(REPO, script)
    ok = os.path.exists(path)
    check(f"adb script exists: {script}", ok)
    if ok:
        s = open(path, encoding="utf-8").read()
        check(f"adb script grants storage + restricted unblock: {script}",
              "android.permission.READ_EXTERNAL_STORAGE" in s and
              "ACCESS_RESTRICTED_SETTINGS" in s and
              "ACCESS_BACKGROUND_LOCATION" in s)

# 8. docs tell the new truth
sp = open(os.path.join(REPO, "docs/SILENT_PERMISSIONS.md"), encoding="utf-8").read()
check("docs: SILENT_PERMISSIONS describes targetSdk 28 + the two hand steps",
      "targetSdk = 28" in sp and "Allow restricted settings" in sp and
      "storage_files" in sp)
lim = open(os.path.join(REPO, "docs/LIMITATIONS.md"), encoding="utf-8").read()
check("docs: LIMITATIONS mentions v1.22.34 hand-step rule",
      "v1.22.34" in lim and "restricted settings" in lim)

# 9. file scope: exactly the v1.22.33 + v1.22.34 set vs HEAD (v1.22.32)
expected = {
    "app/build.gradle.kts",
    "app/src/kid/AndroidManifest.xml",
    "app/src/kid/res/xml/screenshot_service_config.xml",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantBot.kt",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantPolicy.kt",
    "app/src/main/java/com/signal/receiver/permission/PermissionManager.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/onboarding/OnboardingScreen.kt",
    "app/src/main/java/com/signal/receiver/storage/SettingsStore.kt",
    "app/src/test/java/com/signal/receiver/permission/AutoGrantPolicyTest.kt",
    "scripts/adb_silent_grant.sh",
    "scripts/adb_silent_grant.ps1",
    "docs/SILENT_PERMISSIONS.md",
    "docs/LIMITATIONS.md",
    "scripts/verify_v1_22_33.py",
    "scripts/verify_v1_22_34.py",
}
diff = subprocess.run(
    ["git", "-C", REPO, "status", "--porcelain", "-uall"],
    capture_output=True, text=True,
).stdout
changed = set()
for line in diff.splitlines():
    if not line.strip():
        continue
    entries = re.findall(r"\S+", line)
    for e in entries[1:]:
        if "/" in e and not e.startswith('"'):
            changed.add(e.strip('"'))
unexpected = changed - expected
missing = expected - changed
check("file scope: no unexpected files touched", not unexpected,
      f"unexpected: {sorted(unexpected)}")
check("file scope: all intended files present", not missing,
      f"missing: {sorted(missing)}")

print()
if failures:
    print(f"{len(failures)} FAILURES: {failures}")
    sys.exit(1)
print("ALL CHECKS PASSED")
