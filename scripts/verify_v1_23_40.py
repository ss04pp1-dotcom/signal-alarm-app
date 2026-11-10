#!/usr/bin/env python3
"""verify_v1_23_40.py — structural verification of the v1.23.40 ONE-SHOT
WAKE NUDGE release (port of the unshipped v1.23.33 CLK-LX2 post-mortem
onto the v1.23.39 base).

The owner's serial reports this release answers:
  1. "onek shomoy por capture screenshot dile khub druto ashe kintu
     2nd bar ashe na" — the screenshot ceiling now runs a WAKE NUDGE
     ladder instead of giving up at 45 s, with per-round bounded doc
     reads and the observer left attached.
  2. "realtime failed" — the offer-publish retry is the 3-attempt
     ladder with the Firestore exception message in kidDiag, and all
     three pre-write-then-cancel failure paths cancel FIRST with the
     honest reason (the reason race is dead).
  3. "administration power er eigula akhono waiting ei thake" — the
     Power observer (already late-verdict since v1.23.39) now ALSO
     nudges: fresh wake pushes while non-terminal, bounded doc reads,
     honest final text.
"""
import re
import sys

FAILS = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        FAILS.append(name)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def brace_balance_ok(src):
    """Crude sanity: braces/parens/brackets balance outside comments+strings."""
    depth_b = depth_p = depth_s = 0
    in_line_comment = in_block_comment = in_string = in_char = False
    prev = ""
    for ch in src:
        if in_line_comment:
            if ch == "\n":
                in_line_comment = False
        elif in_block_comment:
            if prev == "*" and ch == "/":
                in_block_comment = False
        elif in_string:
            if ch == '"' and prev != "\\":
                in_string = False
        elif in_char:
            if ch == "'" and prev != "\\":
                in_char = False
        else:
            if prev == "/" and ch == "/":
                in_line_comment = True
            elif prev == "/" and ch == "*":
                in_block_comment = True
            elif ch == '"':
                in_string = True
            elif ch == "'":
                in_char = True
            elif ch == "{":
                depth_b += 1
            elif ch == "}":
                depth_b -= 1
            elif ch == "(":
                depth_p += 1
            elif ch == ")":
                depth_p -= 1
            elif ch == "[":
                depth_s += 1
            elif ch == "]":
                depth_s -= 1
        prev = ch
    return depth_b == 0 and depth_p == 0 and depth_s == 0


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 158", "versionCode = 158" in g)
check('versionName = "1.23.40"', 'versionName = "1.23.40"' in g)
check("changelog comment mentions the release",
      "v1.23.40 THE ONE-SHOT WAKE NUDGE LADDER" in g)
check("no stale 157 / 1.23.39 version pins",
      "versionCode = 157" not in g and 'versionName = "1.23.39"' not in g)

print("== 2. SignalType.wake_nudge (the wire value) ==")
st = read(f"{APP}/model/SignalType.kt")
check("enum value wake_nudge declared",
      re.search(r"^\s+wake_nudge,\s*$", st, re.M) is not None)
check("enum doc names the no-double-execution contract",
      "no double execution" in st and "wake_nudge" in st)
check("enum order: after admin_power, before account_link",
      st.index("admin_power,") < st.index("wake_nudge,") < st.index("account_link;"))
sig = read(f"{APP}/model/Signal.kt")
check('typeLabel maps wake_nudge -> "Wake nudge"',
      'SignalType.wake_nudge -> "Wake nudge"' in sig)

print("== 3. kid handler: the empty branch + delivered tail ==")
sh = read(f"{APP}/handler/SignalHandler.kt")
check("wake_nudge branch is deliberately empty",
      re.search(r"SignalType\.wake_nudge -> \{ /\* pure wake — see above \*/ \}", sh) is not None)
check("branch sits BEFORE the unknown-type else (no false unhandled_signal_type)",
      sh.index("SignalType.wake_nudge ->") < sh.index("unhandled_signal_type_"))

print("== 4. nudge constants ==")
ftc = read(f"{APP}/util/FileTransferConstants.kt")
check("NUDGE_INTERVAL_MS = 75_000L", "const val NUDGE_INTERVAL_MS = 75_000L" in ftc)
check("NUDGE_MAX_SENDS = 4", "const val NUDGE_MAX_SENDS = 4" in ftc)
check("constants documented (frozen-ROM gap)", "ONE-SHOT WAKE NUDGE" in ftc)

