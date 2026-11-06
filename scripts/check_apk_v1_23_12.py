#!/usr/bin/env python3
"""v1.23.12 APK delivery proof — the 15-fix build is really inside the
shipped artifacts (kid + full), not a stale re-upload of v1.23.11."""
import io
import json
import subprocess
import sys
import urllib.request
import zipfile

TOKEN = subprocess.run(
    ["git", "remote", "get-url", "origin"],
    capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app",
).stdout.strip()
TOKEN = TOKEN.split("https://")[1].split("@")[0]


def fetch(url, octet=False):
    headers = {"Authorization": f"token {TOKEN}"}
    if octet:
        headers["Accept"] = "application/octet-stream"
    req = urllib.request.Request(url, headers=headers)
    return urllib.request.urlopen(req).read()


rel = json.loads(fetch(
    "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app"
    "/releases/tags/v1.23.12"))

# New-code markers that only exist in the v1.23.12 source tree.
DEX_MARKERS = [
    b"pending STOP consumed before the siren started",      # fix 4 alarm latch
    b"alarm_snooze_state",                                  # fix 15 snooze prefs
    b"sources failed to start",                             # fix 6 callrec chain
    b"startForeground failed on both types",                # fix 11 gate contract
    b"Tracking session cap",                                # fix 5 location timer
]
ARS_MARKERS = ["1.23.12"]
ARS_ABSENT = ["1.23.11"]

ok = True
for asset in rel["assets"]:
    print(f"\n{asset['name']} — {round(asset['size'] / 1048576, 1)} MB")
    data = fetch(asset["url"], octet=True)
    print(f"  downloaded {len(data)} bytes")
    zf = zipfile.ZipFile(io.BytesIO(data))
    dex = b"".join(zf.read(n) for n in zf.namelist() if n.endswith(".dex"))
    arsc = zf.read("resources.arsc")
    for m in DEX_MARKERS:
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode()[:48]}")
        ok &= res
    for m in ARS_MARKERS:
        # AGP writes versionName into the binary manifest's own string
        # pool, not into resources.arsc — look in the manifest.
        manifest = zf.read("AndroidManifest.xml")
        res = (m.encode("utf-8") in manifest
               or m.encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries {m}")
        ok &= res
    for m in ARS_ABSENT:
        manifest = zf.read("AndroidManifest.xml")
        res = not (m.encode("utf-8") in manifest
                   or m.encode("utf-16-le") in manifest
                   or m.encode("utf-8") in arsc
                   or m.encode("utf-16-le") in arsc)
        print(f"  [{'PASS' if res else 'FAIL'}] shipped bits free of stale {m}")
        ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
