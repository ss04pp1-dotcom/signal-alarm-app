#!/usr/bin/env python3
"""v1.23.58 structural verifier — the CONSECUTIVE-COMMAND fix (kid side).

Owner report: "screenshot ashar shathe shathe abar pathale ar ashe na —
photo ashtese na, bolche phone deep sleep e ache."

Checks (static, no build needed):
  1. Brace/paren balance of every edited Kotlin file.
  2. The two new Presence constants with the agreed values.
  3. The pure gate decision exists and is wired into catchUp.
  4. Kid wiring: forced catchUp parameter, forced slot stamp, post-signal
     sweep (coalesced), forced attach sweep, listener-path presence tick,
     offline reset of BOTH slots.
  5. SignalHandler: wake_nudge branch forces a bounded catch-up; the tail
     schedules the post-signal sweep; the import is present.
  6. The JVM test locks the gate semantics; no JVM-illegal characters in
     backtick test names (the v1.23.51 lesson).
  7. Version bumped to 1.23.58 / 176.
  8. Only the intended files differ from HEAD.
"""
import re
import subprocess
import sys

ROOT = "/home/z/my-project/signal-alarm-app"
failures = []


def check(name, ok, detail=""):
    print(("PASS  " if ok else "FAIL  ") + name + (f"  [{detail}]" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def read(path):
    with open(f"{ROOT}/{path}", encoding="utf-8") as f:
        return f.read()


# ---------------------------------------------------------------- 1. braces
FILES = [
    "app/src/main/java/com/signal/receiver/util/PresenceConstants.kt",
    "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt",
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt",
    "app/src/test/java/com/signal/receiver/firebase/CatchUpGateDecisionTest.kt",
]
for p in FILES:
    src = read(p)
    check(f"brace balance {p.split('/')[-1]}",
          src.count("{") == src.count("}"),
          f"{{={src.count('{')} }}={src.count('}')}")
    check(f"paren balance {p.split('/')[-1]}",
          src.count("(") == src.count(")"),
          f"(={src.count('(')} )={src.count(')')}")

# ------------------------------------------------------------ 2. constants
pc = read("app/src/main/java/com/signal/receiver/util/PresenceConstants.kt")
for name, val in [
    ("FORCED_CATCHUP_MIN_GAP_MS", "20_000L"),
    ("POST_SIGNAL_SWEEP_DELAY_MS", "10_000L"),
]:
    check(f"constant {name} = {val}", f"const val {name} = {val}" in pc)

# ------------------------------------------------------- 3. the gate + wiring
sl = read("app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt")
check("pure gate decision defined (top-level)",
      re.search(r"^internal fun catchUpGateDecision\(", sl, re.M) is not None)
check("gate: normal lane uses the 4-min window",
      "normalWindowMs: Long = Presence.CATCHUP_MIN_INTERVAL_MS" in sl)
check("gate: forced lane gated by the new gap",
      "forcedGapMs: Long = Presence.FORCED_CATCHUP_MIN_GAP_MS" in sl)
check("catchUp takes the force parameter",
      "suspend fun catchUp(app: SignalApp, force: Boolean = false)" in sl)
check("catchUp consults the pure gate",
      "if (!catchUpGateDecision(now, lastCatchUpAt, lastForcedCatchUpAt, force)) return" in sl)
check("forced slot stamp exists",
      "@Volatile private var lastForcedCatchUpAt = 0L" in sl)
check("successful forced run sets BOTH stamps",
      "lastCatchUpAt = now\n            if (force) lastForcedCatchUpAt = now" in sl)
check("offline failure resets BOTH throttle slots",
      "lastCatchUpAt = 0L" in sl and "lastForcedCatchUpAt = 0L" in sl)
check("post-signal sweep function defined",
      "fun schedulePostSignalSweep(app: SignalApp)" in sl)
check("post-signal sweep is coalesced",
      "if (postSweepJob?.isActive == true) return" in sl)
check("post-signal sweep delays by the constant",
      "delay(Presence.POST_SIGNAL_SWEEP_DELAY_MS)" in sl)
check("post-signal sweep forces",
      "catchUp(app, force = true)" in sl)
check("attach sweep forces",
      'runCatching { catchUp(app, force = true) }\n                                .onFailure { Log.w(TAG, "attach sweep failed' in sl)
check("listener deliveries refresh presence",
      "app.presenceTick()" in sl and "post-fallback presence tick failed" in sl)
check("import Job present", "import kotlinx.coroutines.Job" in sl)

# ----------------------------------------------------------- 4. the handler
sh = read("app/src/main/java/com/signal/receiver/handler/SignalHandler.kt")
check("SignalHandler imports SignalsListener",
      "import com.signal.receiver.firebase.SignalsListener" in sh)
check("wake_nudge branch forces a bounded catch-up",
      "SignalType.wake_nudge -> {\n                runCatching { SignalsListener.catchUp(app, force = true) }" in sh)
check("tail schedules the post-signal sweep",
      "SignalsListener.schedulePostSignalSweep(app)" in sh)

# --------------------------------------------------------------- 5. the test
tf = read("app/src/test/java/com/signal/receiver/firebase/CatchUpGateDecisionTest.kt")
check("gate test class exists", "class CatchUpGateDecisionTest" in tf)
check("gate test pins the bug (forced after normal)",
      "forced sweep runs seconds after a normal run" in tf)
check("gate test pins the storm bound",
      "forced runs are refused inside their own gap" in tf)
# v1.23.51 lesson: JVM-illegal chars in backtick method names kill CI.
bad = re.findall(r"fun `[^`]*[/\\.:;()\[\]]+[^`]*`", tf)
check("no JVM-illegal chars in backtick test names", not bad, f"bad: {bad}")

# ------------------------------------------------------------- 6. version
bg = read("app/build.gradle.kts")
check("versionName 1.23.58", 'versionName = "1.23.58"' in bg)
check("versionCode 176", "versionCode = 176" in bg)

# --------------------------------------------- 7. only intended files moved
try:
    out = subprocess.run(
        ["git", "-C", ROOT, "status", "--porcelain"],
        capture_output=True, text=True, timeout=30,
    ).stdout.strip().splitlines()
    changed = set()
    for line in out:
        parts = line.split(maxsplit=1)
        if len(parts) == 2:
            changed.add(parts[1].strip().strip('"'))
    intended = {
        "app/build.gradle.kts",
        "app/src/main/java/com/signal/receiver/util/PresenceConstants.kt",
        "app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt",
        "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt",
        "app/src/test/java/com/signal/receiver/firebase/CatchUpGateDecisionTest.kt",
        "scripts/verify_v1_23_58.py",
    }
    extra = {f for f in changed if f not in intended}
    check("only intended files changed", not extra, f"extra: {sorted(extra)}")
except Exception as e:  # noqa: BLE001
    print(f"WARN  git status unavailable: {e}")

print()
if failures:
    print(f"FAILED: {len(failures)} check(s): {failures}")
    sys.exit(1)
print("ALL v1.23.58 STRUCTURAL CHECKS PASSED")
