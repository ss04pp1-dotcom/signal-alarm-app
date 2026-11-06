#!/usr/bin/env python3
"""v1.23.18 APK delivery proof — the crash-diagnosis build is really inside
the shipped artifacts (kid + full): CrashGuard (chained uncaught handler +
background-scope shield), the App Health card, and every prior-release
regression marker, with the slim size held and our package intact.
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
    "/releases/tags/v1.23.18"))

DEX_MARKERS = [
    # --- v1.23.18 CrashGuard ---
    b"=== signal-alarm report ===",          # report header string
    b"crash_history.log",                    # archive file name
    b"last_crash_view.txt",                  # stable viewer file name
    b"Background coroutine failure (SURVIVED)",  # shield log string
    b"Lcom/signal/receiver/util/CrashGuard;",    # the class itself
    # --- v1.23.18 App Health card ---
    b"App Health",                           # card title
    b"No app issues recorded.",              # empty state
    b"Recovered automatically: ",            # survived summary
    b"DiagnosticsSection",                   # the composable
    # --- prior-release regression markers ---
    b"rateSafeTakeScreenshot",               # v1.23.15 capture gate
    b"ScreenshotHoldService",                # v1.23.14 escort
    b"armLinkLossDeadline",                  # v1.23.13 link-loss watchdog
    b"TURN credential cache invalidated",    # v1.23.17 self-healing
    b"PeerConnectionFactory",                # WebRTC surface intact
]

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
    res = ours >= 1800
    print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 1,800 "
          f"(now {ours}; total {total})")
    ok &= res
    for m in DEX_MARKERS:
        res = m in dex
        print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {m.decode(errors='replace')}")
        ok &= res
    res = ("1.23.18".encode("utf-8") in manifest
           or "1.23.18".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.18")
    ok &= res
    res = not ("1.23.17".encode("utf-8") in manifest
               or "1.23.17".encode("utf-16-le") in manifest)
    print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.17")
    ok &= res
    res = zf.testzip() is None
    print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
    ok &= res

print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
sys.exit(0 if ok else 1)
