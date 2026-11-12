#!/usr/bin/env python3
"""Structural verification for the v1.23.56 corrected mute (local playback).

The owner's clarification: "Ami bolesilam realtim video chola kalin jodi
chai kono shobdo dhunbo na shudhu dekhbo tokhon jeno mute hoy sheita… Ar
control ta akbar ektu deikho kono shomosha ase naki." v1.23.55 built a
kid-side phone mute; what was asked is a LOCAL playback mute on the owner
phone during the live session. Checks:

  1. Version block: versionCode 174 / versionName 1.23.56.
  2. RealtimeClient: remote AudioTrack captured in BOTH onTrack and
     onAddTrack (mute applied at arrival), setRemoteAudioMuted applies
     setEnabled + setVolume to every track and remembers remoteMuted,
     teardown clears the track list.
  3. Controller/VM/UiModels: setRtMuted + setRtAudioMuted exist and
     RtUiState.muted defaults false (new sessions start audible).
  4. SenderScreen: session SOUND toggle present under the speaker row,
     fullscreen SOUND chip present and gated to KIND_CAM_AUDIO, the
     v1.23.55 MUTE PHONE button + its helper text fully REMOVED.
  5. ScreenControl: ControlUiState.muted + setMuted + startControl resets
     muted=false; the SOUND: ON/OFF button sits in the mode row.
  6. The kid-side phone-mute machinery SURVIVES (wire compat, same
     pattern as the removed camera buttons): SignalType.mute_toggle,
     PhoneMuteController, SignalHandler branch, toggleMutePhone().
  7. Brace balance for every edited file.
"""
import sys
from pathlib import Path

ROOT = Path("/home/z/my-project/signal-alarm-app")
fails = []
passes = 0


def ok(label, cond):
    global passes
    if cond:
        passes += 1
        print(f"  PASS  {label}")
    else:
        fails.append(label)
        print(f"  FAIL  {label}")


# ---- 1. version block -------------------------------------------------
gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
ok("versionCode = 174", "versionCode = 174" in gradle)
ok('versionName = "1.23.56"', 'versionName = "1.23.56"' in gradle)

# ---- 2. RealtimeClient -------------------------------------------------
rc = (ROOT / "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt").read_text(encoding="utf-8")
ok("AudioTrack import present", "import org.webrtc.AudioTrack" in rc)
ok("remoteMuted field present", "private var remoteMuted = false" in rc)
ok("remoteAudioTracks list present", "CopyOnWriteArrayList<AudioTrack>()" in rc)
ontrack = rc[rc.index("override fun onTrack("):rc.index("override fun onIceConnectionChange(")]
ok("onTrack captures AudioTrack + applies arrival mute",
   "track is AudioTrack" in ontrack and "track.setEnabled(!remoteMuted)" in ontrack)
ok("onAddTrack captures AudioTrack too (2 sites in the file)",
   rc.count("track is AudioTrack") == 2)
setmut = rc[rc.index("fun setRemoteAudioMuted("):rc.index("private fun scheduleConnectDeadline()")]
ok("setRemoteAudioMuted: setEnabled + setVolume belt-and-braces",
   "track.setEnabled(!muted)" in setmut and "track.setVolume(if (muted) 0.0 else 1.0)" in setmut)
ok("setRemoteAudioMuted remembers state", "remoteMuted = muted" in setmut)
ok("teardown clears the track list",
   "remoteAudioTracks.clear()" in rc[rc.index("private fun teardown()"):])

