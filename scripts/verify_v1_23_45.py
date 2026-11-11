#!/usr/bin/env python3
"""verify_v1_23_45.py — structural verification of the v1.23.45
REPORT-ONLY NINE release: every deferred item of the v1.23.43 all-situations
realtime audit, implemented (R-1..R-9)."""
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


def code_occurrences(src, needle):
    """Lines containing needle OUTSIDE comments (// or * or /* leaders)."""
    hits = []
    for line in src.splitlines():
        stripped = line.strip()
        if stripped.startswith("//") or stripped.startswith("*") or \
                stripped.startswith("/*"):
            continue
        if needle in line:
            hits.append(line)
    return hits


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

print("== 1. version + changelog ==")
g = read("app/build.gradle.kts")
check("versionCode = 163", "versionCode = 163" in g)
check('versionName = "1.23.45"', 'versionName = "1.23.45"' in g)
check("no stale 162 / 1.23.44 pins",
      "versionCode = 162" not in g and 'versionName = "1.23.44"' not in g)
ch = read("docs/CHANGELOG.md")
check("CHANGELOG has the v1.23.45 entry",
      "## v1.23.45 — THE REPORT-ONLY NINE" in ch)
check("CHANGELOG entry sits ABOVE the v1.23.44 trio entry",
      ch.index("## v1.23.45 —") < ch.index("## v1.23.44 — THE TRIO AUDIT"))
for bullet in ("R-1 — the ownerIce publish ladder",
               "R-2 — old-kid answer-receipt fallback",
               "R-3 — the terminal-doc snapshot race",
               "R-4 — control commands are exactly-once",
               "R-5 — screen-session uplink telemetry",
               "R-6 — the 24 h TTL no longer trusts the kid's clock",
               "R-7 — a mid-dispatch process death",
               "R-8 — the FcmService main-thread",
               "R-9 — the realtime teardown LIVE-active"):
    check(f"CHANGELOG bullet: {bullet.split(' — ')[0]}", bullet in ch)
check("CHANGELOG references this verify script",
      "scripts/verify_v1_23_45.py" in ch)

print("== 2. R-1: the ownerIce publish ladder (RealtimeClient) ==")
rc = read(f"{APP}/realtime/RealtimeClient.kt")
check("3-attempt ladder in its own coroutine",
      "scope.launch" in rc and "var shareAttempt = 0" in rc and
      "while (shareAttempt < 3)" in rc)
check("2 s/4 s backoff between attempts",
      "delay(2_000L * shareAttempt)" in rc)
check("channel KICK between timed-out attempts",
      "RealtimeSignaling.isRpcTimeout(res)" in rc and
      "RealtimeSignaling.kickChannel()" in rc)
check("honest 3/3 failure log",
      "ownerIce share failed after 3 attempts" in rc)
check("the old one-shot fire-and-forget is gone",
      'runCatching { RealtimeSignaling.setOwnerIce(sessionId, json) }\n'
      '                            .onFailure' not in rc)

print("== 3. R-2: old-kid answer-receipt fallback markers ==")
check("latch accepts the pre-v1.23.26 post-answer diag lines",
      'd.contains("answer received")' in rc and
      'd.contains("after the answer")' in rc and
      'd.contains("attempt 2 started")' in rc and
      'd.contains("selected pair")' in rc)
check("fallback markers gated on !kidSawAnswerEver",
      "if (!kidSawAnswerEver) {" in rc)

print("== 4. R-3: terminal-doc snapshot race, both sides ==")
check("owner poll: tri-state read, ONLY confirmed Missing ends the session",
      "RealtimeSignaling.readSessionDocStatus(sessionId)" in rc and
      "SessionDocStatus.Missing" in rc and
      "session doc vanished without a terminal snapshot" in rc)
check("owner belt only after we had SEEN the doc once",
      "if (lastSession != null) {" in rc)
rs = read(f"{APP}/realtime/RealtimeService.kt")
check("kid: one-beat grace between terminal write and delete",
      "RealtimeSignaling.endSession(sessionId, \"stop\", endReason.get())" in rs and
      "delay(Realtime.RT_TERMINAL_SNAPSHOT_GRACE_MS)" in rs)
