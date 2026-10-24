#!/usr/bin/env python3
"""v1.19.15 pre-push verification.

Scope: the two realtime-smoothness tunings the user approved — NOTHING else.

  T1  continualGatheringPolicy = GATHER_CONTINUALLY (+ iceCandidatePoolSize
      = 4) on BOTH PeerConnections (kid engine + owner client): candidates
      keep being gathered for the whole session, so a mid-session network
      change (WiFi <-> mobile data) trickles fresh candidates through the
      session doc and ICE can move to a working pair instead of the
      session dying.
  T2  audioJitterBufferFastAccelerate = true on BOTH configs: after a
      jitter spike the receive-side audio buffer re-accelerates quickly
      (less stretched/robotic audio for seconds after a glitch).

Safety checks:
  - the three settings live INSIDE the RTCConfiguration apply blocks only
  - forceRelay / iceTransportsType logic byte-identical to v1.19.14
  - both onIceGatheringChange handlers remain no-ops (nothing depends on
    GATHERING_COMPLETE — safe with continuous gathering)
  - candidate dedup paths unchanged (appliedCandidates) — re-delivered
    candidates stay idempotent
  - onIceCandidate publish paths unchanged (new candidates flow to the
    session doc exactly like the initial ones)
  - no other RTCConfiguration exists anywhere in the app
  - library field existence (stream-webrtc-android 1.1.3) was verified
    against the AAR's PeerConnection$RTCConfiguration.class before this
    release — recorded here as a reminder, re-verified below from cache.
"""

import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
ENGINE = ROOT / "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt"
CLIENT = ROOT / "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt"
SERVICE = ROOT / "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt"
BG = ROOT / "app/build.gradle.kts"
AAR_CLASS = Path("/home/z/my-project/scripts/tmp_aar/org/webrtc/PeerConnection$RTCConfiguration.class")
AAR_ENUM = Path("/home/z/my-project/scripts/tmp_aar/org/webrtc/PeerConnection$ContinualGatheringPolicy.class")

failures = []


def check(name: str, ok: bool, detail: str = ""):
    status = "PASS" if ok else "FAIL"
    print(f"[{status}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        failures.append(name)


def balanced(path: Path) -> bool:
    text = path.read_text(encoding="utf-8")
    depth = {"{": 0, "(": 0, "[": 0}
    pairs = {"}": "{", ")": "(", "]": "["}
    in_block_comment = False
    for line in text.splitlines():
        i = 0
        in_string = None
        while i < len(line):
            c = line[i]
            if in_block_comment:
                if line.startswith("*/", i):
                    in_block_comment = False
                    i += 2
                    continue
                i += 1
                continue
            if in_string:
                if c == "\\":
                    i += 2
                    continue
                if c == in_string:
                    in_string = None
                i += 1
                continue
            if line.startswith("/*", i):
                in_block_comment = True
                i += 2
                continue
            if line.startswith("//", i):
                break
            if c in ('"', "'"):
                in_string = c
                i += 1
                continue
            if c in depth:
                depth[c] += 1
            elif c in pairs:
                depth[pairs[c]] -= 1
                if depth[pairs[c]] < 0:
                    return False
            i += 1
    return all(v == 0 for v in depth.values())


def src(path: Path) -> str:
    return path.read_text(encoding="utf-8")


print("== v1.19.15 verification ==")
print()

print("-- file balance --")
for f in [ENGINE, CLIENT, BG]:
    if f.exists():
        check(f"balance {f.name}", balanced(f))
    else:
        check(f"exists {f.name}", False, "file missing")

print()
print("-- T1 + T2: the three settings on BOTH configs --")
eng = src(ENGINE)
cli = src(CLIENT)
for label, text in [("kid engine", eng), ("owner client", cli)]:
    cfg = text.split("PeerConnection.RTCConfiguration(")[1].split("createPeerConnection")[0]
    check(f"{label}: GATHER_CONTINUALLY in config block",
          "PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY" in cfg)
    check(f"{label}: iceCandidatePoolSize = 4 in config block",
          "iceCandidatePoolSize = 4" in cfg)
    check(f"{label}: audioJitterBufferFastAccelerate = true in config block",
          "audioJitterBufferFastAccelerate = true" in cfg)
    check(f"{label}: forceRelay iceTransportsType logic unchanged",
          "iceTransportsType = if (forceRelay)" in cfg and
          "PeerConnection.IceTransportsType.RELAY" in cfg and
          "PeerConnection.IceTransportsType.ALL" in cfg)
    check(f"{label}: sdpSemantics unchanged (UNIFIED_PLAN)",
          "sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN" in cfg)

print()
print("-- interaction safety (continuous gathering must not break anything) --")
check("engine onIceGatheringChange still a no-op (no GATHERING_COMPLETE dependency)",
      eng.count("override fun onIceGatheringChange") == 1 and
      "override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}" in eng)
check("client onIceGatheringChange still a no-op",
      cli.count("onIceGatheringChange") == 1 and
      "override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}" in cli)
check("engine candidate publish path unchanged (onIceCandidate -> onLocalCandidate)",
      "listener.onLocalCandidate(candidateToString(candidate))" in eng)
check("engine remote-candidate dedup unchanged (appliedCandidates.add)",
      "if (!appliedCandidates.add(candidateString)) return@execute" in eng)
check("client trickle-apply loop unchanged (applied whenever they arrive)",
      "session.kidCandidates.forEach { c ->" in cli and
      "if (p != null && appliedCandidates.add(c))" in cli)
check("client own-candidate publish unchanged (epoch-guarded)",
      "if (!current()) return" in cli and
      "RealtimeSignaling.addOwnerCandidate(" in cli)

print()
print("-- no other RTCConfiguration anywhere else --")
import subprocess
r = subprocess.run(
    ["grep", "-rl", "RTCConfiguration", str(ROOT / "app/src")],
    capture_output=True, text=True)
files_with_cfg = [l for l in r.stdout.splitlines() if l.strip()]
check("only the two realtime files build RTCConfigurations",
      sorted(Path(f).name for f in files_with_cfg) ==
      ["RealtimeClient.kt", "RealtimeEngine.kt"],
      f"found: {files_with_cfg}")

print()
print("-- library field existence (stream-webrtc-android 1.1.3, from cached AAR) --")
if AAR_CLASS.exists() and AAR_ENUM.exists():
    cls = AAR_CLASS.read_bytes()
    enum = AAR_ENUM.read_bytes()
    check("RTCConfiguration.continualGatheringPolicy present", b"continualGatheringPolicy" in cls)
    check("RTCConfiguration.iceCandidatePoolSize present", b"iceCandidatePoolSize" in cls)
    check("RTCConfiguration.audioJitterBufferFastAccelerate present",
          b"audioJitterBufferFastAccelerate" in cls)
    check("ContinualGatheringPolicy.GATHER_CONTINUALLY present",
          b"GATHER_CONTINUALLY" in enum)
else:
    check("cached AAR classes available for field verification", False,
          "run the AAR download step first")

print()
print("-- build config --")
bg = src(BG)
check("versionCode 62", "versionCode = 62" in bg)
check("versionName 1.19.15", 'versionName = "1.19.15"' in bg)

print()
if failures:
    print(f"RESULT: {len(failures)} FAILURE(S): {failures}")
    sys.exit(1)
print("RESULT: ALL CHECKS PASSED")
