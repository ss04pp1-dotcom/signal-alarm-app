#!/usr/bin/env python3
"""v1.23.26 APK delivery proof — the ANSWER-DELIVERY HARDENING build is
really inside the shipped artifacts (kid + full): the answer receipt diag,
the honest offer/answer publish texts, the new readSession/consume method
names, the v1.23.25 wake-timeout write riding along, every prior-release
regression marker, the restored (~34 MB) packaging and our package intact.

Works on the LOCAL copies in /home/z/my-project/download/.
"""
import io
import struct
import sys
import zipfile

EM = "\u2014"   # em dash

APKS = {
    "full": "/home/z/my-project/download/SignalAlarm-v1.23.26-full.apk",
    "kid": "/home/z/my-project/download/SignalAlarm-v1.23.26-kid.apk",
}

DEX_MARKERS = [
    # --- v1.23.26 the answer receipt + honest publishes (string literals) ---
    (f"answer received {EM} negotiating ICE").encode("utf-8"),
    (f"offer publish FAILED {EM} this phone could not ").encode("utf-8"),
    b"offer publish failed ",
    b"answer publish failed ",
    b"Could not deliver the connection answer to the other phone",
    (f"a network problem on THIS phone. Try again.").encode("utf-8"),
    # --- v1.23.26 the polling safety net + consume paths (method names —
    #     minify is OFF since the v1.23.24 restore, so all names survive) ---
    b"readSession",
    b"consumeSessionSnapshot",
    b"consumeSnapshot",
    b"toRtSession",
    # --- v1.23.25 wake-timeout autopsy riding along ---
    b"wake-timeout status write failed",
    # --- the wire is UNCHANGED (no new signal type) ---
    b"ctl:",
    b"ctl_ok:",
    b"ctl_fail:",
    b"admin_power",
    # --- prior-release regression markers ---
    b"Sent \xe2\x80\x94 waiting for that phone to confirm",  # v1.23.23 (em dash)
    b"DEVICE ADMIN IS OFF on that phone",
    b"powerErr",
    b"unlock_gestures",                              # v1.23.22
    b"WATCH THE FEED BELOW",
    b"Lcom/signal/receiver/admin/AdminPowers;",      # v1.23.21
    b"Power Console",
    b"APPLY ON THAT PHONE",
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
]

KID_ONLY_MARKERS = [
    b"power err merge failed",
    b"write_settings",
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
    for kind, path in APKS.items():
        data = open(path, "rb").read()
        zf = zipfile.ZipFile(io.BytesIO(data))
        print(f"\n{kind} — {round(len(data) / 1048576, 2)} MB")
        dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
        dex = b"".join(zf.read(n) for n in dex_names)
        manifest = zf.read("AndroidManifest.xml")

        res = 30 * 1048576 < len(data) < 40 * 1048576
        print(f"  [{'PASS' if res else 'FAIL'}] restored size band 30-40 MB "
              f"({round(len(data)/1048576, 2)})")
        ok &= res
        total, ours = count_ours(dex_names, zf)
        res = ours >= 2_100
        print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 2,100 "
              f"(now {ours}; total {total})")
        ok &= res
        for m in DEX_MARKERS:
            res = m in dex
            shown = m.decode("utf-8", "replace")
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {shown}")
            ok &= res
        if kind == "kid":
            for m in KID_ONLY_MARKERS:
                res = m in dex
                print(f"  [{'PASS' if res else 'FAIL'}] DEX marker (kid-only): "
                      f"{m.decode('utf-8', 'replace')}")
                ok &= res
        res = ("1.23.26".encode("utf-8") in manifest
               or "1.23.26".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.26")
        ok &= res
        res = not ("1.23.25".encode("utf-8") in manifest
                   or "1.23.25".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.25")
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
