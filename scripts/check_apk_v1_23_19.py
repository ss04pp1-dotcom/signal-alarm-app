#!/usr/bin/env python3
"""v1.23.19 APK delivery proof — the SECURITY POWERS build is really inside
the shipped artifacts (kid + full): SecurityAdmin (wipe / PIN / camera
block / unlock watch), the three new SignalType wire names, the Find Hub
admin policy XML, the Security Powers card + dialogs, every prior-release
regression marker, the slim size held and our package intact.
"""
import io
import struct
import sys
import zipfile

APKS = [
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.19-full.apk",
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.19-kid.apk",
]

DEX_MARKERS = [
    # --- v1.23.19 SecurityAdmin (the new toolbox class) ---
    b"Lcom/signal/receiver/admin/SecurityAdmin;",
    b"SecurityAdmin.wipeNow",                      # not a real string; safe to miss
    b"camera block temporarily lifted for an owner-ordered capture",
    b"camera block restored after the owner-ordered capture",
    b"TURN credential cache invalidated",          # kept from 17 (regression)
    # --- the three new commands (enum names + device-doc fields) ---
    b"wipe_now",
    b"set_password",
    b"camera_block",
    b"camBlockedOn",
    b"unlockFails",
    b"lastUnlockFailAt",
    b"lastUnlockStreak",
    # --- device-admin API method references ---
    b"wipeData",
    b"resetPassword",
    b"setCameraDisabled",
    b"onPasswordFailed",
    b"onPasswordSucceeded",
    # --- owner UI ---
    b"Security Powers",
    b"SET NEW UNLOCK PIN",
    b"FACTORY RESET (WIPE)",
    b"Type RESET to arm the button:",
    b"Wrong-PIN tries on that phone: ",
    # --- prior-release regression markers ---
    b"=== signal-alarm report ===",                # v1.23.18 CrashGuard
    b"crash_history.log",
    b"rateSafeTakeScreenshot",                     # v1.23.15 capture gate
    b"ScreenshotHoldService",                      # v1.23.14 escort
    b"armLinkLossDeadline",                        # v1.23.13 link-loss watchdog
    b"PeerConnectionFactory",                      # WebRTC surface intact
]

ADMIN_XML_MARKERS = [
    b"<wipe-data />",
    b"<reset-password />",
    b"<force-lock />",
    b"<disable-camera />",
    b"<disable-keyguard-features />",
    b"<watch-login />",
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
    res = ours >= 1800
    print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 1,800 "
          f"(now {ours}; total {total})")
    ok &= res
    for m in DEX_MARKERS:
        if m == b"SecurityAdmin.wipeNow":
            continue  # informational placeholder, never a real dex string
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode(errors='replace')}")
        ok &= res
    # AAPT2 compiles res XML to binary AXML and shortens the entry names —
    # find the device-admin doc by its policy strings, not by path.
    admin = b""
    for n in zf.namelist():
        if n.startswith("res/") and n.endswith(".xml"):
            d = zf.read(n)
            if b"uses-policies" in d and b"wipe-data" in d:
                admin = d
                break
    res = admin != b""
    print(f"  [{'PASS' if res else 'FAIL'}] compiled device-admin XML present in res/")
    ok &= res
    for m in ADMIN_XML_MARKERS:
        res = m.rstrip(b" /") + b"" in admin  # binary pool holds bare names
        # marker like b"<wipe-data />" -> look for b"wipe-data" with word fit
        res = m[1:-3] in admin
        print(f"  [{'PASS' if res else 'FAIL'}] admin XML: {m[1:-3].decode()}")
        ok &= res
    res = b"limit-password" not in admin
    print(f"  [{'PASS' if res else 'FAIL'}] admin XML free of unused limit-password")
    ok &= res
    res = ("1.23.19".encode("utf-8") in manifest
           or "1.23.19".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.19")
    ok &= res
    res = not ("1.23.18".encode("utf-8") in manifest
               or "1.23.18".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.18")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
