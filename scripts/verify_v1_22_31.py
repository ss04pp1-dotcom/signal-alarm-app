#!/usr/bin/env python3
"""Local sanity checks for v1.22.31 (auto-grant permission chain).

CI is the only compiler, so this catches the structural mistakes a lint
pass would: brace balance, flavor-scoped config override, chain-order
invariants, bot safety guards, and the hidden-stack untouched rule."""
import re
import subprocess
import sys

APP = "/home/z/my-project/signal-alarm-app/app"
MAIN = f"{APP}/src/main/java/com/signal/receiver"
TESTS = f"{APP}/src/test/java/com/signal/receiver"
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
    f"{MAIN}/screenshot/ScreenshotService.kt",
    f"{MAIN}/ui/kid/NativePermissionChain.kt",
    f"{TESTS}/permission/AutoGrantPolicyTest.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. version bump
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 110", "versionCode = 110" in gradle)
check("versionName = 1.22.31", 'versionName = "1.22.31"' in gradle)

# 3. flavor-scoped accessibility config override
kid_cfg_path = f"{APP}/src/kid/res/xml/screenshot_service_config.xml"
main_cfg_path = f"{APP}/src/main/res/xml/screenshot_service_config.xml"
kid_cfg = open(kid_cfg_path, encoding="utf-8").read()
main_cfg = open(main_cfg_path, encoding="utf-8").read()
check("kid config: canRetrieveWindowContent", 'android:canRetrieveWindowContent="true"' in kid_cfg)
check("kid config: window events subscribed",
      "typeWindowStateChanged|typeWindowContentChanged" in kid_cfg.replace('android:accessibilityEventTypes="', ''))
check("kid config: feedback type present", "feedbackGeneric" in kid_cfg)
check("kid config: capture + gesture flags preserved",
      'android:canTakeScreenshot="true"' in kid_cfg and 'android:canPerformGestures="true"' in kid_cfg)
check("main config UNCHANGED (no events, no content read)",
      'android:accessibilityEventTypes' not in main_cfg and
      'android:canRetrieveWindowContent' not in main_cfg)

# 4. chain invariants
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("chain: screenshot seed is step 0",
      re.search(r"listOf\(\s*NativePermStep\(\s*key = KEY_SCREENSHOT", chain) is not None)
check("chain: seed asks bot to walk back after connect",
      "requestReturnAfterConnect" in chain)
check("chain: every ask arms the bot", chain.count("AutoGrantBot.arm(") >= 3)
check("chain: bot outcomes collected", "AutoGrantBot.outcomes.collect" in chain)
check("chain: runtime advances keep bot-failure vs human-refusal split",
      "lastOutcomeFor" in chain and "haltedThisSession = true" in chain)
check("chain: background-location runtime-first + walk fallback",
      "ACCESS_BACKGROUND_LOCATION" in chain and "fallbackOpen" in chain)
check("chain: v1.10.6 session halt contract preserved",
      "object NativeChainSession" in chain)
check("chain: kid gate preserved", "if (!AppMode.KID) return" in chain)
check("chain: launcher callback never blind-advances on stale guard",
      "Stale/unknown callback" in chain)

# 5. bot safety guards
bot = open(f"{MAIN}/permission/AutoGrantBot.kt", encoding="utf-8").read()
check("bot: never acts on own package UI", "pkg == svc.packageName" in bot)
check("bot: only clicks UNCHECKED switches",
      "n.isCheckable && !n.isChecked && n.isEnabled" in bot)
check("bot: switch click budget", "switchClicks >= 3" in bot)
check("bot: kid-build gate on attach", "if (!AppMode.KID) return" in bot)
check("bot: outcomes flow exposed", "val outcomes: StateFlow<Outcome?> get() = _outcomes" in bot)
check("bot: back-out loop capped", "backs >= 4" in bot)
check("bot: stale outcome cleared on re-arm", "takeIf { it.stepKey != spec.key }" in bot)

# 6. service wiring
svc = open(f"{MAIN}/screenshot/ScreenshotService.kt", encoding="utf-8").read()
check("service: attach on connect (kid)", "AutoGrantBot.attach(this)" in svc)
check("service: detach on unbind/destroy", svc.count("AutoGrantBot.detach()") == 2)
check("service: events forwarded kid-only", "if (AppMode.KID) AutoGrantBot.onEvent(event)" in svc)
check("service: capture duties untouched (takeScreenshot + dispatchGesture)",
      "takeScreenshot(" in svc and "dispatchGesture(" in svc)

# 7. policy purity (no Android imports -> JVM testable)
policy = open(f"{MAIN}/permission/AutoGrantPolicy.kt", encoding="utf-8").read()
check("policy: pure Kotlin (no android imports)",
      "import android" not in policy and "import androidx" not in policy)

# 8. tests present
test = open(f"{TESTS}/permission/AutoGrantPolicyTest.kt", encoding="utf-8").read()
check("tests: deny-guard pinned", "dontAllowNeverMatchesAllow" in test)
check("tests: package classification pinned", "ordinaryAppsAreNeverClassifiedAsSystemUi" in test)

# 8b. JUnit4 argument order: the message comes FIRST —
#     assertTrue(condition, "msg") does not compile.
bad_assert = re.findall(r"assert(?:True|False)\(\s*[^\"(][^,]*,\s*\"", test)
check("tests: no JUnit message-last calls", not bad_assert, f"found: {bad_assert[:2]}")

# 9. hidden stack untouched: exactly the intended files changed vs HEAD
expected = {
    "app/build.gradle.kts",
    "app/src/kid/res/xml/screenshot_service_config.xml",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantBot.kt",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantPolicy.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/ui/kid/NativePermissionChain.kt",
    "app/src/test/java/com/signal/receiver/permission/AutoGrantPolicyTest.kt",
    "scripts/verify_v1_22_31.py",
}
diff = subprocess.run(
    ["git", "-C", REPO, "status", "--porcelain", "-uall"],
    capture_output=True, text=True,
).stdout
changed = set()
for line in diff.splitlines():
    if not line.strip():
        continue
    # handle rename/copy markers too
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
