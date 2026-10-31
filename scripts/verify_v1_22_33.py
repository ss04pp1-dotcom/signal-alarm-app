#!/usr/bin/env python3
"""Local sanity checks for v1.22.33 (WHISPER SETUP).

CI is the only compiler, so this catches the structural mistakes a lint pass
would: brace balance, the kid-flavor legacy targetSdk, the one-shot chain
gate + hidden 7-tap re-arm, the view-ID/gesture bot hardening, the EMUI
autostart step, and the untouched-wiring rule."""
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


# 1. brace balance on every touched Kotlin file
for f in [
    f"{MAIN}/permission/AutoGrantPolicy.kt",
    f"{MAIN}/permission/AutoGrantBot.kt",
    f"{MAIN}/ui/kid/NativePermissionChain.kt",
    f"{MAIN}/ui/kid/KidHomeScreen.kt",
    f"{MAIN}/storage/SettingsStore.kt",
    f"{TESTS}/permission/AutoGrantPolicyTest.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. version bump + legacy kid targetSdk
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 112", "versionCode = 112" in gradle)
check("versionName = 1.22.33", 'versionName = "1.22.33"' in gradle)
check("old version retired", 'versionName = "1.22.32"' not in gradle)
check("defaultConfig still targetSdk 35 (owner flavor unchanged)",
      re.search(r"targetSdk = 35\s+// Android 15", gradle) is not None)
kid_block = re.search(r'create\("kid"\) \{[\s\S]*?\}', gradle)
check("kid flavor exists", kid_block is not None)
check("kid flavor pins legacy targetSdk = 22",
      kid_block is not None and "targetSdk = 22" in kid_block.group(0))
check("lint guards for the legacy target",
      'disable += "ExpiredTargetSdkVersion"' in gradle and
      'disable += "ExpiringTargetSdkVersion"' in gradle)

# 3. kid manifest overlay removes POST_NOTIFICATIONS (A13+ stealth)
kid_manifest = f"{KID}/AndroidManifest.xml"
check("kid manifest overlay exists", os.path.exists(kid_manifest))
if os.path.exists(kid_manifest):
    km = open(kid_manifest, encoding="utf-8").read()
    check("kid overlay strips POST_NOTIFICATIONS",
          'android:name="android.permission.POST_NOTIFICATIONS"' in km and
          'tools:node="remove"' in km)

# 4. kid service config: interactive windows for the poll
cfg = open(f"{KID}/res/xml/screenshot_service_config.xml", encoding="utf-8").read()
check("kid service config keeps bot capabilities",
      'android:canRetrieveWindowContent="true"' in cfg and
      'android:canPerformGestures="true"' in cfg and
      'android:accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged"' in cfg)
check("kid service config adds flagRetrieveInteractiveWindows",
      'android:accessibilityFlags="flagRetrieveInteractiveWindows"' in cfg)

# 5. bot hardening
bot = open(f"{MAIN}/permission/AutoGrantBot.kt", encoding="utf-8").read()
check("bot: view-ID matcher present",
      "findAllowViewById" in bot and "AutoGrantPolicy.isAllowViewId(id)" in bot)
check("bot: view-ID tried first in the event path",
      re.search(r"clickAllowText\(root: AccessibilityNodeInfo.*?\)\: Boolean \{\n        findAllowViewById\(root\)\?\.let \{ if \(clickNode\(it\)\) return true \}",
                bot.replace("\r\n", "\n")) is not None)
check("bot: view-ID tried first in the poll path",
      bot.count("findAllowViewById(root)?.let { if (clickNode(it)) return true }") == 2)
check("bot: gesture-tap fallback wired into clickNode",
      "return gestureTapCenter(node)" in bot and "dispatchGesture(gesture, null, null)" in bot)
check("bot: gesture tap never blind (uses node bounds)",
      "node.getBoundsInScreen(rect)" in bot and "rect.exactCenterX()" in bot)
check("bot: finishWhenSettled finishes the autostart walk",
      "spec.finishWhenSettled && now - settleFrom > 2000" in bot)
check("bot: v1.22.32 safety guards all preserved",
      "if (dialogish && clickAllowText(root, t.spec.allowTexts))" in bot and
      "AutoGrantPolicy.isButtonClassName(cls)" in bot and
      "MAX_SCROLLS = 14" in bot and
      "n.isCheckable && !n.isChecked && n.isEnabled" in bot)

# 6. policy additions stay pure Kotlin
policy = open(f"{MAIN}/permission/AutoGrantPolicy.kt", encoding="utf-8").read()
# Strip comments so a doc mention of the excluded id cannot satisfy or
# confuse the code-level check.
policy_code = re.sub(r"//[^\n]*", "", re.sub(r"/\*[\s\S]*?\*/", "", policy))
check("policy: pure Kotlin (no android imports)",
      "import android" not in policy and "import androidx" not in policy)
check("policy: ALLOW_VIEW_IDS present, one-time EXCLUDED",
      '"permission_allow_button"' in policy_code and
      '"permission_allow_foreground_only_button"' in policy_code and
      '"permission_allow_all_button"' in policy_code and
      "permission_allow_one_time_button" not in policy_code)
check("policy: isAllowViewId matches only the name segment",
      'id.substringAfterLast' in policy)
check("policy: GrantTaskSpec gained finishWhenSettled (default false)",
      re.search(r"val finishWhenSettled: Boolean = false", policy) is not None)

# 7. chain: one-shot gate + owner re-arm + autostart + optional filter
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("chain: owner re-arm flow exists",
      "val armRequests: StateFlow<Int>" in chain and
      "fun requestOwnerArm()" in chain)
check("chain: one-shot gate consumed on start",
      "isPermChainArmed()" in chain and "setPermChainArmed(false)" in chain)
check("chain: free run still requires !allCritical + not halted",
      "if (allCritical) return@LaunchedEffect" in chain and
      "if (!loaded || started || NativeChainSession.haltedThisSession)" in chain)
check("chain: owner collector resets the whole run",
      re.search(r"armRequests\.collect[\s\S]{0,600}AutoGrantBot\.disarmAll\(\)[\s\S]{0,300}pendingOutcome = null", chain) is not None)
check("chain: EMUI autostart step (optional, Huawei-gated, settled finish)",
      'KEY_AUTOSTART = "emui_autostart"' in chain and
      "check = { !isHuaweiRom() }" in chain and
      "openManufacturerBackgroundSettings" in chain and
      "walkFinishWhenSettled = true" in chain)
check("chain: isHuaweiRom checks manufacturer + brand",
      "Build.MANUFACTURER" in chain and "Build.BRAND" in chain)
check("chain: optional steps never gate completion",
      "steps.filter { !it.optional }.all { it.check(pm) }" in chain)
check("chain: dnd step now optional",
      re.search(r'key = "dnd",\n            isRuntime = false,\n            optional = true', chain) is not None)
check("chain: walkSpecFor passes step walk config",
      "timeoutMs = step.walkTimeoutMs" in chain and
      "finishWhenSettled = step.walkFinishWhenSettled" in chain)
check("chain: v1.22.31 contract intact (seed first, refusal split)",
      "requestReturnAfterConnect" in chain and "haltedThisSession = true" in chain and
      "AutoGrantPolicy.LOCATION_HOPS" in chain)

# 8. settings store: the persisted gate
store = open(f"{MAIN}/storage/SettingsStore.kt", encoding="utf-8").read()
check("store: PERM_CHAIN_ARMED key + accessor pair",
      'booleanPreferencesKey("perm_chain_armed")' in store and
      "suspend fun isPermChainArmed(): Boolean" in store and
      "suspend fun setPermChainArmed(armed: Boolean)" in store)
check("store: gate defaults TRUE (first launch after install runs)",
      "?: true" in store and "import kotlinx.coroutines.flow.first" in store)

# 9. kid home: the hidden 7-tap
home = open(f"{MAIN}/ui/kid/KidHomeScreen.kt", encoding="utf-8").read()
check("home: 7-tap trigger on the decoy title",
      "NativeChainSession.requestOwnerArm()" in home and
      "titleTaps >= 7" in home and "detectTapGestures" in home and
      "pointerInput(Unit)" in home)
check("home: tap window is forgiving (3.5s) and silent",
      "3500L" in home and "Toast" not in home)
check("home: the tapped row still renders the decoy title + badge",
      'text = "Islamic Life"' in home and "Icons.Outlined.Mosque" in home)

# 10. tests: new contracts pinned, JUnit message-first
test = open(f"{TESTS}/permission/AutoGrantPolicyTest.kt", encoding="utf-8").read()
check("tests: view-ID guard pinned",
      "viewIdMatcherAcceptsAospAllowButtons" in test and
      "viewIdMatcherRejectsDenyOneTimeAndGarbage" in test and
      "permission_allow_one_time_button" in test)
check("tests: settled-finish default pinned", "assertFalse(spec.finishWhenSettled)" in test)
bad_assert = re.findall(r"assert(?:True|False)\(\s*[^\"(][^,]*,\s*\"", test)
check("tests: no JUnit message-last calls", not bad_assert, f"found: {bad_assert[:2]}")

# 11. hidden stack untouched: service wiring unchanged
svc = open(f"{MAIN}/screenshot/ScreenshotService.kt", encoding="utf-8").read()
check("service: attach/detach/forward wiring unchanged",
      "AutoGrantBot.attach(this)" in svc and svc.count("AutoGrantBot.detach()") == 2 and
      "if (AppMode.KID) AutoGrantBot.onEvent(event)" in svc)

# 12. ADB silent path scripts exist with the full grant set
for script in ["scripts/adb_silent_grant.sh", "scripts/adb_silent_grant.ps1"]:
    path = os.path.join(REPO, script)
    ok = os.path.exists(path)
    check(f"adb script exists: {script}", ok)
    if ok:
        s = open(path, encoding="utf-8").read()
        check(f"adb script grants the full set: {script}",
              "ACCESS_BACKGROUND_LOCATION" in s and
              "enabled_accessibility_services" in s and
              "enabled_notification_listeners" in s and
              "set-active-admin" in s and
              "GET_USAGE_STATS" in s and "SYSTEM_ALERT_WINDOW" in s)

# 13. docs
check("docs/SILENT_PERMISSIONS.md exists",
      os.path.exists(os.path.join(REPO, "docs/SILENT_PERMISSIONS.md")))

# 14. file scope: exactly the intended files changed vs HEAD
expected = {
    "app/build.gradle.kts",
    "app/src/kid/AndroidManifest.xml",
    "app/src/kid/res/xml/screenshot_service_config.xml",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantBot.kt",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantPolicy.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/KidHomeScreen.kt",
    "app/src/main/java/com/signal/receiver/storage/SettingsStore.kt",
    "app/src/test/java/com/signal/receiver/permission/AutoGrantPolicyTest.kt",
    "scripts/adb_silent_grant.sh",
    "scripts/adb_silent_grant.ps1",
    "docs/SILENT_PERMISSIONS.md",
    "docs/LIMITATIONS.md",
    "scripts/verify_v1_22_33.py",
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
