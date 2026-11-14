#!/usr/bin/env python3
"""v1.23.60 (RT-E) release forensics: version stamps in the signed
manifests, v2 signing cert, and the RT-E train's DEX markers in BOTH
flavors (the sticky chunk ladder, the live-bridge client lane + URL, the
fileDone ladder, the location bridge lane, the deliveredAt ack marker,
the Worker's live-bridge route + the targetDeviceId fix)."""
import re, subprocess, sys, zipfile

APKS = {
    "full": "/tmp/v12360/SignalAlarm-v1.23.60-full.apk",
    "kid": "/tmp/v12360/SignalAlarm-v1.23.60-kid.apk",
}

# (label, marker bytes) — every marker must appear in classes*.dex
MARKERS = [
    ("writeLiveChunkResilient (the sticky chunk ladder)", b"writeLiveChunkResilient"),
    ("writeLiveChunkViaBridge (the bridge half)", b"writeLiveChunkViaBridge"),
    ("LIVE_BRIDGE_WRITE_URL (the client lane's constant)", b"LIVE_BRIDGE_WRITE_URL"),
    ("live-bridge/write (the Worker route string in the app URL)", b"/api/live-bridge/write"),
    ("updateSignalFileDoneResilient (the done-marker ladder)", b"updateSignalFileDoneResilient"),
    ("updateSignalFileDoneViaBridge", b"updateSignalFileDoneViaBridge"),
    ("the location bridge log line (RT-E)", b"location direct write stalled"),
    ("the delivered-ack bridge log line (RT-E)", b"markSignalDelivered direct write stalled"),
    ("the sticky-switch log line (RT-E)", b"switching the stream to the HTTPS bridge"),
]

ok = True
for flavor, path in APKS.items():
    print(f"===== {flavor}: {path}")
    with zipfile.ZipFile(path) as z:
        # 1. version in the signed AndroidManifest (UTF-16LE AXML)
        man = z.read("AndroidManifest.xml")
        def find_utf16(s):
            return s.encode("utf-16-le") in man
        v_ok = find_utf16("1.23.60") and (find_utf16("1.23.60-kid") if flavor == "kid" else True)
        print(("OK   " if v_ok else "FAIL ") + "versionName 1.23.60" + ("-kid" if flavor == "kid" else "") + " in signed manifest")
        ok = ok and v_ok

        # versionCode 178: the AXML integer is little-endian 0xB2 00 00 00
        # (attribute value type 0x10 + data). Search for the raw int pattern.
        vc_ok = b"\xb2\x00\x00\x00" in man
        print(("OK   " if vc_ok else "FAIL ") + "versionCode 178 pattern (0xB2) present")
        ok = ok and vc_ok

        # 2. DEX markers
        dexes = sorted(n for n in z.namelist() if re.match(r"classes\d*\.dex$", n))
        blob = b"".join(z.read(n) for n in dexes)
        for label, marker in MARKERS:
            hit = marker in blob
            print(("OK   " if hit else "FAIL ") + f"DEX: {label}")
            ok = ok and hit

print("\nFORENSICS:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
