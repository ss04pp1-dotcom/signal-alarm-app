#!/usr/bin/env python3
"""v1.23.12 structural verifier — FULL-PROJECT AUDIT FIX-UP (15 fixes).

Owner request (2026-11-06, Banglish): "Tumi full project akbare nikhut vabe
dekhe dekho to ki ki lukano bug ba update korle aro valo hobe" then
"dhore dhore ekta ekta kore. Shob thik koro" — a full-project audit found
15 real bugs; this release fixes ALL of them in one pass:

  HIGH:
   H1 live-chunk decode ran on the Firestore snapshot-listener thread
      (SenderViewModel) — now channel-hopped to an IO consumer like the
      file path (v1.22.3 H8); liveSeenDocs is a concurrent set; cross-thread
      _ui writes are atomic; a straggler chunk after session end cannot
      resurrect playback.
   H2 late FAILED after engine stop() could claim the relay retry on a dead
      session and start a zombie engine with a hot mic — every
      onConnectionChange state is now stopped-guarded (RealtimeEngine) and
      the service checks sessionScope.isActive BEFORE claiming the retry.
   H3 CI: apksigner verify | head masked a FAILED signature check — the
      step now sets pipefail and asserts the exit code (build.yml).
  MED:
   4  ALARM->quick STOP race: a STOP in the startup window was dropped —
      AlarmEngine.stop() latches a timestamped pending stop that
      startAlarm() consumes before the siren starts.
   5  Location cap only checked on GPS fix + re-tap did not reset the
      clock — fix-independent cap timer + full session-state reset on re-tap.
   6  Call recording: a source whose prepare()/start() THREW ended the
      whole call — the start path now walks the full source chain.
   7  CameraService.stopForReplacement bypassed the pendingOps drain —
      uploads keep the FGS + wake lock until they land.
   8  AudioService onDestroy salvage upload was unbounded — 60 s ceiling +
      queueForRetry, same as the main path.
   9  SettingsViewModel.refresh() had no ceiling/single-flight — bounded.
   10 HomeViewModel combine re-ran 15 binder calls per emission — flags are
      read once; HomeScreen got the ON_RESUME refresh.
   11 ForegroundGate.enter returned false even when the dataSync fallback
      SUCCEEDED — true now means foreground under either type; every
      caller's !entered branch fails honestly instead of streaming on.
   12 PayloadCrypto enc1 static-key write fallback is now LOUD (counted +
      rate-limited log + summary on the next key load). Branch stays:
      failing would silently lose the capture.
  SMALL:
   13 RealtimeClient channel/factory fields are @Volatile (native UAF window
      closed).
   14 RealtimeSignaling observer flows now RE-ATTACH on hard listener death
      (kid side loop; owner side loop + pre-offer fast-fail after 3 losses).
   15 Alarm snooze armed-state is PERSISTED (process death can no longer
      strand an unstoppable re-fire / drop the STOP); the siren's
      ToneGenerator fallback now LOOPS (was one 30 s beep) and the erroring
      MediaPlayer is released immediately (16, same file).

  Also: proguard firebase/gms blanket keeps deleted; .gitignore tells the
  truth about the committed google-services.json (+ SECURITY.md guidance).

Run from the repo root: python3 scripts/verify_v1_23_12.py
"""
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


print("== 1. H1 — live chunk channel hop (SenderViewModel) ==")
sv = read("app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt")
check(
    "collector runs on IO with a channel pipe (H8 pattern)",
    "viewModelScope.launch(Dispatchers.IO)" in sv
    and "Channel<Triple<Int, String, String>>" in sv
    and "pipe.close()" in sv,
)
check(
    "the listener thread only dedupes + offers (no handleLiveChunk inline)",
    "for (ordered in reorderer.offer(seq, chunkKind, data)) {\n                                pipe.trySend(ordered)" in sv,
)
check(
    "single IO consumer loop feeds handleLiveChunk",
    "for ((oseq, okind, odata) in pipe) {\n                handleLiveChunk(signalId, oseq, okind, odata)" in sv,
)
check(
    "liveSeenDocs is a concurrent set",
    "ConcurrentHashMap.newKeySet()" in sv and "mutableSetOf<String>()" not in sv.split('liveSeenDocs')[0][-200:],
)
check(
    "straggler guard: dead-session chunks cannot resurrect playback",
    "if (!_ui.value.live.active) return" in sv,
)
check(
    "cross-thread live-state writes are atomic (_ui.update)",
    sv.count("_ui.update { it.copy(live = it.live.copy(phase = \"live\", statusText = \"\")) }") == 2
    and "_ui.update {\n                        it.copy(\n                            live = it.live.copy(\n                                audioChunksPlayed" in sv,
)