check("the grace runs inside the NonCancellable block (survives cancel)",
      rs.index("NonCancellable") < rs.index("delay(Realtime.RT_TERMINAL_SNAPSHOT_GRACE_MS)") <
      rs.index("deleteSession"))
rcon = read(f"{APP}/util/RealtimeConstants.kt")
check("RT_TERMINAL_SNAPSHOT_GRACE_MS = 1.5 s",
      "RT_TERMINAL_SNAPSHOT_GRACE_MS = 1_500L" in rcon)

print("== 5. R-4: control commands exactly-once (kid + owner) ==")
check("owner: bounded ackedSeqs memory",
      "ackedSeqs" in rc and "duplicate ctl ack seq=$seq — dropped" in rc)
check("owner: seq 0 (bad_message refusals) stays exempt",
      "if (seq != 0L) {" in rc)
check("kid: per-session cmdAckMemory re-acks the stored outcome",
      "cmdAckMemory" in rs and
      "duplicate control seq=${cmd.seq} — re-acking the stored" in rs and
      "eng.sendControlText(priorAck)" in rs)
check("kid: every ack site records into the memory first",
      rs.count("synchronized(cmdAckMemory) { cmdAckMemory[cmd.seq] = ") >= 3)

print("== 6. R-5: screen-session uplink telemetry ==")
check("kid pump counts frames/bytes/drops",
      "framesSent++" in rs and "framesDropped++" in rs and
      "bytesSent += bytes.size" in rs)
check("telemetry rides kidDiag at RT_UPLINK_DIAG_MS",
      "Realtime.RT_UPLINK_DIAG_MS" in rs and
      "uplink: $framesSent frames sent (" in rs)
check("RT_UPLINK_DIAG_MS = 15 s",
      "RT_UPLINK_DIAG_MS = 15_000L" in rcon)

print("== 7. R-6: clock-skew-safe 24 h TTL ==")
sc = read(f"{APP}/util/SignalClock.kt")
check("SignalClock: server-time anchor + monotonic extrapolation",
      "fun onServerTime(serverMs: Long)" in sc and "fun nowMs(): Long" in sc)
fcm = read(f"{APP}/firebase/FcmService.kt")
check("FCM path: every push re-anchors the clock",
      "SignalClock.onServerTime(message.sentTime)" in fcm)
check("FCM path: expiry compares createdAt vs the SERVER's sentTime",
      "message.sentTime - signal.createdAt > Constants.SIGNAL_TTL_MS" in fcm)
check("FCM path: sentTime<=0 falls back to the anchor estimate",
      "SignalClock.nowMs() - signal.createdAt > Constants.SIGNAL_TTL_MS" in fcm)
sl = read(f"{APP}/firebase/SignalsListener.kt")
check("doc paths: isExpiredSkewSafe at BOTH delivery sites",
      sl.count("isExpiredSkewSafe(signal)") == 2)
check("doc paths: verdict uses SignalClock.nowMs()",
      "SignalClock.nowMs() - signal.createdAt >" in sl)
check("no delivery path still trusts signal.isExpired() as CODE",
      not code_occurrences(sl, "signal.isExpired()") and
      not code_occurrences(fcm, "signal.isExpired()"))

print("== 8. R-7: two-phase dedupe (markInProgress / confirmProcessed) ==")
con = read(f"{APP}/util/Constants.kt")
check("DEDUP_IN_PROGRESS_GRACE_MS = 90 s",
      "DEDUP_IN_PROGRESS_GRACE_MS = 90 * 1000L" in con)
pss = read(f"{APP}/storage/ProcessedSignalsStore.kt")
check("Entry carries confirmed (default true = old-file compat)",
      "val confirmed: Boolean = true" in pss)
check("markInProgress: unconfirmed entries block only for the grace",
      "markInProgress(signalId: String): Boolean" in pss and
      "Constants.DEDUP_IN_PROGRESS_GRACE_MS" in pss)
