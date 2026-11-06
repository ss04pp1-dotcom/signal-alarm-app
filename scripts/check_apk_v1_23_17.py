#!/usr/bin/env python3
"""v1.23.17 APK delivery proof — the dead-credential self-healing build is
really inside the shipped artifacts (kid + full), the shrink stayed healthy,
and the Worker serving the fixed /api/turn code is live.
"""
import io
import json
import struct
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


rel = json.loads(fetch(
    "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app"
    "/releases/tags/v1.23.17"))

DEX_MARKERS = [
    b"invalidate",                      # v1.23.17 TurnCredentials.invalidate
    b"TURN credential cache invalidated",  # v1.23.17 invalidate log line
    b"rateSafeTakeScreenshot",          # v1.23.15 capture gate
    b"ScreenshotHoldService",           # v1.23.14 escort
    b"armLinkLossDeadline",             # v1.23.13 link-loss watchdog
    b"PeerConnectionFactory",           # WebRTC surface intact
]
REGRESSION_ABSENT = [b"turn_ice_servers_backup"]

ok = True
for asset in rel["assets"]:
    print(f"\n{asset['name']} — {round(asset['size'] / 1048576, 2)} MB")
    data = fetch(asset["url"], octet=True)
    zf = zipfile.ZipFile(io.BytesIO(data))
    dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
    dex = b"".join(zf.read(n) for n in dex_names)
    manifest = zf.read("AndroidManifest.xml")

    res = asset["size"] < 26 * 1048576
    print(f"  [{'PASS' if res else 'FAIL'}] slim size kept (< 26 MB)")
    ok &= res
    total, ours = count_ours(dex_names, zf)
    res = ours >= 1700
    print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 1,700 "
          f"(now {ours}; total {total})")
    ok &= res
    for m in DEX_MARKERS:
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode()}")
        ok &= res
    for m in REGRESSION_ABSENT:
        res = m not in dex
        print(f"  [{'PASS' if res else 'FAIL'}] absent: {m.decode()}")
        ok &= res
    res = ("1.23.17".encode("utf-8") in manifest
           or "1.23.17".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.17")
    ok &= res
    res = not ("1.23.16".encode("utf-8") in manifest
               or "1.23.16".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.16")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

# Worker liveness: the auth wall still answers (the fixed code path sits
# behind it; deploy success was proven by the green Deploy Backends run).
import urllib.error
try:
    urllib.request.urlopen(urllib.request.Request(
        "https://signal-alarm-push.salman61902.workers.dev/api/turn",
        headers={"X-Turn-Client": "signal-alarm"}))
    print("\nWorker /api/turn: UNEXPECTED 200 without a token — investigate!")
    ok = False
except urllib.error.HTTPError as e:
    res = e.code in (401, 403)
    print(f"\n[{'PASS' if res else 'FAIL'}] Worker /api/turn alive, auth wall "
          f"answering (HTTP {e.code})")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
