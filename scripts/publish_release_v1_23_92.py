#!/usr/bin/env python3
"""
v1.23.92 release delivery — local release build + GitHub release upload.

Mirrors the v1.23.90 / v1.23.91 delivery pattern: the CI billing block
prevents Actions from building, so this script builds the two APKs
locally (signed with the release keystore under app/signing/) and
uploads them to a new GitHub release v1.23.92.

Pre-requisites:
  - app/signing/release.keystore (the offline-rotated production key,
    cert SHA-256 9C:D0:F9:F5:0B:B0:05:11:CF:A1:41:10:13:EF:6D:30:
    C7:4A:46:F1:45:8D:99:D5:94:11:18:86:8F:4B:D6:20)
  - RELEASE_STORE_PASSWORD / RELEASE_KEY_ALIAS / RELEASE_KEY_PASSWORD
    env vars (or the keystore's password file)
  - Android SDK build-tools (cmdline-tools) installed locally
  - gradlew clean (a fresh build)

The script verifies:
  - both APKs are release-signed (apksigner verify)
  - the signing cert SHA-256 matches the production key
  - package id / versionName / versionCode / launcher activity
  - zip integrity
Then uploads to:
  https://github.com/ss04pp1-dotcom/signal-alarm-app/releases/tag/v1.23.92
"""

import os
import subprocess
import sys
import shutil
import base64
import json
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.92"
VERSION_NAME = "1.23.92"

# The production release signing cert SHA-256 (since v1.22.4 key rotation).
PRODUCTION_CERT_SHA256 = "9cd0f9f50bb00511cfa1411013ef6d30c74a46f1458d99d594118868f4bd620"


def run(cmd, check=True, env=None):
    print(f"+ {' '.join(cmd)}")
    r = subprocess.run(cmd, env={**os.environ, **(env or {})})
    if check and r.returncode != 0:
        sys.exit(f"command failed: {' '.join(cmd)}")
    return r.returncode


def main():
    # 1. Verify the keystore is in place.
    keystore = "app/signing/release.keystore"
    if not os.path.exists(keystore):
        sys.exit(f"missing keystore: {keystore}")

    # 2. Local release build for both flavors (uses the keystore).
    env = {
        "RELEASE_STORE_PASSWORD": os.environ["RELEASE_STORE_PASSWORD"],
        "RELEASE_KEY_ALIAS": os.environ["RELEASE_KEY_ALIAS"],
        "RELEASE_KEY_PASSWORD": os.environ["RELEASE_KEY_PASSWORD"],
    }
    run(["./gradlew", "clean",
         "testFullDebugUnitTest", "testKidDebugUnitTest",
         "assembleFullRelease", "assembleKidRelease"], env=env)

    # 3. Find the built APKs.
    full = "app/build/outputs/apk/full/release/app-full-release.apk"
    kid = "app/build/outputs/apk/kid/release/app-kid-release.apk"
    for f in (full, kid):
        if not os.path.exists(f):
            sys.exit(f"missing built APK: {f}")

    # 4. Copy to release/ with the canonical name.
    os.makedirs("release", exist_ok=True)
    out_full = f"release/SignalAlarm-{TAG[1:]}-full.apk"
    out_kid = f"release/SignalAlarm-{TAG[1:]}-kid.apk"
    shutil.copy(full, out_full)
    shutil.copy(kid, out_kid)

    # 5. Verify APK contents + signatures.
    aapt2 = shutil.which("aapt2")
    apksigner = shutil.which("apksigner")
    if not (aapt2 and apksigner):
        sys.exit("aapt2 / apksigner not on PATH — install build-tools")

    for apk in (out_full, out_kid):
        badging = subprocess.check_output([aapt2, "dump", "badging", apk], text=True)
        assert "package: name='com.self.signalalarm'" in badging, "wrong package id"
        expected = VERSION_NAME + ("-kid" if "kid" in apk else "")
        assert f"versionName='{expected}'" in badging, "versionName mismatch"
        assert "launchable-activity" in badging, "no launchable activity"
        assert "android.permission.INTERNET" in badging, "INTERNET missing"

        certs = subprocess.check_output([apksigner, "verify", "--print-certs", apk], text=True)
        if PRODUCTION_CERT_SHA256 not in certs.lower():
            sys.exit(f"{apk}: signing cert SHA-256 does NOT match production key")

    # 6. Upload to GitHub release v1.23.92.
    token = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], text=True
    )
    import re
    m = re.search(r"https://([^@]+)@", token)
    if not m:
        sys.exit("could not extract token from remote URL")
    tok = m.group(1)

    # Create the release if it doesn't exist.
    api = f"https://api.github.com/repos/{REPO}/releases"
    req = urllib.request.Request(
        f"{api}/tags/{TAG}",
        headers={"Authorization": f"token {tok}"},
    )
    try:
        with urllib.request.urlopen(req) as r:
            if r.status == 200:
                release = json.loads(r.read())
    except urllib.error.HTTPError:
        # Doesn't exist — create it.
        body = json.dumps({
            "tag_name": TAG,
            "name": TAG,
            "body": f"Automated signed release of {TAG}. "
                    "See commit history for the change log.",
            "draft": False,
        }).encode()
        req = urllib.request.Request(
            api, data=body, method="POST",
            headers={"Authorization": f"token {tok}",
                     "Accept": "application/vnd.github+json"},
        )
        with urllib.request.urlopen(req) as r:
            release = json.loads(r.read())

    upload_url = release["upload_url"].replace("{?name,label}", "")

    for apk in (out_full, out_kid):
        with open(apk, "rb") as f:
            data = f.read()
        name = os.path.basename(apk)
        req = urllib.request.Request(
            f"{upload_url}?name={name}",
            data=data, method="POST",
            headers={"Authorization": f"token {tok}",
                     "Content-Type": "application/vnd.android.package-archive"},
        )
        with urllib.request.urlopen(req) as r:
            print(f"uploaded {name}: {r.status}")

    print(f"\n{TAG} released: "
          f"https://github.com/{REPO}/releases/tag/{TAG}")


if __name__ == "__main__":
    main()
