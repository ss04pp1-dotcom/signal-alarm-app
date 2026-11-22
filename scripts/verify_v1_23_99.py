#!/usr/bin/env python3
"""v1.23.99 verification — production cert, badging, and STALE-LOCK GUARD DEX markers."""
import subprocess, sys

APKS = {
    "full": "/home/z/my-project/signal-alarm-app-check/app/build/outputs/apk/full/release/app-full-release.apk",
    "kid":  "/home/z/my-project/signal-alarm-app-check/app/build/outputs/apk/kid/release/app-kid-release.apk",
}
AAPT = "/home/z/android-sdk/build-tools/36.0.0/aapt"
APKSIGNER = "/home/z/android-sdk/build-tools/36.0.0/apksigner"
CERT_SHA256 = "9C:D0:F9:F5:0B:B0:05:11:CF:A1:41:10:13:EF:6D:30:C7:4A:46:F1:45:8D:99:D5:94:11:18:86:8F:4B:D6:20"
# v1.23.99 STALE-LOCK GUARD markers — the log line and the constant must be in the DEX.
DEX_MARKERS = [
    "window; NOT locking (stale)",          # the stale-skip log line (kid-side handler)
    "Lock signal ",                          # its prefix
    "Device admin (needed for remote screen lock)",  # the lock branch itself (regression pin)
]

def sh(cmd):
    return subprocess.run(cmd, capture_output=True, text=True).stdout

def dex_strings(apk):
    # strings over the whole zip entry stream via python (unzip -p | strings equivalent)
    import zipfile, re
    out = set()
    with zipfile.ZipFile(apk) as z:
        for n in z.namelist():
            if n.endswith(".dex"):
                data = z.read(n)
                for m in re.finditer(rb"[\x20-\x7e]{8,}", data):
                    out.add(m.group().decode("ascii", "ignore"))
    return out

ok = True
for flavor, apk in APKS.items():
    badging = sh([AAPT, "dump", "badging", apk])
    name = [l for l in badging.splitlines() if l.startswith("package:")]
    print(f"[{flavor}] {name[0] if name else 'NO PACKAGE LINE'}")
    ver_ok = "versionCode='217'" in badging and "versionName='1.23.99" in badging
    print(f"[{flavor}] version 1.23.99 / 217: {'PASS' if ver_ok else 'FAIL'}")
    ok &= ver_ok

    cert = sh([APKSIGNER, "verify", "--print-certs", apk])
    cert_ok = CERT_SHA256 in cert or CERT_SHA256.replace(":", "").lower() in cert.lower()
    print(f"[{flavor}] production cert: {'PASS' if cert_ok else 'FAIL'}")
    ok &= cert_ok

    strings = dex_strings(apk)
    for marker in DEX_MARKERS:
        found = any(marker in s for s in strings)
        print(f"[{flavor}] DEX marker {marker!r}: {'PASS' if found else 'FAIL'}")
        ok &= found

print("ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
