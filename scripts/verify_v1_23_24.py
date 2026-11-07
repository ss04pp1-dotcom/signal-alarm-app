#!/usr/bin/env python3
"""verify_v1_23_24.py — structural verification of the v1.23.24 REALTIME
ANSWER-DELIVERY HARDENING release (owner report: "Real time er shob kisu
line by line dekho.... Akhon kaj korse na" — the 2026-11-07 CLK-LX2
failures).

Forensics: both field screenshots showed kidDiag FROZEN at its very first
line ("turn: available (relay possible)") while the kid had gathered 18
TURN relay candidates and the owner 6 — the kid never applied the owner's
answer, then each side died on its own watchdog with a misleading verdict.
Line-by-line review + a live Firestore-emulator run of the exact doc
sequence proved the rules innocent; the two real gaps were (1) the listen
stream being the answer's only delivery path (it can stall silently) and
(2) the SDP publish writes discarding their Result.

ZERO wire / rules / manifest / Worker changes; both flavors.
"""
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
check("versionCode = 140", "versionCode = 140" in g)
check('versionName = "1.23.24"', 'versionName = "1.23.24"' in g)
check("changelog comment names the release + the owner report",
      "v1.23.24 REALTIME ANSWER-DELIVERY HARDENING" in g and
      "Akhon kaj" in g)
check("no stale 139 / 1.23.23 version pins",
      "versionCode = 139" not in g and 'versionName = "1.23.23"' not in g)

print("== 2. RealtimeSignaling — the one-shot doc read (polling primitive) ==")
sig = read(f"{APP}/realtime/RealtimeSignaling.kt")
check("readSession exists with the why-this-exists doc",
      "suspend fun readSession(sessionId: String): RtSession?" in sig and
      "polling" in sig and "safety net" in sig.lower())
check("readSession maps through the SHARED toRtSession (no second mapping)",
      sig.count("toRtSession()") == 3 and
      "private fun com.google.firebase.firestore.DocumentSnapshot.toRtSession()" in sig)
check("readSession returns null on a missing doc (session ended + deleted)",
      "if (snap.exists()) snap.toRtSession() else null" in sig)
check("the live observer now feeds through the same mapper",
      "trySend(snapshot.toRtSession())" in sig)

print("== 3. RealtimeService — kid-side consume + poller + honest offer ==")
svc = read(f"{APP}/realtime/RealtimeService.kt")
check("consumeSessionSnapshot extracted (shared by listener + poller)",
      "fun consumeSessionSnapshot(session: RtSession)" in svc and
      "consumeSessionSnapshot(session)" in svc and
      "consumeSessionSnapshot(snap)" in svc)
check("A3 poller exists with the 5 s / 15 s cadence",
      "ANSWER POLLING SAFETY NET" in svc and
      "delay(if (lastAppliedAnswer.get() == null) 5_000L else 15_000L)" in svc)
check("poller feeds the SAME consume path (not a divergent one)",
      svc.count("RealtimeSignaling.readSession(sessionId)") == 1)
check("answer apply is now synchronized (listener + poller are 2 coroutines)",
      "synchronized(lastAppliedAnswer)" in svc)
check("ANSWER RECEIPT diag line present",
      'diag("answer received — negotiating ICE")' in svc)
check("offer publish is honest now (retry + diag + honest end)",
      "offer publish failed " in svc and
      "offer publish FAILED — this phone could not " in svc and
      'sessionScope.cancel("offer publish failed")' in svc)
check("the old silent single-line offer publish is gone",
      "eScope.launch { RealtimeSignaling.publishOffer(sessionId, sdp) }" not in svc)
check("terminal-status cancel preserved inside the consume fun",
      'sessionScope.cancel("session ended by status")' in svc)

print("== 4. RealtimeClient — owner-side consume + poller + honest answer ==")
cli = read(f"{APP}/realtime/RealtimeClient.kt")
check("consumeSnapshot extracted (suspend local fun, shared path)",
      "suspend fun consumeSnapshot(session: RtSession)" in cli and
      "consumeSnapshot(session)" in cli and
      "consumeSnapshot(it)" in cli)
check("single-flight offer apply via Mutex (withLock, suspend-safe)",
      "val offerMutex = Mutex()" in cli and
      "offerMutex.withLock {" in cli and
      "import kotlinx.coroutines.sync.Mutex" in cli and
      "import kotlinx.coroutines.sync.withLock" in cli)
check("OFFER POLLING SAFETY NET with the mirror cadence",
      "OFFER POLLING SAFETY NET" in cli and
      "delay(if (answeredOffer == null) 5_000L else 15_000L)" in cli)
check("answer publish is honest now (retry + fail naming THIS phone)",
      "answer publish failed " in cli and
      "Could not deliver the connection " in cli and
      "a network " in cli and "problem on THIS phone. Try again." in cli)
check("the old discarded-Result answer publish is gone",
      cli.count("RealtimeSignaling.publishAnswer(") == 2)
check("terminal/stop handling + stopReason autopsy text intact in the consume",
      "The other phone ended the session." in cli and
      "Reason: \").append(why)" in cli)
check("kid-candidate apply logic unchanged inside the consume (both guards)",
      "if (p != null && remoteDescriptionSet && appliedCandidates.add(c))" in cli and
      "else if (p != null && !remoteDescriptionSet)" in cli)

print("== 5. untouched surfaces (regression pins) ==")
check("RT watchdog constants unchanged",
      "RT_CONNECT_TIMEOUT_MS = 35_000L" in read(f"{APP}/util/Constants.kt") and
      "RT_ANSWER_TIMEOUT_MS = 40_000L" in read(f"{APP}/util/Constants.kt") and
      "RT_DIRECT_GIVEUP_MS = 15_000L" in read(f"{APP}/util/Constants.kt"))
check("relay retry ladder intact (claim + proactive watchdog E)",
      "claimRelayRetry()" in svc and
      "no connection \" + (Constants.RT_DIRECT_GIVEUP_MS / 1000)" in svc)
check("TURN self-healing (v1.23.17) intact",
      "TurnCredentials.invalidate(applicationContext)" in svc and
      "TurnCredentials.invalidate(context)" in cli)
check("no rules change (still kid-aware-7)",
      "RULES_VERSION: kid-aware-7" in read("firestore-rules/firestore.rules"))
check("Worker untouched this release",
      "v1.23.24" not in read("cloudflare-backend/src/worker.js"))

print("== 6. rules regression test (the answer path, permanent) ==")
t = read("firestore-rules/tests/rt-answer-path.test.js")
check("test file exists with the full sequence",
      "realtime session signaling sequence" in t and
      "answerSdp" in t and "listenerSawAnswer" in t)
check("foreign-kid lockout asserted too",
      "foreign kid stays locked out" in t)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s): {FAILS}")
    sys.exit(1)
print("ALL PASS")
