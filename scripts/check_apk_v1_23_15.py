#!/usr/bin/env python3
"""v1.23.15 APK delivery proof — the capture-collision hardening build is
really inside the shipped artifacts (kid + full).

Markers chosen because isMinifyEnabled=false keeps method/field names in
the DEX string pool: the new rate-safe capture gate, its stamp field, the
new kick-floor constant, plus regression proof that the v1.23.14 escort
and the v1.23.13 link-loss watchdog survived.
"""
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
    "/releases/tags/v1.23.15"))

# Markers that only exist in the v1.23.15 source tree (no minification:
# private method and field names survive in the DEX string pool).
DEX_MARKERS = [
    b"rateSafeTakeScreenshot",        # Fix A — the new capture gate method
    b"lastShotCallAt",                # Fix A — the gate's stamp field
    b"MIN_SHOT_SPACING_MS",           # Fix A — the 400 ms spacing constant
    b"RT_SCREEN_KICK_MIN_GAP_MS",     # Fix B — the kick rate-safe floor constant
    # regression: prior-release structures must still be present
    b"ScreenshotHoldService",         # v1.23.14 escort class
    b"armLinkLossDeadline",           # v1.23.13 owner link-loss watchdog
    b"screenshot escort window over", # v1.23.14 taper log line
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
    # The binary AndroidManifest.xml carries the strings in its (UTF-8 or
    # UTF-16) string pool — accept either encoding, like the v1.23.14 proof.
    res = ("1.23.15".encode("utf-8") in manifest
           or "1.23.15".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.15")
    ok &= res
    res = not ("1.23.14".encode("utf-8") in manifest
               or "1.23.14".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.14")
    ok &= res
    # NOTE on Fix C (upload budget 25 s + 10 s): numeric immediates cannot
    # be proven at the DEX level — Dalvik minimally encodes small longs
    # (const-wide/16 2-byte immediates; encoded_array static values use the
    # minimal byte width), so no stable 8-byte needle exists for 25_000L.
    # The budgets are pinned by scripts/verify_v1_23_15.py at source level,
    # and the v1.23.15 tree these APKs were built from is proven by the
    # name markers above + the version strings — the same proof shape the
    # v1.23.14 release used.

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
