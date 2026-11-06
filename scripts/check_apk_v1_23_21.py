#!/usr/bin/env python3
"""v1.23.21 APK delivery proof — the POWER CONSOLE build is really inside
the shipped artifacts (kid + full): the AdminPowers toolbox + every DPM
applier, the admin_power signal + powerCfg doc field, the WRITE_SETTINGS
screen powers with their backup file, the whole Power Console card
surface (hub + every feature title), the write_settings kid chain step,
every prior-release regression marker, the slim size held and our
package intact.
"""
import io
import struct
import sys
import zipfile

APKS = [
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.21-full.apk",
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.21-kid.apk",
]

DEX_MARKERS = [
    # (marker, flavor) — "kid" = only expected in the kid APK (R8 shrink
    # strips the unreachable kid chain from full); "full" = only expected
    # in the full APK; plain bytes = expected in BOTH flavors.
    # --- v1.23.21 the toolbox + the wire ---
    b"Lcom/signal/receiver/admin/AdminPowers;",
    b"admin_power",
    b"powerCfg",
    b"setDevicePowerCfg",
    b"readDevicePowerCfg",
    b"power_unknown_key",
    b"power_bad_payload",
    b"power_bad_value",
    # --- v1.23.21 DPM appliers (method refs on DevicePolicyManager) ---
    b"setMaximumFailedPasswordsForWipe",
    b"setPasswordHistoryLength",
    b"setMaximumTimeToLock",
    b"setScreenCaptureDisabled",
    b"setKeyguardDisabledFeatures",
    b"setAutoTimeRequired",
    b"setPasswordMinimumLength",
    # (WIPE_EXTERNAL_STORAGE is an int flag constant, inlined at compile —
    #  the SD-card erase surfaces instead through the UI marker below.)
    # --- v1.23.21 WRITE_SETTINGS screen powers ---
    b"screen_off_timeout",
    b"stay_on_while_plugged_in",
    b"power_scr_timeout_backup",
    b"write_settings_missing",
    # --- v1.23.21 Power Console card surface ---
    b"Power Console",
    b"Every power the platform offers",
    b"This Phone \xe2\x80\x94 Keep-Alive".decode("utf-8").encode("utf-8"),
    b"Device Admin Powers",
    b"Wrong-PIN Auto-Wipe",
    b"PIN History",
    b"Screen Lock Timeout",
    b"Screen Timeout",
    b"Stay Awake While Charging",
    b"Screen Capture Block",
    b"Fingerprint Unlock Block",
    b"Face Unlock Block",
    b"Smart Lock Block",
    b"Lock-Screen Notifications Block",
    b"Lock-Screen Camera Block",
    b"Lock-Screen Shortcuts Block",
    b"Force Network Time",
    b"Minimum PIN Length",
    b"Also erase SD card / shared storage",
    b"APPLY ON THAT PHONE",
    b"YOUR OWN view of that phone's screen",
    b"sendPower",
    b"PowerViewModel",
    # --- v1.23.21 kid chain step (kid-only shape) ---
    (b"write_settings", "kid"),
    # --- prior-release regression markers ---
    b"Lcom/signal/receiver/admin/SecurityAdmin;",  # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"SignalReceiver::RtOwner",                    # v1.23.20 session power
    b"SignalReceiver::RtOwnerWifi",
    b"SignalReceiver::RealtimeWifi",
    b"SignalReceiver::HeartbeatTick",
    b"Power & Keep-Alive",
    b"oemBackgroundLabel",
    b"=== signal-alarm report ===",                # v1.23.18 CrashGuard
    b"crash_history.log",
    b"TURN credential cache invalidated",          # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                     # v1.23.15 capture gate
    b"ScreenshotHoldService",                      # v1.23.14 escort
    b"armLinkLossDeadline",                        # v1.23.13 link-loss watchdog
    b"setExactAndAllowWhileIdle",                  # heartbeat exact alarm kept
    b"PeerConnectionFactory",                      # WebRTC surface intact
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
        if isinstance(m, tuple):
            marker, _flavor = m
            # kid flavor MUST contain it; full flavor is not required to
            # (the kid chain is unreachable code there and R8 strips it —
            # the established shape since v1.23.16's shrink-only build).
            res = marker in dex if "-kid." in name else True
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker (kid-only): "
                  f"{marker.decode(errors='replace')}")
        else:
            res = m in dex
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode(errors='replace')}")
        ok &= res
    res = ("1.23.21".encode("utf-8") in manifest
           or "1.23.21".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.21")
    ok &= res
    res = not ("1.23.20".encode("utf-8") in manifest
               or "1.23.20".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.20")
    ok &= res
    res = (b"android.permission.WRITE_SETTINGS" in manifest
           or "android.permission.WRITE_SETTINGS".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest declares WRITE_SETTINGS")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
