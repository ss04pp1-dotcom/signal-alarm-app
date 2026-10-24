#!/usr/bin/env python3
"""v1.21.11 pre-flight checks — REALTIME connection + signal receive/send
precision audit (user: "Ami bolsi real time connection... Tarpore signal
receive send shob akdom nikhut vabe porjobekhon koro dekho ki hoy").

Scope: the FULL real-time connection chain traced line by line —
owner rtSetupOk -> sendSignal -> dual push backends -> FCM -> FcmService /
SignalsListener / catchUp -> SignalHandler rt_* -> HiddenCameraActivity
trampoline -> RealtimeService -> RealtimeEngine -> RealtimeSignaling doc ->
RealtimeClient answer -> ICE/relay ladder -> teardown — plus the generic
signal receive/send path (every SignalType) on both phones and both
backends (Worker /api/send, Vercel /api/send).

Findings fixed in this release (B1-B4):
  B1. RealtimeClient candidate fast-path captured `pc` on the collector
      thread and called addIceCandidate inside a LATER executor task — a
      relay-retry rebuild queued in between disposed the captured peer:
      use-after-free native crash risk no runCatching can catch (the
      audit-D class, in the one candidate path it missed). FIX: identity
      check `pc === p` inside the task.
  B2. ASYMMETRIC TURN GAP: ownerIce (v1.15.1) only covers "kid's network
      blocks /api/turn". The reverse (OWNER blocked) made the owner
      answer relay=0, so relay-only paths could never pair. FIX: kidIce —
      the kid publishes its own credential JSON to the session doc; the
      owner uses it when its own fetch came up empty.
  B3. RealtimeClient.start attached the session-doc observer SEQUENTIALLY
      AFTER the TURN fetch (cold miss ~13.6 s): the kid's offer sat
      unseen, the UI stayed "waiting", the cold-wake loop burned pushes.
      FIX: observer attaches immediately; the fetch runs concurrently and
      only the ANSWER waits for it (credsJob.join(), bounded).
  B4. sendSignal awaited the primary push trigger (5 s + 5 s) BEFORE
      launching the backup — a blackholed Worker endpoint burned the
      whole 10 s caller budget and rtSetupOk could cancel the send before
      the backup fired (doc written, kid woke, owner UI said "network
      problem"). FIX: backup fires immediately in parallel; primary keeps
      being awaited but with 3 s / 3 s timeouts.

Also verified CLEAN in this audit (no action): FcmService (defensive
parse, expired drop, terminal-status guard); SignalsListener (first-
snapshot skip, seenIds ring, terminal filter, account_link guard, denied
backoff, tri-state rt_ catch-up skip); SignalHandler rt_ branch (tri-state
staleness, permission gates, trampoline routing); RealtimeService
(duplicate-wake guard, generation-guarded finally, candidate batching,
generational answer watchdog, proactive relay claim, 10-min cap,
stale-stop guard); the kid-side finally's status=stop + deleteSession
writes in a CANCELLED coroutine — verified correct because Firestore
mutations are enqueued EAGERLY (the fire-and-forget write lands even
though .await() throws CancellationException); RealtimeEngine (full-FOV
exact-4:3 capture, camera events, REE guards, backpressure, camswap);
RealtimeClient watchdogs (connect deadline, dc-open, no-frames,
screen-frames, pong); dual-backend push (auth-gated, honest 'pushed',
dead-token self-heal); WAKE STEALTH (realtime path = PARTIAL wake lock
only, no setTurnScreenOn anywhere in it — the screen never lights).
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP = ROOT / "app" / "src" / "main" / "java" / "com" / "signal" / "receiver"

results = []


def check(name, ok, detail=""):
    results.append((ok, name, detail))
    print(("  OK " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""))


def has(path, needle):
    return needle in path.read_text(encoding="utf-8")


def count(path, needle):
    return path.read_text(encoding="utf-8").count(needle)


rt_signaling = APP / "realtime" / "RealtimeSignaling.kt"
rt_service = APP / "realtime" / "RealtimeService.kt"
rt_client = APP / "realtime" / "RealtimeClient.kt"
rt_engine = APP / "realtime" / "RealtimeEngine.kt"
fs_repo = APP / "firebase" / "FirestoreRepository.kt"
gradle = ROOT / "app" / "build.gradle.kts"

print("== v1.21.11 — realtime connection + signal receive/send audit fixes ==")

# ---------------------------------------------------------------- version
txt = gradle.read_text(encoding="utf-8")
check("version bumped to 1.21.11 / 78",
      'versionCode = 78' in txt and 'versionName = "1.21.11"' in txt)

# ------------------------------------------------------------------- B1
c = rt_client.read_text(encoding="utf-8")
check("B1: candidate fast-path identity-guards the pc",
      "cur !== p" not in c and "cur === p" in c and
      "?.let { cur.addIceCandidate(it) }" in c,
      "stale collector-thread pc can never reach addIceCandidate")
check("B1: the old unguarded `p.addIceCandidate` form is gone",
      "?.let { p.addIceCandidate(it) }" not in c)
check("B1: else-branch (pre-answer queue) still re-checks inside the executor",
      "val cur = pc" in c and c.count("return@submitToExecutor") >= 2)

# ------------------------------------------------------------------- B2
s = rt_signaling.read_text(encoding="utf-8")
check("B2: RealtimeSignaling.setKidIce exists",
      "suspend fun setKidIce(sessionId: String, json: String)" in s)
check("B2: RtSession carries kidIce + observe parses it",
      "val kidIce: String? = null" in s and
      'snapshot.getString("kidIce")' in s)
svc = rt_service.read_text(encoding="utf-8")
check("B2: kid publishes kidIce when its OWN fetch succeeded",
      "RealtimeSignaling.setKidIce(sessionId, ownTurnJson)" in svc and
      "if (ownTurnJson != null)" in svc)
check("B2: kidIce share is best-effort (runCatching, never fatal)",
      "kidIce share failed" in svc)
check("B2: owner keeps ownerIce share (kid-side path unchanged)",
      "RealtimeSignaling.setOwnerIce(sessionId, json)" in c)
check("B2: owner captures sharedKidIce from snapshots",
      "sharedKidIce: List<PeerConnection.IceServer> = emptyList()" in c and
      "session.kidIce?.let" in c)
check("B2: owner answers with kidIce fallback when own fetch empty",
      "(dynamicIceServers.ifEmpty { sharedKidIce })" in c)
check("B2: kidIce only parsed while empty (no per-snapshot re-parse churn)",
      "if (sharedKidIce.isEmpty())" in c)

# ------------------------------------------------------------------- B3
check("B3: creds fetch is a CONCURRENT child job",
      "val credsJob = launch {" in c and
      "TurnCredentials.iceServersJson(context)?.let" in c)
check("B3: observer attach no longer preceded by the sequential fetch",
      # the old shape: runCatching{...iceServersJson...} directly before observe
      not re.search(r"\n            runCatching \{\n                TurnCredentials", c))
check("B3: only the ANSWER waits for creds (join before createPcAndAnswer)",
      "credsJob.join()" in c and
      c.index("credsJob.join()") < c.index("createPcAndAnswer(sessionId, offer"))
check("B3: 'negotiating' fires BEFORE the join (retry loop stops on sight)",
      c.index('"negotiating",') < c.index("credsJob.join()"))

# ------------------------------------------------------------------- B4
r = fs_repo.read_text(encoding="utf-8")
send_sig = r[r.index("suspend fun sendSignal("):r.index("// =========================================================================\n    // v1.19.0")]
check("B4: sendSignal fires the backup BEFORE awaiting the primary",
      send_sig.index("triggerPushBackend(Constants.DEFAULT_BACKEND_URL") <
      send_sig.index("triggerPushBackend(Constants.PUSH_PRIMARY_URL"))
check("B4: sendAccountLinkSignal uses the same parallel order",
      r.index("suspend fun sendAccountLinkSignal(") <
      r.rindex("triggerPushBackend(Constants.DEFAULT_BACKEND_URL, signalId)") <
      r.rindex("triggerPushBackend(Constants.PUSH_PRIMARY_URL, signalId)"))
check("B4: primary trigger timeouts tightened to 3 s",
      "conn.connectTimeout = 3_000" in r and "conn.readTimeout = 3_000" in r and
      "conn.connectTimeout = 5000" not in r)

# ------------------------------------------------- wake-stealth re-proof
check("WAKE: realtime path still holds ONLY a PARTIAL wake lock",
      "PowerManager.PARTIAL_WAKE_LOCK" in svc and
      "SCREEN_BRIGHT_WAKE_LOCK" not in svc and
      "SCREEN_DIM_WAKE_LOCK" not in svc)
hca = APP / "camera" / "HiddenCameraActivity.kt"
check("WAKE: trampoline activity never turns the screen on",
      "setTurnScreenOn" not in hca.read_text(encoding="utf-8"))
import subprocess
lit = subprocess.run(
    ["rg", "-l", "setTurnScreenOn", str(APP)],
    capture_output=True, text=True).stdout.strip().splitlines()
allowed = {"ScreenshotService.kt", "DimWakeActivity.kt", "AlarmActivity.kt"}
bad = [p for p in lit if Path(p).name not in allowed]
check("WAKE: setTurnScreenOn still confined to Screenshot/DimWake/Alarm",
      not bad, ",".join(Path(p).name for p in bad) or "clean")

# -------------------------------------------- no regressions in the core
e = rt_engine.read_text(encoding="utf-8")
check("REGRESSION: full-FOV exact-4:3 capture still in place",
      "fullFovCaptureSize" in e and "abs(w.toDouble() / h - 4.0 / 3.0) <= 0.03" in e)
check("REGRESSION: candidate batching (audit E) still in place",
      "addKidCandidates" in s and "addOwnerCandidates" in s and
      "addKidCandidates(sessionId, batch.toList())" in svc)
check("REGRESSION: tri-state staleness (audit F) still in place",
      "SessionDocStatus.Missing" in s and "readSessionDocStatus" in s)
check("REGRESSION: generational answer watchdog (audit C) still in place",
      "offerPublishedAt" in svc and "answeredEngine" in svc)
check("REGRESSION: submitToExecutor guard (audit D/N1) still in place",
      "private fun submitToExecutor" in c)
check("REGRESSION: honest 'pushed' status in both backends unchanged",
      "pushPatch.status = { stringValue: 'pushed' }" in
      (ROOT / "cloudflare-backend/src/worker.js").read_text(encoding="utf-8") and
      "pushPatch.status = 'pushed'" in
      (ROOT / "vercel-backend/api/send.js").read_text(encoding="utf-8"))

fails = [r for r in results if not r[0]]
print(f"\n{len(results) - len(fails)}/{len(results)} OK")
if fails:
    print("FAILED:")
    for _, name, detail in fails:
        print(f"  - {name} {detail}")
    sys.exit(1)
print("ALL OK — v1.21.11 ready to commit")