print("== 5. screenshot ceiling: the nudge ladder ==")
cap = read(f"{APP}/ui/sender/SenderCaptureController.kt")
check("FileTransfer imported", "import com.signal.receiver.util.FileTransfer" in cap)
check("ladder loop bound by NUDGE_MAX_SENDS",
      "nudges < FileTransfer.NUDGE_MAX_SENDS" in cap)
check("nudge send is a wake_nudge signal (no command)",
      'type = SignalType.wake_nudge' in cap)
check("progress text names the push count",
      "fresh wake push" in cap and "$nudges/" in cap)
check("per-round bounded one-shot read (starved-watch guard)",
      cap.count("readSignalResultOnce(signalId)") >= 3)
check("final verdict names the wake pushes + EMUI advice",
      "stayed silent through" in cap and "Manage manually" in cap)
check("old 45 s give-up text retired",
      "the receiver phone may be \" +\n                    \"offline or its app was closed" not in cap)

print("== 6. power observer: the nudge ladder on the late-verdict watch ==")
pv = read(f"{APP}/ui/power/PowerViewModel.kt")
check("FileTransfer imported", "import com.signal.receiver.util.FileTransfer" in pv)
check("ladder loop bound + terminal guard",
      "while (nudges < FileTransfer.NUDGE_MAX_SENDS && state.get() != 2)" in pv)
check("nudge send is a wake_nudge signal", 'type = SignalType.wake_nudge' in pv)
check("per-round bounded doc read lands verdicts through the CAS ladder",
      "readSignalResultOnce(signalId)" in pv and
      pv.count("state.compareAndSet(0, 2) || state.compareAndSet(1, 2)") >= 3)
check("final never-confirmed text is amber + names EMUI advice",
      "never confirmed" in pv and "Manage manually" in pv)
check("progress text names the push count", "fresh wake push" in pv)

print("== 7. realtime: offer-publish 3-attempt ladder ==")
rt = read(f"{APP}/realtime/RealtimeService.kt")
check("3-attempt loop", "for (attempt in 1..3)" in rt)
check("2 s / 4 s backoff", "delay(2_000L * attempt)" in rt)
check("kidDiag carries the Firestore exception message",
      "Firestore said: " in rt)
check("old one-retry text retired", "— one retry" not in rt)

print("== 8. realtime: the reason race is dead at all three sites ==")
offer = rt[rt.index("offer publish FAILED after 3 attempts"):]
check("offer path: cancel BEFORE the status write",
      offer.index('sessionScope.cancel("offer publish failed")') <
      offer.index('RealtimeSignaling.setStatus(sessionId, "failed")'))
dw = rt[rt.index("display would not light for control"):]
check("display-wake path: eScope fire-and-forget + cancel first",
      dw.index("eScope.launch") < dw.index('sessionScope.cancel("control display wake failed")') and
      dw.index("eScope.launch") < dw.index("sendControlError"))
wd = rt[rt.index("no answer read from the session doc within"):]
check("watchdog-C path: eScope fire-and-forget + cancel first",
      wd.index("eScope.launch") < wd.index('this@coroutineScope.cancel("no answer from owner (current engine)")'))
check("friendlyEndReason maps the honest offer failure",
      'raw == "offer publish failed" ->' in rt)

print("== 9. what v1.23.38/39 already shipped stays put ==")
ap = read(f"{APP}/admin/AdminPowers.kt")
check("keyguard read-back verdict still live (v1.23.38)",
      "biometricsAppliedDespiteRefusal" in ap)
check("late-verdict watch still live (v1.23.39)",
      "pendingObserve" in pv and "probeTargetSeenSuffix" in pv)

print("== 10. crude syntax sanity (brace/paren/bracket balance) ==")
for path in [
    f"{APP}/model/SignalType.kt",
    f"{APP}/model/Signal.kt",
    f"{APP}/handler/SignalHandler.kt",
    f"{APP}/util/FileTransferConstants.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/ui/sender/SenderCaptureController.kt",
    f"{APP}/ui/power/PowerViewModel.kt",
]:
    check(f"balanced: {path.split('/')[-1]}", brace_balance_ok(read(path)))

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS — v1.23.40 structure verified.")