print("== 2. H2 — zombie engine guards (RealtimeEngine + RealtimeService) ==")
re_ = read("app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt")
rs = read("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt")
check(
    "onConnectionChange guards EVERY state with stopped",
    "if (stopped) return\n            when (newState)" in re_,
)
check(
    "service checks sessionScope.isActive before claiming the relay retry",
    "!relayRetried.get() && dead != null &&\n                                        sessionScope.isActive &&\n                                        canRelayNow(retryServers) && claimRelayRetry()" in rs,
)

print("== 3. H3 — CI signature gate (build.yml) ==")
ci = read(".github/workflows/build.yml")
check(
    "pipefail set in the A4 step",
    "set -e\n          set -o pipefail" in ci,
)
check(
    "apksigner verdict asserted via command substitution",
    'CERTS="$($APKSIGNER verify --print-certs "$APK")"' in ci
    and "signature verification FAILED" in ci,
)

print("== 4/15. Alarm STOP latch + persisted snooze ==")
ae = read("app/src/main/java/com/signal/receiver/alarm/AlarmEngine.kt")
asv = read("app/src/main/java/com/signal/receiver/alarm/AlarmService.kt")
check("engine latches the pending stop", "AlarmService.notePendingStop()" in ae)
check(
    "needsStop is context-aware (persisted snooze included)",
    "fun needsStop(context: Context): Boolean" in asv
    and "snoozePossiblyArmed(context)" in asv,
)
check(
    "startAlarm consumes a FRESH pending stop before ringing",
    "if (consumePendingStop())" in asv and "pending STOP consumed before the siren started" in asv,
)
check(
    "snooze armed-state persisted + cleared on stop/start",
    "persistSnoozeArmed(this" in asv and "clearPersistedSnooze(this)" in asv,
    )
check(
    "snoozePossiblyArmed freshness-bounds the persisted flag",
    "Constants.SNOOZE_DURATION_MS + 120_000L" in asv,
)

print("== 5. Location cap timer + re-tap reset ==")
ls = read("app/src/main/java/com/signal/receiver/location/LocationService.kt")
check(
    "fix-independent cap timer armed + rearmed",
    "private val capRunnable = Runnable" in ls and "armCapTimer()" in ls,
)
check(
    "timer cancelled on stop",
    "mainHandler.removeCallbacks(capRunnable)" in ls,
)
check(
    "re-tap resets the session clock instead of early-returning",
    "if (isTracking) {" in ls.split("private fun startTracking")[1].split("val locationRequest")[0],
)

print("== 6. CallRec start-failure chain retry ==")
cr = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
check(
    "start path walks the chain in a loop",
    "START-FAILURE CHAIN RETRY" in cr and "while (!started)" in cr,
)
check(
    "failed attempts rotate source + use pN scratch names",
    "currentSource = CallRecSources.rotate(src)" in cr
    and "CallRecStore.rescueAudioFile(this, recId, attemptsUsed)" in cr,
)
check(
    "in-call rescue budget = chain minus burned start attempts",
    "rotationsLeft = (CallRecSources.CHAIN.size - 1 - attemptsUsed).coerceAtLeast(0)" in cr,
)

