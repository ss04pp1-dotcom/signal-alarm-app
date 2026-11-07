#!/usr/bin/env python3
"""v1.23.25 APK delivery proof — the WAKE-TIMEOUT AUTOPSY fix is really
inside the shipped artifacts (kid + full): the v1.23.25 marker string
(the wake-timeout failure log added by the fix) ships in BOTH flavors,
every v1.23.16..v1.23.24 regression marker rides along, the RESTORE
shape holds (>= 30 MB, >= 45,000 descriptors, kid chain unshrunk), and
the manifest carries 1.23.25 with no stale version.

Run: python3 check_apk_v1_23_25.py
(uses the APKs fetched into scripts/ by fetch_release_v1_23_25.py)
"""
import io
import struct
import sys
import zipfile

PATHS = {
    "full": "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.25-full.apk",
    "kid": "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.25-kid.apk",
}


def u(s):
    return s.encode("utf-8")


# v1.23.25 THE FIX — the one NEW runtime string the fix block adds (the
# onFailure log of the terminal status write in the wake watchdog).
FIX_MARKERS = [
    b"wake-timeout status write failed",
]

DEX_MARKERS = [
    # --- v1.23.25 fix marker is checked separately below (FIX_MARKERS) ---
    # --- v1.23.23 the ack-follow (the green lie fix) ---
    u("Sent \u2014 waiting for that phone to confirm\u2026"),
    u("Saved, but the phone is unreachable right now"),
    u("That phone refused this power: "),
    # --- v1.23.23 the reason translator ---
    u("Device admin is OFF on that phone"),
    u('has not granted "Modify system settings"'),
    u("that phone rejected the PIN"),
    # --- v1.23.23 the ADMIN HEALTH card ---
    u("DEVICE ADMIN IS OFF on that phone"),
    u("Last check-in on that phone refused:"),
    u("powerErr"),
    u("powerErrAt"),
    # --- the wire is UNCHANGED (no new signal type) ---
    b"ctl:",
    b"ctl_ok:",
    b"ctl_fail:",
    b"admin_power",
    # --- prior-release regression markers ---
    b"unlock_gestures",                              # v1.23.22
    b"WATCH THE FEED BELOW",
    b"Lcom/signal/receiver/admin/AdminPowers;",      # v1.23.21
    b"Power Console",
    b"APPLY ON THAT PHONE",
    b"screen_off_timeout",
    b"stay_on_while_plugged_in",
    b"Lcom/signal/receiver/admin/SecurityAdmin;",   # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"SignalReceiver::RtOwner",                     # v1.23.20 session power
    b"SignalReceiver::HeartbeatTick",
    b"oemBackgroundLabel",
    b"=== signal-alarm report ===",                 # v1.23.18 CrashGuard
    b"crash_history.log",
    b"TURN credential cache invalidated",           # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                      # v1.23.15 capture gate
    b"ScreenshotHoldService",                       # v1.23.14 escort
    b"armLinkLossDeadline",                         # v1.23.13 link-loss watchdog
    b"PeerConnectionFactory",                       # WebRTC surface intact
    b"The other phone did not respond",             # the wake-timeout text
    #                                                  itself (fix context)
]

RESTORE_MARKERS = [
    b"power err merge failed",   # mergePowerErr writer
    b"write_settings",           # the kid chain step key
    b"requestDeviceAdmin",       # the kid chain admin step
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


def main():
    ok = True
    for kind in ("full", "kid"):
        data = open(PATHS[kind], "rb").read()
        zf = zipfile.ZipFile(io.BytesIO(data))
        print(f"\n{kind} — {round(len(data) / 1048576, 2)} MB")
        dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
        dex = b"".join(zf.read(n) for n in dex_names)
        manifest = zf.read("AndroidManifest.xml")

        res = 30 * 1048576 <= len(data) <= 40 * 1048576
        print(f"  [{'PASS' if res else 'FAIL'}] FULL size restored "
              f"(30-40 MB; now {round(len(data)/1048576, 2)} MB)")
        ok &= res
        total, ours = count_ours(dex_names, zf)
        res = total >= 45_000
        print(f"  [{'PASS' if res else 'FAIL'}] library mountain restored "
              f">= 45,000 descriptors (now {total})")
        ok &= res
        res = ours >= 2_101
        print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 2,101 "
              f"(the v1.23.24 count; now {ours})")
        ok &= res
        for m in FIX_MARKERS:
            res = m in dex
            print(f"  [{'PASS' if res else 'FAIL'}] v1.23.25 FIX marker: "
                  f"{m.decode('utf-8', 'replace')}")
            ok &= res
        for m in DEX_MARKERS:
            res = m in dex
            shown = m.decode("utf-8", "replace")
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {shown}")
            ok &= res
        for m in RESTORE_MARKERS:
            res = m in dex
            print(f"  [{'PASS' if res else 'FAIL'}] restore marker "
                  f"(kid chain ships unshrunk): {m.decode('utf-8', 'replace')}")
            ok &= res
        res = ("1.23.25".encode("utf-8") in manifest
               or "1.23.25".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.25")
        ok &= res
        res = not ("1.23.24".encode("utf-8") in manifest
                   or "1.23.24".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.24")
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


if __name__ == "__main__":
    main()
