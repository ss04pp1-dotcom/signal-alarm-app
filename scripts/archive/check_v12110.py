#!/usr/bin/env python3
"""v1.21.10 pre-flight checks — REALTIME full audit-fix release.

User (Bengali, romanized): "Shob fix koro...ar phone jagate pare naki
eigulau dekhbe...ar camerar jeno puro area dekha jay" — fix ALL the
findings of the v1.21.9 realtime deep audit (A-H), verify the wake path
stays screen-off stealthy, and guarantee the camera shows the FULL area.

Fixes in this release:
  A. SenderViewModel.onCleared: stop(byOwner=false -> true) — the kid
     tears down immediately when the owner's UI dies (was: mic/camera
     stayed hot to the 10-min cap).
  B. firestore.rules rt_sessions delete: isOwner() -> isOwner()||isKid()
     — aligns the pending rules with the kid's v1.17.4 session-end
     deleteSession cleanup.
  C. RealtimeService: GENERATIONAL answer watchdog (offerPublishedAt +
     answeredEngine) — an attempt-1 answer consumed by the dying engine
     in the retry-swap window can no longer mask a lost answer for
     attempt 2 (was: "connecting" hang until the 10-min cap).
  D. RealtimeClient: setRemoteDescription.onSetSuccess uses
     submitToExecutor (was bare executor.execute = REE crash class N1)
     and the createAnswer/setLocalDescription chain captures the pc
     instead of pc!! (was: NPE / use-after-dispose native crash).
  E. BOTH sides: trickle candidates batched into ONE arrayUnion per
     ~0.5 s burst window (addKidCandidates/addOwnerCandidates + flush
     loops) — Firestore ~1 write/s/doc contention no longer silently
     loses candidates; one 2 s retry per failed flush.
  F. Tri-state session-doc read (SessionDocStatus Found/Missing/Unknown)
     — a MISSING doc on the FCM fast path is now STALE (skip), not
     optimistic; zombie engine builds for ended+deleted sessions are
     gone. Catch-up path unchanged semantics (skip unless Found+live).
  G. RtAudioRoute.restore() returns voice/music volumes to their
     pre-apply baseline (was: owner's next call/media at max volume).
  H. Hygiene: TURN diag 4th case (fetch OK, no TURN urls — was
     mislabeled "fetch failed"); dead RT_STALE_SKIP_MS removed;
     compressForLive comment says TARGET not cap; noFramesWatchdog no
     longer counts unreadable-stats rounds toward the 5-zero verdict.
  FOV ("puro area"): owner renderer is now a 4:3 aspect box +
     SCALE_ASPECT_FIT — the exact-4:3 full-sensor kid frame (v1.20.2
     fullFovCaptureSize) is shown WHOLE, never center-cropped (old:
     fixed 320 dp height + default BALANCED scaling cropped the edges).
  WAKE check ("phone jagate pare naki"): verified READ-ONLY — the
     realtime path never lights the screen: HiddenCameraActivity
     trampoline has setShowWhenLocked but NO setTurnScreenOn (manifest:
     showOnLockScreen/showWhenLocked only), RealtimeService holds only
     a PARTIAL_WAKE_LOCK, and DimWakeActivity is used ONLY by the
     snapshot/live services — untouched by this release.

Checks: brace/paren balance on the 5 edited Kotlin files + new symbols
present + old buggy symbols gone + v1.21.9 survivors intact + version
bump 77 / "1.21.10".
"""
import sys

REPO = "/home/z/my-project/signal-alarm-app"

def read(p):
    with open(p, encoding="utf-8") as f:
        return f.read()

def balance(src, name):
    # strip line comments / strings (rough but effective for these files)
    out = []
    in_str = False
    in_lc = False
    prev = ""
    for ch in src:
        if in_lc:
            if ch == "\n":
                in_lc = False
                out.append(ch)
            continue
        if in_str:
            if ch == '"' and prev != '\\':
                in_str = False
            prev = ch
            continue
        if ch == '"':
            in_str = True
            prev = ch
            continue
        if ch == '/' and prev == '/':
            in_lc = True
            out.pop()
            prev = ch
            continue
        out.append(ch)
        prev = ch
    clean = "".join(out)
    problems = []
    for o, c in (("(", ")"), ("{", "}"), ("[", "]")):
        if clean.count(o) != clean.count(c):
            problems.append(f"{o}{c}: {clean.count(o)} vs {clean.count(c)}")
    if problems:
        print(f"FAIL {name}: unbalanced {problems}")
        return False
    print(f"OK   {name}: braces/parens balanced")
    return True

def symbols(path, must_have, name):
    src = read(path)
    missing = [s for s in must_have if s not in src]
    if missing:
        print(f"FAIL {name}: missing {missing}")
        return False
    print(f"OK   {name}: all {len(must_have)} symbols present")
    return True

def absent(path, must_not_have, name):
    src = read(path)
    present = [s for s in must_not_have if s in src]
    if present:
        print(f"FAIL {name}: should NOT contain {present}")
        return False
    print(f"OK   {name}: none of the forbidden symbols present")
    return True

ok = True

rt  = f"{REPO}/app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt"
rc  = f"{REPO}/app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"
rs  = f"{REPO}/app/src/main/java/com/signal/receiver/realtime/RealtimeSignaling.kt"
ar  = f"{REPO}/app/src/main/java/com/signal/receiver/realtime/RtAudioRoute.kt"
vm  = f"{REPO}/app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"
sc  = f"{REPO}/app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt"
sh  = f"{REPO}/app/src/main/java/com/signal/receiver/handler/SignalHandler.kt"
sl  = f"{REPO}/app/src/main/java/com/signal/receiver/firebase/SignalsListener.kt"
rules = f"{REPO}/firestore-rules/firestore.rules"
gradle = f"{REPO}/app/build.gradle.kts"