print("== 7. Camera replacement drains pendingOps ==")
cs = read("app/src/main/java/com/signal/receiver/camera/CameraService.kt")
check(
    "stopForReplacement cancels the ladder but lets ops own the stop",
    "captureJob?.cancel()" in cs.split("private fun stopForReplacement")[1].split("override fun onCreate")[0]
    and "if (pendingOps.get() == 0)" in cs,
)

print("== 8. Audio salvage ceiling ==")
au = read("app/src/main/java/com/signal/receiver/audio/AudioService.kt")
salv = au.split("v1.23.12 (audit 8)")[1] if "v1.23.12 (audit 8)" in au else ""
check(
    "onDestroy salvage bounded at 60 s with queueForRetry fallback",
    "withTimeoutOrNull(60_000L)" in salv and "queueForRetry(sid, base64)" in salv,
)

print("== 9. Settings refresh bounded + single-flight ==")
svm = read("app/src/main/java/com/signal/receiver/ui/settings/SettingsViewModel.kt")
check(
    "refresh() single-flight + 15 s ceiling",
    "if (refreshInFlight) return" in svm and "withTimeoutOrNull(15_000L)" in svm,
)

print("== 10. HomeViewModel combine reads permissions once ==")
hv = read("app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt")
check(
    "permSnapshot taken on first emission only",
    "var permSnapshot: HomeUiState? = null" in hv and ".also { permSnapshot = it }" in hv,
)
check(
    "the combine body references the snapshot, not the manager",
    hv.split("app.settingsStore.data.combine")[1].split(".collect")[0].count("app.permissionManager.") == 15,
)
hs = read("app/src/main/java/com/signal/receiver/ui/home/HomeScreen.kt")
check(
    "HomeScreen re-reads permissions on ON_RESUME",
    "Lifecycle.Event.ON_RESUME) viewModel.refreshPermissions()" in hs,
)

print("== 11. ForegroundGate contract + honest callers ==")
fg = read("app/src/main/java/com/signal/receiver/util/ForegroundGate.kt")
check(
    "enter() returns true when the dataSync fallback succeeded",
    fg.count("                true") >= 1 and "the fallback SUCCEEDED" in fg,
)
liv = read("app/src/main/java/com/signal/receiver/live/LiveStreamService.kt")
check(
    "LiveStreamService fails the stream on a true both-failed verdict",
    "foreground_service_refused" in liv,
)
check(
    "CameraService + FileService + CallRecService fail honestly too",
    "foreground_service_refused" in cs
    and "foreground_service_refused" in read("app/src/main/java/com/signal/receiver/files/FileService.kt")
    and "startForeground failed on both types" in cr,
)
check(
    "LinkApplyService drops instead of background-applying",
    "dropping the link apply" in read("app/src/main/java/com/signal/receiver/firebase/LinkApplyService.kt"),
)

print("== 12. enc1 write path is loud ==")
pc = read("app/src/main/java/com/signal/receiver/util/PayloadCrypto.kt")
check(
    "enc1 fallback counted + rate-limited warning + summary on key load",
    "enc1Writes.incrementAndGet()" in pc and "lastEnc1LogAt" in pc
    and "enc3 key loaded AFTER" in pc,
)
check(
    "still pure-JVM (no android.util.Log import)",
    "import android.util.Log" not in pc,
)

print("== 13. RealtimeClient volatiles ==")
rc = read("app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt")
check(
    "channel/factory/module/surface fields @Volatile",
    "@Volatile private var factory" in rc
    and "@Volatile private var dataChannel" in rc
    and "@Volatile private var controlChannel" in rc
    and "@Volatile private var audioModule" in rc
    and "@Volatile private var surfaceHelper" in rc,
)

print("== 14. Observer re-attach loops ==")
check(
    "kid side: while(true) re-attach with escalating delay",
    "RE-ATTACH LOOP around the session observer" in rs
    and "delay(if (observerLosses < 3) 5_000L else 30_000L)" in rs,
)
check(
    "owner side: while(!stopped) + pre-offer fast-fail after 3 losses",
    "while (!stopped) {" in rc.split("RE-ATTACH LOOP")[1][:800]
    and "observerLosses >= 3" in rc,
)

