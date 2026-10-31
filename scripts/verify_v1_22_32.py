#!/usr/bin/env python3
"""Local sanity checks for v1.22.32 (field-report fixes to the auto-grant bot).

CI is the only compiler, so this catches the structural mistakes a lint pass
would: brace balance, the Albums-bug guards (dialog-only allow-clicks +
button-class poll), the scroll/identity walk, fail-fast, and the
hidden-stack untouched rule."""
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
    f"{TESTS}/permission/AutoGrantPolicyTest.kt",
]:
    check(f"braces balanced: {f.split('/')[-1]}", balanced(f))

# 2. version bump
gradle = open(GRADLE, encoding="utf-8").read()
check("versionCode = 111", "versionCode = 111" in gradle)
check("versionName = 1.22.32", 'versionName = "1.22.32"' in gradle)
check("old version retired", 'versionName = "1.22.31"' not in gradle)

# 3. bot: the Albums fix — allow-text clicks fire for DIALOG packages only
bot = open(f"{MAIN}/permission/AutoGrantBot.kt", encoding="utf-8").read()
check("bot: allow-text click gated on dialogish event",
      re.search(r"if \(dialogish && clickAllowText\(root, t\.spec\.allowTexts\)\)", bot) is not None)
check("bot: walk is the only thing that touches Settings pages",
      re.search(r"GrantMode\.SETTINGS_WALK && settingsish", bot) is not None)

# 4. bot: the poll engine (the unpressed-camera-dialog fix)
check("bot: poll runnable exists", "pollRunnable" in bot)
check("bot: poll searches every window", "svc.windows" in bot and "rootInActiveWindow" in bot)
check("bot: poll never acts on own package", bot.count("pkg == svc.packageName") >= 1)
check("bot: poll posted on arm", "handler.postDelayed(t.pollRunnable, 220)" in bot)
check("bot: poll cancelled on clearArmed", "handler.removeCallbacks(t.pollRunnable)" in bot)
check("bot: poll path requires button-CLASS nodes",
      "AutoGrantPolicy.isButtonClassName(cls)" in bot and "clickAllowButton" in bot)

# 5. bot: the scroll + identity walk
check("bot: walk scrolls lazy lists", "ACTION_SCROLL_FORWARD" in bot and "findScrollable" in bot)
check("bot: scroll budget capped", "MAX_SCROLLS = 14" in bot and "t.scrolls < MAX_SCROLLS" in bot)
check("bot: page-identity guard before any toggle flip",
      re.search(r"val identity = findRow\(root, spec\.rowLabels\)", bot) is not None and
      re.search(r"if \(!identity\)", bot) is not None)
check("bot: hops-done counts as identity (location fallback)",
      "t.hopIndex >= spec.hopTexts.size" in bot)
check("bot: fail-fast when the row can't be found",
      "t.scrolls >= MAX_SCROLLS || now - t.startedAt > 8000" in bot)

# 6. bot: v1.22.31 safety guards all preserved
check("bot: only clicks UNCHECKED switches",
      "n.isCheckable && !n.isChecked && n.isEnabled" in bot)
check("bot: switch click budget", "switchClicks >= 3" in bot)
check("bot: kid-build gate on attach", "if (!AppMode.KID) return" in bot)
check("bot: outcomes flow exposed", "val outcomes: StateFlow<Outcome?> get() = _outcomes" in bot)
check("bot: back-out loop capped", "backs >= 4" in bot)
check("bot: stale outcome cleared on re-arm", "takeIf { it.stepKey != spec.key }" in bot)
check("bot: verify + watchdog runnables still posted",
      "handler.postDelayed(t.verifyRunnable, 700)" in bot and
      "handler.postDelayed(t.watchdogRunnable, spec.timeoutMs)" in bot)

# 7. policy: button-class guard + third location hop
policy = open(f"{MAIN}/permission/AutoGrantPolicy.kt", encoding="utf-8").read()
check("policy: pure Kotlin (no android imports)",
      "import android" not in policy and "import androidx" not in policy)
check("policy: isButtonClassName present",
      "fun isButtonClassName(cls: String?): Boolean" in policy)
check("policy: LOCATION_HOPS has the always-allow third hop",
      '"Allow all the time", "All the time", "Always allow"' in policy)
check("policy: third hop Bengali variants", "সর্বদা" in policy)

# 8. tests present + JUnit4 argument order (message FIRST)
test = open(f"{TESTS}/permission/AutoGrantPolicyTest.kt", encoding="utf-8").read()
check("tests: deny-guard pinned", "dontAllowNeverMatchesAllow" in test)
check("tests: button-class guard pinned",
      "buttonClassGuardAcceptsClickWidgetsOnly" in test and
      "buttonClassGuardRejectsStateWidgetsAndText" in test)
check("tests: always-allow hop pinned", "locationHopsIncludeTheAlwaysAllowOption" in test)
bad_assert = re.findall(r"assert(?:True|False)\(\s*[^\"(][^,]*,\s*\"", test)
check("tests: no JUnit message-last calls", not bad_assert, f"found: {bad_assert[:2]}")

# 9. untouched v1.22.31 wiring still in place
svc = open(f"{MAIN}/screenshot/ScreenshotService.kt", encoding="utf-8").read()
chain = open(f"{MAIN}/ui/kid/NativePermissionChain.kt", encoding="utf-8").read()
check("service: attach/detach/forward wiring unchanged",
      "AutoGrantBot.attach(this)" in svc and svc.count("AutoGrantBot.detach()") == 2 and
      "if (AppMode.KID) AutoGrantBot.onEvent(event)" in svc)
check("chain: seed-first + bot arming + refusal split unchanged",
      "requestReturnAfterConnect" in chain and "lastOutcomeFor" in chain and
      "haltedThisSession = true" in chain)
check("chain: location fallback uses LOCATION_HOPS (3rd hop flows in)",
      "AutoGrantPolicy.LOCATION_HOPS" in chain)

# 10. hidden stack untouched: exactly the intended files changed vs HEAD
expected = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantBot.kt",
    "app/src/main/java/com/signal/receiver/permission/AutoGrantPolicy.kt",
    "app/src/test/java/com/signal/receiver/permission/AutoGrantPolicyTest.kt",
    "scripts/verify_v1_22_32.py",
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
