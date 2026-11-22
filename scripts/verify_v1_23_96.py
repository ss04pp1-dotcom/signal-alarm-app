#!/usr/bin/env python3
"""v1.23.96 release verification: badging, signature, DEX fix markers.
Mirrors the publish_release_v1_23_92.py checks (CI is billing-blocked)."""
import subprocess, zipfile, re, sys, shutil, os

REPO_DIR = "/home/z/my-project/signal-alarm-app-check"
VERSION = "1.23.96"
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
        manifest = z.read("AndroidManifest.xml")

        # 1. Version markers in DEX (from the badging-equivalent: version is in resources.arsc;
        #    assert the code markers instead)
        checks = {
            # v1.23.96 fix markers:
            "nominatim reverse (fast tier)": b"nominatim.openstreetmap.org/reverse",
            "bengali accept-language": b"accept-language=bn,en",
            "two-tier resolveAreaName": b"resolveAreaName",
            "parseNominatim marker": b"nominatim failed: ",
            "loading chip": b"LOADING AREA NAMES",
            "honest unavailable chip": b"AREA NAMES UNAVAILABLE",
            "1:1 button": b"1:1",
            "fit button": b"FIT",
            "rotating mirror cursor": b"private.coffee",
            "fifth mirror": b"overpass.osm.ch",
            "overpass tier intact": b"overpass-api.de",
        }
        for name, needle in checks.items():
            found = needle in dex
            print(f"[{flavor}] {'PASS' if found else 'FAIL'}: {name}")
            ok &= found

        # 2. Signing cert via apksigner equivalent: keytool on the extracted cert
        #    (use python cryptography on the APK v2 block is complex; use keytool path)
        tmp = f"/tmp/v96_{flavor}.apk"
        shutil.copy(out, tmp)
        r = subprocess.run(
            ["/home/z/android-sdk/build-tools/36.0.0/apksigner", "verify", "--print-certs", tmp],
            capture_output=True, text=True)
        cert_ok = PRODUCTION_CERT_SHA256 in r.stdout.lower()
        print(f"[{flavor}] {'PASS' if cert_ok else 'FAIL'}: production signing cert")
        ok &= cert_ok

        # 3. Package + version via aapt2 badging
        r = subprocess.run(
            ["/home/z/android-sdk/build-tools/36.0.0/aapt2", "dump", "badging", tmp],
            capture_output=True, text=True)
        pkg_ok = "package: name='com.self.signalalarm'" in r.stdout
        expected_vn = VERSION + ("-kid" if flavor == "kid" else "")
        vn_ok = f"versionName='{expected_vn}'" in r.stdout
        vc_ok = "versionCode='214'" in r.stdout
        launch_ok = "launchable-activity" in r.stdout
        for name, val in [("package id", pkg_ok), (f"versionName {expected_vn}", vn_ok),
                          ("versionCode 214", vc_ok), ("launchable activity", launch_ok)]:
            print(f"[{flavor}] {'PASS' if val else 'FAIL'}: {name}")
            ok &= val

        # 4. Zip integrity
        bad = z.testzip()
        print(f"[{flavor}] {'PASS' if bad is None else 'FAIL'}: zip integrity")
        ok &= bad is None
        print(f"[{flavor}] size: {os.path.getsize(out):,} bytes")
    print("\n" + ("ALL CHECKS PASS" if ok else "SOME CHECKS FAILED"))
    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()