check("markInProgress: past-grace unconfirmed entry re-arms",
      "entries.remove(existing)" in pss and
      "confirmed = false" in pss)
check("confirmProcessed latches the full window on completion",
      "confirmProcessed(signalId: String)" in pss and
      "existing.copy(ts = now, confirmed = true)" in pss)
sh = read(f"{APP}/handler/SignalHandler.kt")
check("handle() opens with markInProgress",
      "processed.markInProgress(signal.signalId)" in sh)
check("handle() confirms after the crash-guarded dispatch",
      "processed.confirmProcessed(signal.signalId)" in sh and
      sh.index("dispatchSignal(app, context, signal)") <
      sh.index("processed.confirmProcessed(signal.signalId)"))
check("cancellation rethrows WITHOUT confirming (grace re-fire)",
      re.search(r"catch \(ce: kotlinx\.coroutines\.CancellationException\) \{[^}]*"
                r"rethrow WITHOUT confirming[^}]*throw ce", sh) is not None)
check("the old one-shot markProcessed call is gone",
      "markProcessed(signal" not in sh and "fun markProcessed" not in pss)

print("== 9. R-8: FcmService main-thread singleton touch removed ==")
check('no "touch singletons early" CODE line left (the phrase survives only in the R-8 comment)',
      not code_occurrences(fcm, "touch singletons early") and
      not code_occurrences(fcm, "app.alarmEngine"))

print("== 10. R-9: realtime teardown LIVE-active mirror guard ==")
rar = read(f"{APP}/realtime/RtAudioRoute.kt")
check("RtAudioRoute.liveSessionActive flag",
      "@Volatile var liveSessionActive: Boolean = false" in rar)
check("realtime teardown defers restore while LIVE is up",
      "if (!RtAudioRoute.liveSessionActive)" in rc and
      "audio route left in place — a LIVE session is still playing" in rc)
lae = read(f"{APP}/ui/sender/SenderLiveAudioEngine.kt")
check("LIVE engine sets the flag for its track's lifetime",
      "RtAudioRoute.liveSessionActive = true" in lae and
      "RtAudioRoute.liveSessionActive = false" in lae)
check("flag cleared BEFORE the restore decision in stop()",
      lae.index("RtAudioRoute.liveSessionActive = false") <
      lae.index("if (!realtimeOwnsRoute()) RtAudioRoute.restore(appContext)"))

print("== 11. version branding: the WIP comments say v1.23.45 ==")
for path in [
    f"{APP}/firebase/FcmService.kt",
    f"{APP}/firebase/SignalsListener.kt",
    f"{APP}/realtime/RealtimeClient.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/realtime/RtAudioRoute.kt",
    f"{APP}/ui/sender/SenderLiveAudioEngine.kt",
    f"{APP}/util/RealtimeConstants.kt",
    f"{APP}/util/SignalClock.kt",
    f"{APP}/util/Constants.kt",
    f"{APP}/storage/ProcessedSignalsStore.kt",
    f"{APP}/handler/SignalHandler.kt",
]:
    src = read(path)
    check(f"no stale v1.23.44 comment in {path.split('/')[-1]}",
          "v1.23.44" not in src)

print("== 12. crude syntax sanity (brace/paren/bracket balance) ==")
for path in [
    f"{APP}/firebase/FcmService.kt",
    f"{APP}/firebase/SignalsListener.kt",
    f"{APP}/realtime/RealtimeClient.kt",
    f"{APP}/realtime/RealtimeService.kt",
    f"{APP}/realtime/RtAudioRoute.kt",
    f"{APP}/ui/sender/SenderLiveAudioEngine.kt",
    f"{APP}/util/RealtimeConstants.kt",
    f"{APP}/util/SignalClock.kt",
    f"{APP}/util/Constants.kt",
    f"{APP}/storage/ProcessedSignalsStore.kt",
    f"{APP}/handler/SignalHandler.kt",
]:
    check(f"balanced: {path.split('/')[-1]}", brace_balance_ok(read(path)))

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL PASS — v1.23.45 structure verified.")