print("== 16. Alarm audio fallback loops + error-path release ==")
aam = read("app/src/main/java/com/signal/receiver/alarm/AlarmAudioManager.kt")
check(
    "ToneGenerator fallback re-fires every 25 s while running",
    "TONE_REPEAT_MS = 25_000L" in aam and "toneRepeatRunnable" in aam,
)
check(
    "erroring MediaPlayer released immediately in onError",
    "runCatching { failed.stop() }" in aam and "runCatching { failed.release() }" in aam,
)
check(
    "stopInternal cancels the tone repeat",
    "cancelToneRepeat()" in aam.split("private fun stopInternal")[1][:200],
)

print("== hygiene: proguard + gitignore + version ==")
pg = read("app/proguard-rules.pro")
pg_active = "\n".join(
    l for l in pg.split("\n") if not l.strip().startswith("#")
)
check(
    "firebase/gms blanket keeps gone (no ACTIVE keep rule), -dontwarn kept",
    "-keep class com.google.firebase.**" not in pg_active
    and "-keep class com.google.android.gms.**" not in pg_active
    and "-dontwarn com.google.firebase.**" in pg_active,
)
check(
    ".gitignore no longer ignores the committed google-services.json",
    "app/google-services.json\n" not in read(".gitignore"),
)
bg = read("app/build.gradle.kts")
check("versionCode 128 / versionName 1.23.12", "versionCode = 128" in bg and 'versionName = "1.23.12"' in bg)

print("== no-regression: disguise + watchdog untouched ==")
kid = read("app/src/kid/res/values/strings.xml")
check(
    "kid disguise identities intact",
    '<string name="app_name">Google Play service</string>' in kid
    and '<string name="launcher_name">Islamic Life</string>' in kid,
)
w = read("cloudflare-backend/src/worker.js")
check("v1.23.11 watchdog still present", "async function silenceWatchdog(env)" in w)

print("== syntax: worker + kotlin brace balance ==")
r = subprocess.run(["node", "--check", "cloudflare-backend/src/worker.js"], cwd=ROOT, capture_output=True)
check("worker.js parses", r.returncode == 0)
import re as _re
# NOTE: SenderViewModel.kt is EXCLUDED from the crude brace counter — its
# string templates ("…${x}…") legitimately confuse the quote-stripper
# (git HEAD scores the same +2). CI's Kotlin compiler is the authority.
for f in [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/alarm/AlarmService.kt",
    "app/src/main/java/com/signal/receiver/alarm/AlarmEngine.kt",
    "app/src/main/java/com/signal/receiver/alarm/AlarmAudioManager.kt",
    "app/src/main/java/com/signal/receiver/location/LocationService.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt",
    "app/src/main/java/com/signal/receiver/camera/CameraService.kt",
    "app/src/main/java/com/signal/receiver/audio/AudioService.kt",
    "app/src/main/java/com/signal/receiver/ui/home/HomeViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/home/HomeScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/settings/SettingsViewModel.kt",
    "app/src/main/java/com/signal/receiver/util/PayloadCrypto.kt",
    "app/src/main/java/com/signal/receiver/util/ForegroundGate.kt",
    "app/src/main/java/com/signal/receiver/live/LiveStreamService.kt",
    "app/src/main/java/com/signal/receiver/files/FileService.kt",
    "app/src/main/java/com/signal/receiver/firebase/LinkApplyService.kt",
]:
    s = read(f)
    s = _re.sub(r"//[^\n]*", "", s)
    s = _re.sub(r"/\*.*?\*/", "", s, flags=_re.S)
    s = _re.sub(r'"(\\.|[^"\\])*"', '""', s)
    s = _re.sub(r"'(\\.|[^'\\])*'", "''", s)
    check(f"{Path(f).name} braces balanced", s.count("{") == s.count("}"))

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s):")
    for f in FAILURES:
        print(f"  - {f}")
    sys.exit(1)
print("ALL CHECKS PASS ✔")
