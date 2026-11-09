#!/usr/bin/env python3
"""verify_v1_23_39.py — structural verification of the v1.23.39
LATE-VERDICT WATCH release.

Owner report: "administration power er eigula akhono waiting ei thake" —
the Power screens' verdict froze because the observer DIED at 120 s
(withTimeoutOrNull cancelled the collect; audit M-26 painted an amber
verdict over a dead watcher). On an EMUI-managed kid phone the real
answer comes from the ~15-min heartbeat catch-up, long after 120 s.

This release ports the unshipped v1.23.32 power-console work onto the
v1.23.38 base, merged with the audit trains' semantics:
  - observer STAYS attached until terminal status or VM death (a late
    real result lands; 0->1->2 CAS ladder, terminal always wins);
  - 120-s amber INTERIM verdict with the target's last-check-in age
    (one-shot peekDeviceStatus — "asleep" vs "refusing");
  - stream death without verdict degrades to the same amber (audit M6);
  - one observer at a time (a fresh command retires the old watcher);
  - M-25 resultKey scoping + L-31 red-expired lock/PIN/wipe kept;
  - AdminHealthCard shows the TRANSLATED powerErr (powerErrText).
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

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 157", "versionCode = 157" in g)
check('versionName = "1.23.39"', 'versionName = "1.23.39"' in g)
check("changelog comment mentions the release",
      "v1.23.39 THE LATE-VERDICT WATCH" in g)
check("no stale 156 / 1.23.38 version pins",
      "versionCode = 156" not in g and 'versionName = "1.23.38"' not in g)

print("== 2. the watcher outlives the 120 s ==")
pv = read(f"{APP}/ui/power/PowerViewModel.kt")
check("pendingObserve field (one observer at a time)",
      "private var pendingObserve: Job? = null" in pv and
      "pendingObserve?.cancel()" in pv)
check("gate-scoped launch",
      "viewModelScope.launch(gate)" in pv)
check("the 120-s hard stop is GONE (no withTimeoutOrNull around the observer)",
      "withTimeoutOrNull(120_000L)" not in pv)
check("interim verdict fires at 120 s but does not end the watch",
      "delay(120_000L)" in pv)
check("state ladder 0 -> 1 -> 2 (terminal always wins)",
      "AtomicInteger(0)" in pv and
      "state.compareAndSet(0, 1)" in pv and
      "state.compareAndSet(0, 2) || state.compareAndSet(1, 2)" in pv)
check("stream-death fallback keeps the honest amber (audit M6)",
      "if (pendingObserve === gate && state.compareAndSet(0, 1))" in pv)
check("terminal paths cancel the gate (watch ends)",
      len(re.findall(r"^\s+gate\.cancel\(\)$", pv, re.M)) == 3)

print("== 3. the interim verdict is informative ==")
check("interimText parameter added to observeSignal",
      "interimText: String," in pv)
check("every command carries its own interim text (5 call sites)",
      pv.count("2+ min") == 5)
check("target's last-check-in age suffix (asleep vs refusing)",
      "private suspend fun probeTargetSeenSuffix(targetId: String): String" in pv and
      "peekDeviceStatus(targetId)" in pv)
check("check-in age wording present",
      "last check-in was" in pv and "has not checked in for" in pv)

print("== 4. audit-train semantics ride along ==")
check("M-25 resultKey scoping kept in every verdict",
      pv.count("resultKey = key") >= 6)
check("L-31 red-expired lock/PIN/wipe kept",
      "expiredIsWarning: Boolean = true" in pv and
      "isError = !expiredIsWarning" in pv and
      pv.count("expiredIsWarning = false") == 3)
check("M-08 atomic _ui.update kept (no raw _ui.value writes in the watcher)",
      "_ui.update { it.copy(" in pv)
check("old M-26 dead-observer shape is gone",
      "var terminal = false" not in pv and
      "this@withTimeoutOrNull.cancel()" not in pv)
check("dead kotlinx.coroutines.cancel import removed (was only used by the old shape)",
      "import kotlinx.coroutines.cancel" not in pv)
check("new imports present",
      "import kotlinx.coroutines.Job" in pv and
      "import kotlinx.coroutines.delay" in pv and
      "import java.util.concurrent.atomic.AtomicInteger" in pv)

print("== 5. AdminHealthCard speaks human ==")
pc = read(f"{APP}/ui/power/PowerConsoleScreen.kt")
check("powerErrText helper defined on the ViewModel",
      "fun powerErrText(dev: DeviceInfo?): String?" in pv)
check("both call sites pass the translated refusal",
      pc.count("AdminHealthCard(picked, viewModel.powerErrText(picked))") == 2)
check("card takes the powerErrText parameter",
      "private fun AdminHealthCard(picked: DeviceInfo?, powerErrText: String? = null)" in pc)
check("translated string with raw fallback",
      "${powerErrText ?: powerErr}" in pc)

print("== 6. changelog documents the release ==")
cl = read("docs/CHANGELOG.md")
check("v1.23.39 section present",
      "## v1.23.39 — THE LATE-VERDICT WATCH" in cl)
check("section sits above v1.23.38 (newest-first order)",
      cl.find("## v1.23.39") < cl.find("## v1.23.38"))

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
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{APP}/ui/power/PowerConsoleScreen.kt",
    "scripts/verify_v1_23_39.py",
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
    f"{APP}/ui/power/PowerViewModel.kt",
    f"{APP}/ui/power/PowerConsoleScreen.kt",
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