# ---- 3. controller / VM / ui models ------------------------------------
ctrl = (ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderRealtimeController.kt").read_text(encoding="utf-8")
ok("controller passthrough setRtMuted", "fun setRtMuted(muted: Boolean)" in ctrl and "setRemoteAudioMuted(muted)" in ctrl)
vm = (ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt").read_text(encoding="utf-8")
ok("VM setRtAudioMuted wired", "fun setRtAudioMuted(muted: Boolean)" in vm and "realtime.setRtMuted(muted)" in vm)
um = (ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt").read_text(encoding="utf-8")
ok("RtUiState.muted defaults false (audible)",
   "val muted: Boolean = false" in um)

# ---- 4. SenderScreen ----------------------------------------------------
ss = (ROOT / "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt").read_text(encoding="utf-8")
ok("session SOUND toggle present",
   "MUTE SOUND — watch without hearing" in ss and "SOUND: MUTED — tap to hear again" in ss)
ok("session toggle calls setRtAudioMuted",
   "viewModel.setRtAudioMuted(!state.rt.muted)" in ss)
ok("fullscreen SOUND chip present (SOUND ON / SOUND MUTED)",
   '"SOUND MUTED" else "SOUND ON"' in ss)
ok("fullscreen chip gated to the video-call kind",
   'state.rt.kind == RealtimeService.KIND_CAM_AUDIO) {\n                        Text(\n                            if (state.rt.muted)' in ss)
ok("v1.23.55 MUTE PHONE button code REMOVED (val + onClick gone)",
   "val phoneMuted" not in ss and "val muteTarget" not in ss)
ok("remote-mute helper text REMOVED", "Silence that phone's videos" not in ss)
ok("toggleMutePhone no longer referenced from the screen", "toggleMutePhone" not in ss)

# ---- 5. ScreenControl ---------------------------------------------------
scvm = (ROOT / "app/src/main/java/com/signal/receiver/ui/control/ScreenControlViewModel.kt").read_text(encoding="utf-8")
ok("ControlUiState.muted defaults false", "val muted: Boolean = false" in scvm)
ok("VM setMuted wired to the client", "fun setMuted(muted: Boolean)" in scvm and "rtClient?.setRemoteAudioMuted(muted)" in scvm)
ok("startControl resets muted (new session audible)",
   "muted = false" in scvm[scvm.index("fun startControl()"):scvm.index("fun stopControl()")])
scs = (ROOT / "app/src/main/java/com/signal/receiver/ui/control/ScreenControlScreen.kt").read_text(encoding="utf-8")
ok("control SOUND: ON/OFF button in the mode row",
   'if (ui.muted) "SOUND: OFF" else "SOUND: ON"' in scs and "vm.setMuted(!ui.muted)" in scs)

# ---- 6. kid-side phone-mute machinery survives (wire compat) ------------
ok("SignalType.mute_toggle still defined",
   "mute_toggle" in (ROOT / "app/src/main/java/com/signal/receiver/model/SignalType.kt").read_text(encoding="utf-8"))
ok("PhoneMuteController still present",
   (ROOT / "app/src/main/java/com/signal/receiver/audio/PhoneMuteController.kt").exists())
ok("SignalHandler still handles mute_toggle",
   "mute_toggle" in (ROOT / "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt").read_text(encoding="utf-8"))
ok("toggleMutePhone() still exists in the VM (hidden, not deleted)",
   "fun toggleMutePhone(" in vm)

# ---- 7. brace balance (delta vs v1.23.55 head — my edits must not change
# the raw {/(/} counts; pre-existing comment-string artifacts stay equal) --
import subprocess as _sp
for rel in [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderRealtimeController.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/control/ScreenControlViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/control/ScreenControlScreen.kt",
]:
    text = (ROOT / rel).read_text(encoding="utf-8")
    head = _sp.run(
        ["git", "-C", str(ROOT), "show", f"a731611:{rel}"],
        capture_output=True, text=True,
    ).stdout
    ok(f"brace delta zero: {rel.split('/')[-1]}",
       text.count("{") - text.count("}") ==
       head.count("{") - head.count("}"))
    ok(f"paren delta zero: {rel.split('/')[-1]}",
       text.count("(") - text.count(")") ==
       head.count("(") - head.count(")"))

# ---- verdict -------------------------------------------------------------
print()
print(f"{passes} passed, {len(fails)} failed")
if fails:
    for f in fails:
        print(f"  FAILED: {f}")
    sys.exit(1)
print("ALL CHECKS PASS")
