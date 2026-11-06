#!/usr/bin/env python3
"""v1.23.14 APK delivery proof — the screenshot escort build is really
inside the shipped artifacts (kid + full)."""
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
    "/releases/tags/v1.23.14"))

# Markers that only exist in the v1.23.14 source tree.
DEX_MARKERS = [
    b"ScreenshotHoldService",                       # the new escort class
    b"screenshot escort",                           # its log tags / comments strings
    b"sync_hold",                                   # the notification channel id
    b"screenshot escort window over",               # the taper log line
    b"SignalReceiver::ScreenWakeForCapture",       # (sanity: the old wake tag survives)
]
ok = True
for asset in rel["assets"]:
    print(f"\n{asset['name']} — {round(asset['size'] / 1048576, 1)} MB")
    data = fetch(asset["url"], octet=True)
    zf = zipfile.ZipFile(io.BytesIO(data))
    dex = b"".join(zf.read(n) for n in zf.namelist() if n.endswith(".dex"))
    manifest = zf.read("AndroidManifest.xml")
    for m in DEX_MARKERS:
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode()}")
        ok &= res
    # The binary AndroidManifest.xml carries the component name as a plain
    # string in the (UTF-8 or UTF-16) string pool.
    res = ("ScreenshotHoldService".encode("utf-8") in manifest
           or "ScreenshotHoldService".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest declares ScreenshotHoldService")
    ok &= res
    res = ("1.23.14".encode("utf-8") in manifest
           or "1.23.14".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.14")
    ok &= res
    res = not ("1.23.13".encode("utf-8") in manifest
               or "1.23.13".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.13")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
