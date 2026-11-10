#!/usr/bin/env python3
"""verify_v1_23_41.py — structural verification of the v1.23.41 KID-PROGRESS
DEADLINE release (the CLK-LX2 stall train, part 3).

The owner's 2026-11-10 report this release answers (on v1.23.40):
  1. "realtime bar bar failed kore" — the owner's 35 s connect deadline
     re-armed ONLY on a new offer, so a kid alive-and-grinding through its
     ladders (offer publish 3x ≈ 30 s + the relay rebuild) was killed
     mid-rescue as "network is blocking". Now every kidDiag change /
     kidCandidates growth is a LIVENESS PROOF that extends the deadline
     (max 3 extensions), the kid's offer ladder writes a per-attempt
     heartbeat diag, the A3 channel kick repeats (max 3), and the owner's
     answer ladder re-arms per attempt so the deadline never fires
     mid-ladder.
  2. "Direct connection hossei na... shudhu relay diye hoy" — a session
     carried by the TURN relay no longer calls itself "Direct connection
     live" (the honest path verdict names the relay and says it works).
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
check("versionCode = 159", "versionCode = 159" in g)
check('versionName = "1.23.41"', 'versionName = "1.23.41"' in g)
check("changelog comment mentions the release",
      "v1.23.41 THE KID-PROGRESS DEADLINE" in g)
check("no stale 158 / 1.23.40 version pins",
      "versionCode = 158" not in g and 'versionName = "1.23.40"' not in g)

print("== 2. owner: kid-progress deadline extension (RealtimeClient) ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("kidProgressMark field declared",
      re.search(r"@Volatile private var kidProgressMark: String = \"\"", rc) is not None)
check("deadlineExtensions counter declared",
      "private val deadlineExtensions = java.util.concurrent.atomic.AtomicInteger(0)" in rc)
check("extension budget = 3",
      "private val deadlineMaxExtensions = 3" in rc)
check("progress fingerprint = kidDiag + candidate count",
      '(session.kidDiag ?: "") + "#" + session.kidCandidates.size' in rc)
check("re-arm gated on having ANSWERED (wake budget owns the pre-offer wait)",
      "if (answeredOffer != null && !stopped && !gotRtt)" in rc)
check("extension is bounded",
      "deadlineExtensions.incrementAndGet() <= deadlineMaxExtensions" in rc)

print("== 3. owner: generation-guarded deadline (no stale timer can kill a live session) ==")
check("deadlineGen declared",
      "private val deadlineGen = java.util.concurrent.atomic.AtomicInteger(0)" in rc)
check("scheduleConnectDeadline captures its generation",
      "val gen = deadlineGen.incrementAndGet()" in rc)
check("scheduled body stands down when superseded",
      "if (gen != deadlineGen.get()) return@launch" in rc)
check("cancelConnectDeadline bumps the generation",
      re.search(r"private fun cancelConnectDeadline\(\) \{\s*"
                r"deadlineGen\.incrementAndGet\(\)", rc) is not None)
check("CONNECTED uses the gen-bumped cancel",
      "cancelConnectDeadline()" in rc and
      rc.count("cancelConnectDeadline()") >= 3)
check("teardown retires every armed deadline",
      rc.index("cancelConnectDeadline()", rc.index("private fun teardown()")) > 0)
sched_at = rc.index("private fun scheduleConnectDeadline()")
cancel_at = rc.index("private fun cancelConnectDeadline()")
check("old bare cancel at CONNECTED/teardown retired (cancels live ONLY in the two helpers)",
      rc.count("connectDeadline?.cancel()") == 2 and
      rc.count("connectDeadline?.cancel()", sched_at, cancel_at) == 1 and
      rc.count("connectDeadline?.cancel()", cancel_at) == 1)

print("== 4. owner: answer-publish ladder re-arms per attempt ==")
ladder = rc[rc.index("answer publish attempt \""):]
check("ladder re-arms the deadline between attempts",
      "scheduleConnectDeadline()" in ladder[:2000])

print("== 5. kid: offer-publish ladder heartbeat (RealtimeService) ==")
rt = read(f"{APP}/realtime/RealtimeService.kt")
check("per-attempt heartbeat diag",
      'diag(' in rt and
      '"offer publish attempt $attempt/3 failed "' in rt)
check("heartbeat names the Firestore exception",
      "Firestore said: $lastErr) — retrying" in rt)
check("heartbeat only between attempts (not after the last)",
      rt.count('if (attempt < 3) {\n                                    diag(') >= 1)
check("3-attempt ladder still 3x with 2 s / 4 s backoff",
      "for (attempt in 1..3)" in rt and "delay(2_000L * attempt)" in rt)

print("== 6. kid: repeatable A3 channel kick ==")
check("kick counter is an AtomicInteger (no longer one-shot)",
      "val readStallKicked = java.util.concurrent.atomic.AtomicInteger(0)" in rt and
      "AtomicBoolean(false)\n            launch" not in rt)
check("re-kick at every 3rd consecutive dead read",
      "(readStreak - 2) % 3 == 0" in rt)
check("kicks bounded at 3 per session",
      "readStallKicked.incrementAndGet() <= 3" in rt)
check("kick still gated on the answer being outstanding",
      "if (answerOutstanding && readStreak >= 2 &&" in rt)

print("== 7. honest path text (SenderRealtimeController) ==")
sc = read(f"{APP}/ui/sender/SenderRealtimeController.kt")
check("neutral live text (verdict lands with the pair info)",
      'statusText = "Connection live — this is REALTIME ($label)."' in sc)
check("relay session names itself a relay",
      "Relay connection live" in sc)
check("relay text says everything still works",
      "everything still works" in sc)
check("direct verdict keeps its old text",
      sc.count('"Direct connection live — this is REALTIME ($label)."') == 1)
check("path verdict derives from the pair info",
      'val relayed = info.contains("relay")' in sc)
check("unconditional 'Direct...' + 'Path:' combo retired",
      '"Direct connection live — this is REALTIME ($label). Path: $info"' not in sc)

print("== 8. v1.23.40 invariants that must survive ==")
offer = rt[rt.index("offer publish FAILED after 3 attempts"):]
check("offer path still cancels BEFORE the status write",
      offer.index('sessionScope.cancel("offer publish failed")') <
      offer.index('RealtimeSignaling.setStatus(sessionId, "failed")'))
check("final offer diag still carries the Firestore exception",
      "Firestore said: " in offer)
check("old one-retry text still retired", "— one retry" not in rt)
check("reason-race watchdog-C fix still in place",
      "no answer read from the session doc within" in rt and
      'this@coroutineScope.cancel("no answer from owner (current engine)")' in rt)
st = read(f"{APP}/model/SignalType.kt")
check("wake_nudge wire value still declared (v1.23.40)",
      re.search(r"^\s+wake_nudge,\s*$", st, re.M) is not None)
check("RPC bound still 8 s (v1.23.34)",
      "RPC_BOUND_MS = 8_000L" in read(f"{APP}/realtime/RealtimeSignaling.kt"))

print("== 9. crude syntax sanity (brace/paren/bracket balance) ==")
for path in [
    f"{APP}/realtime/RealtimeClient.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/ui/sender/SenderRealtimeController.kt",
]:
    check(f"balanced: {path.split('/')[-1]}", brace_balance_ok(read(path)))

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS — v1.23.41 structure verified.")
