#!/usr/bin/env python3
"""Forensics for v1.23.57 (the full-audit train): verify manifests, v2
signing, zip integrity, and the train's DEX markers in BOTH flavors."""
import os
import re
import subprocess
import sys
import zipfile

TAG = "v1.23.57"
OUT = "/home/z/my-project/download"
AAPT = "/tmp/my-project/android-sdk/build-tools/36.0.0/aapt2"
APKSIGNER_JAR = "/tmp/my-project/android-sdk/build-tools/36.0.0/lib/apksigner.jar"
EXPECT_CERT = "9cd0f9f50bb00511cfa1411013ef6d30c74a46f1458d99d5941118868f4bd620"


def main():
    paths = {
        "full": os.path.join(OUT, f"SignalAlarm-{TAG}-full.apk"),
        "kid": os.path.join(OUT, f"SignalAlarm-{TAG}-kid.apk"),
    }
    ok = True
    for flavor, p in paths.items():
        if not os.path.exists(p):
            print(f"MISSING {p}")
            return 1
        print(f"{flavor}: {os.path.getsize(p)} bytes")

    # a) manifest versions
    for flavor, p in paths.items():
        dump = subprocess.run([AAPT, "dump", "badging", p], capture_output=True, text=True).stdout
        m = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", dump)
        want = "1.23.57" if flavor == "full" else "1.23.57-kid"
        vok = m and m.group(2) == "175" and m.group(3) == want
        print(f"  {flavor}: code={m.group(2) if m else '?'} name={m.group(3) if m else '?'} -> {'OK' if vok else 'MISMATCH'}")
        ok = ok and bool(vok)

    # b) zip integrity
    for flavor, p in paths.items():
        zt = subprocess.run(["python3", "-c",
                             "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1]); sys.exit(1 if z.testzip() else 0)", p])
        print(f"  {flavor}: zip integrity {'OK' if zt.returncode == 0 else 'FAIL'}")
        ok = ok and zt.returncode == 0

    # c) v2 signing + cert
    for flavor, p in paths.items():
        sv = subprocess.run(["java", "-jar", APKSIGNER_JAR, "verify", "--print-certs", "-v", p],
                            capture_output=True, text=True)
        v2 = re.search(r"Verified using v2 scheme[^:]*: true", sv.stdout) is not None
        sha = re.search(r"SHA-256 digest: ([0-9a-f]+)", sv.stdout)
        cert_ok = sha and sha.group(1) == EXPECT_CERT
        print(f"  {flavor}: rc={sv.returncode} v2={v2} cert={'OK(C1-rotated)' if cert_ok else sha.group(1) if sha else '?'}")
        ok = ok and v2 and sv.returncode == 0 and bool(cert_ok)

    # d) the v1.23.57 audit train's DEX markers (extracted classes*.dex
    #    string pools + symbol tables — the raw-APK search hits deflation)
    markers = {
        "S-1 tracking switch handler": "handleTargetSwitch",
        "S-1 active-device accessor": "activeDeviceId",
        "S-4 live session device pin": "liveDeviceId",
        "S-8 result-bar guard": "resultBarStillWaiting",
        "F-6 atomic .bak ladder": "keepLastGoodAndRetryRename",
        "A-3 volume restore": "restoreVolumeIfMine",
        "A-4 camera kill salvage": "camera_service_killed",
        "U-3 guide toggle label": "GUIDE: ON",
        "U-7 frame decode mutex": "frameDecodeMutex",
    }
    for flavor, p in paths.items():
        with zipfile.ZipFile(p) as z:
            dexes = [z.read(n) for n in z.namelist() if n.startswith("classes") and n.endswith(".dex")]
        blob = b"".join(dexes)
        print(f"  {flavor}: {len(dexes)} dex, {len(blob)} bytes")
        for label, needle in markers.items():
            found = needle.encode("utf-8") in blob
            print(f"  {flavor}: DEX[{label}] {'FOUND' if found else 'ABSENT'}")
            ok = ok and found

    print("\nFORENSICS:", "ALL PASS" if ok else "ISSUES FOUND")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