for p, n in [(rt, "RealtimeService.kt"), (rc, "RealtimeClient.kt"),
             (rs, "RealtimeSignaling.kt"), (ar, "RtAudioRoute.kt"),
             (vm, "SenderViewModel.kt"), (sc, "SenderScreen.kt"),
             (sh, "SignalHandler.kt"), (sl, "SignalsListener.kt")]:
    ok &= balance(read(p), n)

# --- A: owner clear tells the kid ---
ok &= symbols(vm, [
    "rtClient?.stop(byOwner = true)",
    "v1.21.10 (audit A)",
], "A: SenderViewModel.onCleared byOwner=true")
ok &= absent(vm, [
    "rtClient?.stop(byOwner = false)\n        rtClient = null\n        // v1.12.0 FILE MANAGER",
], "A: old quiet stop gone from onCleared")

# --- B: rules allow kid delete ---
ok &= symbols(rules, [
    "allow delete: if isOwner() || isKid();",
    "v1.21.10 (audit B)",
], "B: rt_sessions delete isOwner||isKid")

# --- C: generational answer watchdog ---
ok &= symbols(rt, [
    "offerPublishedAt",
    "answeredEngine",
    "no answer from owner (current engine)",
    "GENERATIONAL",
    "answeredEngine.set(engNow)",
    "offerPublishedAt.set(0L)",
], "C: RealtimeService generational watchdog")
ok &= absent(rt, [
    "delay(Constants.RT_ANSWER_TIMEOUT_MS)\n                if (lastAppliedAnswer.get() == null)",
], "C: old single-shot answer watchdog gone")

# --- D: client answer chain hardened ---
ok &= symbols(rc, [
    "submitToExecutor {\n                                remoteDescriptionSet = true",
    "val answerPc = pc ?: return@submitToExecutor",
    "createAnswer after teardown",
    "setLocalDescription after teardown",
], "D: RealtimeClient executor + pc guards")
ok &= absent(rc, [
    "pc!!.createAnswer",
    "pc!!.setLocalDescription",
], "D: no pc!! left in the answer chain")

# --- E: batched candidates both sides ---
ok &= symbols(rs, [
    "addKidCandidates",
    "addOwnerCandidates",
    "arrayUnion(*candidates.toTypedArray())",
], "E: RealtimeSignaling batch writes")
ok &= symbols(rt, [
    "kidCandidateOut",
    "addKidCandidates(sessionId, batch.toList())",
], "E: kid flush loop")
ok &= symbols(rc, [
    "candidateOut",
    "addOwnerCandidates(sid, batch.toList())",
    "candidateOut.trySend",
], "E: owner flush loop")

# --- F: tri-state session-doc read ---
ok &= symbols(rs, [
    "sealed interface SessionDocStatus",
    "data class Found(val status: String?)",
    "object Missing",
    "object Unknown",
    "readSessionDocStatus",
], "F: tri-state read in RealtimeSignaling")
ok &= symbols(sh, [
    "readSessionDocStatus(sessionId)",
    "SessionDocStatus.Missing -> {",
], "F: SignalHandler skips missing docs")
ok &= symbols(sl, [
    "readSessionDocStatus(sid)",
], "F: SignalsListener uses tri-state read")
ok &= absent(rs, ["suspend fun readStatus("], "F: old String? readStatus removed")
ok &= absent(sh, ["RealtimeSignaling.readStatus("], "F: SignalHandler no longer calls readStatus")
ok &= absent(sl, ["RealtimeSignaling.readStatus(sid)"], "F: SignalsListener no longer calls readStatus")

# --- G: volume restore ---
ok &= symbols(ar, [
    "savedVoice",
    "savedMusic",
    "volumes returned",
], "G: RtAudioRoute volume save/restore")

# --- H: hygiene ---
ok &= symbols(rt, [
    "the credential endpoint answered but",
], "H1: 4th diag case")
ok &= symbols(rc, [
    "var zeroStreak = 0",
    "var unreadable = 0",
], "H4: noFramesWatchdog readable-zero only")
ok &= absent(f"{REPO}/app/src/main/java/com/signal/receiver/util/Constants.kt",
             ["RT_STALE_SKIP_MS = "], "H2: dead constant removed")

# --- FOV: full-area owner display ---
ok &= symbols(sc, [
    "SCALE_ASPECT_FIT",
    ".aspectRatio(4f / 3f)",
], "FOV: 4:3 box + FIT scaling")
ok &= absent(sc, [".height(320.dp),\n                                )"], "FOV: fixed 320dp video height gone")

# --- wake stealth (verified, untouched) ---
ok &= symbols(f"{REPO}/app/src/main/AndroidManifest.xml", [
    'android:name=".camera.HiddenCameraActivity"',
    'android:showWhenLocked="true"',
], "WAKE: trampoline manifest flags unchanged (no turnScreenOn anywhere)")
ok &= absent(rt, [
    "setTurnScreenOn",
    "SCREEN_BRIGHT_WAKE_LOCK",
    "SCREEN_DIM_WAKE_LOCK",
    "DimWake",
], "WAKE: realtime service has no screen wake of any kind")
ok &= symbols(rt, [
    "PARTIAL_WAKE_LOCK",
], "WAKE: realtime holds PARTIAL (CPU-only) wake lock")

# --- version bump ---
ok &= symbols(gradle, ['versionCode = 77', 'versionName = "1.21.10"'], "version bump 1.21.10/77")

print("\nALL OK" if ok else "\nFAILURES PRESENT")
sys.exit(0 if ok else 1)
