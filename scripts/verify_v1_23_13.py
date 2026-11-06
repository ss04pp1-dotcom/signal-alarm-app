#!/usr/bin/env python3
"""v1.23.13 structural verifier — OWNER-SIDE MID-STREAM LINK-LOSS WATCHDOG.

Owner request (2026-11-06, Banglish): "Koro.. Ar realtime er shob kisu thik
ase naki dekhio" — a from-scratch re-read of the whole realtime subsystem
after v1.23.12. Verdict: everything v1.23.12 shipped is sound (verified
file by file), but the re-audit surfaced ONE real gap this release closes:

  THE GAP — the owner's realtime card could lie "live" forever.
  Every owner-side watchdog is a START-of-stream check: no-frames and
  screen-frames retire at the FIRST frame, the connect deadline is
  cancelled at CONNECTED, the net monitor only REPORTS. And a FAILED pc
  event arriving AFTER a real connect fell through the (!gotRtt)
  relay-retry branch with no other branch — a silent no-op. So when the
  kid phone died mid-stream (EMUI battery-manager kill, app swiped away,
  plane mode) it could never write the terminal session status, no relay
  retry was coming, and the owner's card sat on "Direct connection live"
  over a dead link — silent audio / a frozen frame — until the user tapped
  STOP. The kid's 10-minute cap bounded the KID side only.

  THE FIX — armLinkLossDeadline() in RealtimeClient: every post-connect
  DISCONNECTED/FAILED arms a 45 s grace (RT_LINK_LOSS_GRACE_MS — above
  ICE consent expiry ~30 s and the relay-retry rebuild, far below the
  kid's 10-min cap); the next CONNECTED cancels it (self-heal after a
  WiFi hand-off, or the kid's relay retry made it through — the rebuild
  path cancels it too); if it fires on a still-dead link the session ends
  HONESTLY (fail() -> phase "failed" with the real cause + doc status).

Also verified here: the v1.23.12 realtime fixes (H1 live-chunk channel
hop, H2 zombie-mic guards, 13 @Volatile fields, 14 observer re-attach)
are all still intact after this change.

Run from the repo root: python3 scripts/verify_v1_23_13.py
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(name: str, ok: bool, detail: str = "") -> None:
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        FAILURES.append(name)


def read(p: str) -> str:
    return (ROOT / p).read_text(encoding="utf-8")


print("== 1. version bump ==")
bg = read("app/build.gradle.kts")
check("versionCode 129", "versionCode = 129" in bg)
check('versionName "1.23.13"', 'versionName = "1.23.13"' in bg)

print("== 2. the constant (Constants.kt) ==")
cx = read("app/src/main/java/com/signal/receiver/util/Constants.kt")
check(
    "RT_LINK_LOSS_GRACE_MS = 45_000L declared with rationale",
    "const val RT_LINK_LOSS_GRACE_MS = 45_000L" in cx
    and "owner-side MID-STREAM link-loss grace" in cx,
)

print("== 3. the watchdog (RealtimeClient.kt) ==")
rc = read("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt")
check(
    "wasConnected flag (@Volatile, set at CONNECTED)",
    "@Volatile private var wasConnected = false" in rc
    and "CONNECTED -> {\n                        wasConnected = true" in rc,
)
check(
    "linkLossDeadline field @Volatile",
    "@Volatile private var linkLossDeadline: Job? = null" in rc,
)
check(
    "armLinkLossDeadline() defined with the honest-fail body",
    "private fun armLinkLossDeadline()" in rc
    and "Constants.RT_LINK_LOSS_GRACE_MS" in rc
    and "The direct connection was lost mid-stream" in rc,
)
check(
    "timer body re-checks CONNECTED before failing (heal race belt)",
    "if (pc?.connectionState() == PeerConnection.PeerConnectionState.CONNECTED) {\n                return@launch\n            }" in rc,
)
check(
    "FAILED post-connect arms the grace (else-if branch)",
    "} else if (!stopped && wasConnected) {" in rc
    and "armLinkLossDeadline()" in rc,
)
check(
    "DISCONNECTED post-connect arms the grace (new case)",
    "PeerConnection.PeerConnectionState.DISCONNECTED -> {" in rc
    and "if (!stopped && wasConnected) armLinkLossDeadline()" in rc,
)
check(
    "CONNECTED cancels the loss timer",
    "linkLossDeadline?.cancel()\n                        connectDeadline?.cancel()" in rc,
)
check(
    "relay-retry rebuild cancels the loss timer",
    "linkLossDeadline?.cancel()\n                pc?.let { old ->" in rc,
)
check(
    "teardown cancels + nulls the loss timer",
    "linkLossDeadline?.cancel()\n        linkLossDeadline = null" in rc,
)
check(
    "pre-connect FAILED branch untouched (relay-retry wait)",
    'listener?.onPhase(\n                                "negotiating",\n                                "Direct link blocked — waiting for the other phone "' in rc
    and rc.count("scheduleConnectDeadline()") >= 3,
)

print("== 4. v1.23.12 realtime fixes still intact (regression) ==")
sv = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
re_ = read("app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt")
rs = read("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt")
check(
    "H1: live chunk channel hop still in place",
    "Channel<Triple<Int, String, String>>" in sv
    and "ConcurrentHashMap.newKeySet()" in sv
    and "if (!_ui.value.live.active) return" in sv,
)
check(
    "H2: engine stopped-guard still in place",
    "if (stopped) return\n            when (newState)" in re_,
)
check(
    "H2: service liveness check still in place",
    "sessionScope.isActive &&\n                                        canRelayNow(retryServers) && claimRelayRetry()" in rs,
)
check(
    "13: @Volatile fields still in place",
    "@Volatile private var dataChannel: DataChannel? = null" in rc
    and "@Volatile private var controlChannel: DataChannel? = null" in rc,
)
check(
    "14: observer re-attach loops still in place",
    rc.count("observerLosses") >= 4 and rs.count("observerLosses") >= 2,
)

print("== 5. structure ==")
for name in ["RealtimeClient.kt", "Constants.kt"]:
    path = ROOT / f"app/src/main/java/com/signal/receiver/realtime/{name}"
    if name == "Constants.kt":
        path = ROOT / "app/src/main/java/com/signal/receiver/util/Constants.kt"
    src = path.read_text(encoding="utf-8")
    stripped = re.sub(r"//[^\n]*", "", re.sub(r"/\*.*?\*/", "", src, flags=re.S))
    bal = stripped.count("{") - stripped.count("}")
    par = stripped.count("(") - stripped.count(")")
    check(f"{name} braces balanced", bal == 0 and par == 0, f"braces {bal:+d} parens {par:+d}")

print("== 6. git tree clean of stray edits ==")
st = subprocess.run(
    ["git", "status", "--porcelain"], cwd=ROOT, capture_output=True, text=True
).stdout.splitlines()
changed = {ln[3:] for ln in st if len(ln) > 3}
expected = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/util/Constants.kt",
    "scripts/verify_v1_23_13.py",
    "README.md",
}
unexpected = changed - expected - {"scripts/check_apk_v1_23_12.py"}
check(
    "only the intended files changed (README may pend)",
    len(unexpected) == 0,
    f"unexpected: {sorted(unexpected)}",
)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {FAILURES}")
    sys.exit(1)
print("ALL CHECKS PASS ✔")
