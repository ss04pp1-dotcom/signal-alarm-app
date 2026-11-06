#!/usr/bin/env python3
"""v1.23.20 APK delivery proof — the POWER & KEEP-ALIVE build is really
inside the shipped artifacts (kid + full): the owner-side session power
(RealtimeClient wake + Wi-Fi lock), the kid-side Wi-Fi lock, the heartbeat
tick wake lock, the exact-alarm repair page, the Data Saver check + page,
the OEM background-settings walk (incl. the new Huawei Protected Apps
component), the Power & Keep-Alive Settings card, the kid chain steps,
the remote dataSaver perm key + picker flag, every prior-release
regression marker, the slim size held and our package intact.
"""
import io
import struct
import sys
import zipfile

APKS = [
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.20-full.apk",
    "/home/z/my-project/signal-alarm-app/scripts/_apk_SignalAlarm-v1.23.20-kid.apk",
]

DEX_MARKERS = [
    # (marker, flavor) — flavor "kid" = only expected in the kid APK
    # (R8 shrink-only removes the unreachable kid chain from full).
    # Plain bytes = expected in BOTH flavors.
    # --- v1.23.20 wake / Wi-Fi lock tags (string constants) ---
    b"SignalReceiver::RtOwner",                  # owner session wake lock
    b"SignalReceiver::RtOwnerWifi",              # owner session Wi-Fi lock
    b"SignalReceiver::RealtimeWifi",             # kid session Wi-Fi lock
    b"SignalReceiver::HeartbeatTick",            # heartbeat tick wake lock
    # --- v1.23.20 owner RealtimeClient power methods ---
    b"acquireSessionPower",
    b"releaseSessionPower",
    b"wifiLockMode",
    # --- v1.23.20 PermissionManager additions ---
    b"openExactAlarmSettings",
    b"isDataSaverExempt",
    b"openDataSaverSettings",
    b"oemBackgroundLabel",
    b"android.settings.REQUEST_SCHEDULE_EXACT_ALARM",
    b"android.settings.IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS",
    b"com.huawei.systemmanager.optimize.process.ProtectActivity",
    # --- v1.23.20 Settings Power & Keep-Alive card ---
    b"Power & Keep-Alive",
    b"Exact Alarms (Alarms & reminders)",
    b"Background Data (Data Saver off)",
    b"Background / auto-start settings",
    b"Auto-start / protected apps (Huawei)",
    b"Background power (vivo)",
    # --- v1.23.20 kid chain steps (kid-only markers: R8 shrink-only
    # strips the unreachable kid chain from the FULL flavor — same shape
    # as every prior chain key, e.g. emui_autostart) ---
    (b"exact_alarms", "kid"),
    (b"data_saver", "kid"),
    b"dataSaver",
    b"Data saver on",
    # --- prior-release regression markers ---
    b"Lcom/signal/receiver/admin/SecurityAdmin;",  # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"=== signal-alarm report ===",              # v1.23.18 CrashGuard
    b"crash_history.log",
    b"TURN credential cache invalidated",        # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                   # v1.23.15 capture gate
    b"ScreenshotHoldService",                    # v1.23.14 escort
    b"armLinkLossDeadline",                      # v1.23.13 link-loss watchdog
    b"setExactAndAllowWhileIdle",                # heartbeat exact alarm kept
    b"PeerConnectionFactory",                    # WebRTC surface intact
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
    res = ("1.23.20".encode("utf-8") in manifest
           or "1.23.20".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.20")
    ok &= res
    res = not ("1.23.19".encode("utf-8") in manifest
               or "1.23.19".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.19")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
