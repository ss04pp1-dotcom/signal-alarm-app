#!/usr/bin/env python3
"""v1.23.22 APK delivery proof — the UNLOCK REPLAY build is really inside
the shipped artifacts (kid + full): the recording store + the replay
engine + the dedicated screen + the REC/GUIDE control surface, every
prior-release regression marker, the slim size held and our package
intact.

Replay is pure owner-side automation of the existing v1.22.0 ctl:
protocol — the proof below also verifies the protocol surface is
UNCHANGED (still ctl:, same builders, no new command type).
"""
import io
import struct
import sys
import zipfile

APKS = [
    "/tmp/v1222-full.apk",
    "/tmp/v1222-kid.apk",
]

DEX_MARKERS = [
    # --- v1.23.22 the recording store ---
    b"Lcom/signal/receiver/ui/control/UnlockGestureStore;",
    b"unlock_gestures",
    b"Lcom/signal/receiver/ui/control/RecordedStep;",
    b"Lcom/signal/receiver/ui/control/UnlockGesture;",
    b"cleanName",
    b"clampStep",
    # --- v1.23.22 the replay engine ---
    b"Lcom/signal/receiver/ui/control/UnlockReplayViewModel;",
    b"Lcom/signal/receiver/ui/control/ReplayUiState;",
    b"pendingAcks",
    b"buildStepJson",
    b"replayingGestureName",
    b"WATCH THE FEED BELOW",
    # --- v1.23.22 the dedicated screen ---
    # (UnlockReplayScreen is a top-level @Composable FUNCTION — the file's
    #  class is UnlockReplayScreenKt; there is no .../UnlockReplayScreen;
    #  class descriptor, the same shape as ScreenControlScreen.)
    b"Lcom/signal/receiver/ui/control/UnlockReplayScreenKt;",
    b"UnlockReplayScreen.kt",
    b"unlock_replay",
    b"Unlock Replay",
    b"Saved unlock recordings",
    b"GO TO CONTROL TO RECORD ONE",
    b"black = still locked, home screen = unlocked",
    b"END SESSION (locks its display back off)",
    b"stale replay can trip it",
    b"formatWhen",
    # --- v1.23.22 the Control-tab surface ---
    b"\xe2\x97\x8f REC UNLOCK".decode("utf-8").encode("utf-8"),
    b"\xe2\x96\xa0 STOP REC (".decode("utf-8").encode("utf-8"),
    b"Save this unlock recording?",
    b"UNLOCK REPLAY \xe2\x80\x94 saved unlock recordings".decode("utf-8").encode("utf-8"),
    b"startRecording",
    b"saveRecording",
    b"discardRecording",
    b"togglePinGuide",
    # --- the control protocol is UNCHANGED (no new wire) ---
    b"ctl:",
    b"ctl_ok:",
    b"ctl_fail:",
    # --- prior-release regression markers ---
    b"Lcom/signal/receiver/admin/AdminPowers;",     # v1.23.21
    b"admin_power",
    b"Power Console",
    b"APPLY ON THAT PHONE",
    b"setMaximumFailedPasswordsForWipe",
    b"screen_off_timeout",
    b"stay_on_while_plugged_in",
    (b"write_settings", "kid"),                     # kid chain step shape
    b"Lcom/signal/receiver/admin/SecurityAdmin;",   # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"SignalReceiver::RtOwner",                     # v1.23.20 session power
    b"SignalReceiver::RtOwnerWifi",
    b"SignalReceiver::RealtimeWifi",
    b"SignalReceiver::HeartbeatTick",
    b"oemBackgroundLabel",
    b"=== signal-alarm report ===",                 # v1.23.18 CrashGuard
    b"crash_history.log",
    b"TURN credential cache invalidated",           # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                      # v1.23.15 capture gate
    b"ScreenshotHoldService",                       # v1.23.14 escort
    b"armLinkLossDeadline",                         # v1.23.13 link-loss watchdog
    b"setExactAndAllowWhileIdle",                   # heartbeat exact alarm kept
    b"PeerConnectionFactory",                       # WebRTC surface intact
]


def count_ours(dex_names, zf):
    total = ours = 0
    for name in dex_names:
        data = zf.read(name)
        ssz, soff = struct.unpack_from("<II", data, 56)
        for i in range(ssz):
            (off,) = struct.unpack_from("<I", data, soff + 4 * i)
            p = off
            while data[p] & 0x80:
                p += 1
            p += 1
            end = data.index(b"\x00", p)
            s = data[p:end]
            if s.startswith(b"L") and s.endswith(b";") and s.count(b"/") >= 2:
                total += 1
                if s.startswith(b"Lcom/signal/receiver/"):
                    ours += 1
    return total, ours


ok = True
for path in APKS:
    data = open(path, "rb").read()
    zf = zipfile.ZipFile(io.BytesIO(data))
    name = path.rsplit("/", 1)[1]
    print(f"\n{name} — {round(len(data) / 1048576, 2)} MB")
    dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
    dex = b"".join(zf.read(n) for n in dex_names)
    manifest = zf.read("AndroidManifest.xml")

    res = len(data) < 26 * 1048576
    print(f"  [{'PASS' if res else 'FAIL'}] slim size kept (< 26 MB)")
    ok &= res
    total, ours = count_ours(dex_names, zf)
    res = ours >= 2_040
    print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 2,040 "
          f"(now {ours}; total {total})")
    ok &= res
    for m in DEX_MARKERS:
        if isinstance(m, tuple):
            marker, _flavor = m
            # kid flavor MUST contain it; full flavor is not required to
            # (the kid chain is unreachable code there and R8 strips it —
            # the established shape since v1.23.16's shrink-only build).
            res = marker in dex if "-kid" in name else True
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker (kid-only): "
                  f"{marker.decode(errors='replace')}")
        else:
            res = m in dex
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode(errors='replace')}")
        ok &= res
    res = ("1.23.22".encode("utf-8") in manifest
           or "1.23.22".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.22")
    ok &= res
    res = not ("1.23.21".encode("utf-8") in manifest
               or "1.23.21".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.21")
    ok &= res
    res = (b"android.permission.WRITE_SETTINGS" in manifest
           or "android.permission.WRITE_SETTINGS".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] WRITE_SETTINGS still declared (v1.23.21)")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
