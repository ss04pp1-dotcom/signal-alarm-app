#!/usr/bin/env python3
"""v1.23.97 release verification: badging, signature, DEX fix markers.
Mirrors the publish_release_v1_23_96.py checks (CI is billing-blocked)."""
import subprocess, zipfile, re, sys, shutil, os

REPO_DIR = "/home/z/my-project/signal-alarm-app-check"
VERSION = "1.23.97"
PRODUCTION_CERT_SHA256 = "9cd0f9f50bb00511cfa1411013ef6d30c74a46f1458d99d5941118868f4bd620"

def main():
    src = {
        "full": f"{REPO_DIR}/app/build/outputs/apk/full/release/app-full-release.apk",
        "kid": f"{REPO_DIR}/app/build/outputs/apk/kid/release/app-kid-release.apk",
    }
    os.makedirs(f"{REPO_DIR}/release", exist_ok=True)
    ok = True
    for flavor, path in src.items():
        out = f"{REPO_DIR}/release/SignalAlarm-{VERSION}-{flavor}.apk"
        shutil.copy(path, out)
        z = zipfile.ZipFile(out)
        dex = b"".join(z.read(n) for n in z.namelist() if n.endswith(".dex"))

        # 1. v1.23.97 fix markers — the (source x rate) LIVE-audio ladder.
        checks = {
            "ladder class": b"LiveAudioLadder",
            "historical default rung": b"MIC@8000",
            "native-rate rescue rung": b"MIC@16000",
            "EMUI policy rungs (VR)": b"VOICE_RECOGNITION@16000",
            "EMUI policy rungs (camcorder)": b"CAMCORDER@16000",
            "WebRTC-proven rung": b"VOICE_COMMUNICATION@16000",
            "media-profile last rung": b"MIC@48000",
            "unsupported-rate skip": b"unsupported on this HAL",
            "first-chunk validation (silence)": b"delivered digital silence",
            "first-chunk validation (no frames)": b"produced no frames",
            "wire fold success log": b"(wire 8000 Hz)",
            "old 3-rung-only ladder gone": b"live audio: mic opened via MIC\x00",  # must be ABSENT
        }
        for name, needle in checks.items():
            present = needle in dex
            expected = name != "old 3-rung-only ladder gone"
            status = "OK " if present == expected else "MISSING"
            if present != expected:
                ok = False
            print(f"  [{status}] {flavor}: {name}")

        # 2. Badging: versionCode 215 / versionName 1.23.97
        badging = subprocess.run(
            ["/home/z/my-project/android-sdk/build-tools/36.0.0/aapt", "dump", "badging", out],
            capture_output=True, text=True).stdout
        m = re.search(r"versionCode='(\d+)' versionName='([^']+)'", badging)
        if not m or m.group(1) != "215" or not m.group(2).startswith(VERSION):
            print(f"  [MISSING] {flavor}: badging {m.groups() if m else None}")
            ok = False
        else:
            print(f"  [OK ] {flavor}: badging {m.group(1)}/{m.group(2)}")

        # 3. Production certificate (key-rotation continuity)
        certs = subprocess.run(
            ["/home/z/my-project/android-sdk/build-tools/36.0.0/apksigner", "verify",
             "--print-certs", out], capture_output=True, text=True).stdout
        if PRODUCTION_CERT_SHA256 not in certs:
            print(f"  [MISSING] {flavor}: production cert")
            ok = False
        else:
            print(f"  [OK ] {flavor}: production cert 9C:D0:F9:...:D6:20")

        # 4. Zip integrity
        bad = z.testzip()
        if bad is not None:
            print(f"  [MISSING] {flavor}: zip corrupt at {bad}")
            ok = False
        else:
            print(f"  [OK ] {flavor}: zip integrity clean")

    print("ALL PASS" if ok else "FAILED")
    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()
