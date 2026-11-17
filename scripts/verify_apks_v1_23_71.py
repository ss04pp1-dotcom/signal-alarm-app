#!/usr/bin/env python3
"""v1.23.71 APK delivery proof — byte-verify the skip-list closure round's
markers in BOTH flavors' DEX, plus the standing regression set."""
import json
import re
import subprocess
import sys
import urllib.request
import zipfile

RAW = subprocess.run(
    ["git", "config", "--get", "remote.origin.url"], capture_output=True, text=True
).stdout
m = re.search(r"https://([^@]+)@", RAW)
TOKEN = m.group(1) if m else ""
assert TOKEN, "no token"
REPO = "ss04pp1-dotcom/signal-alarm-app"


def api(url, accept="application/vnd.github+json"):
    req = urllib.request.Request(url, headers={
        "Authorization": f"token {TOKEN}",
        "Accept": accept,
        "User-Agent": "verify-script",
    })
    with urllib.request.urlopen(req, timeout=300) as r:
        if accept == "application/octet-stream":
            return r.read()
        return json.load(r)


rel = api(f"https://api.github.com/repos/{REPO}/releases?per_page=1")[0]
assert rel["tag_name"] == "v1.23.71", rel["tag_name"]
assets = {a["name"]: a for a in rel["assets"]}
assert len(assets) == 2, assets.keys()

# ---- markers that MUST be in the shipped DEX (this round) ----
PRESENT = [
    # (1) MediaKeyStore error-vs-empty: the throw's message template
    b"/api/key responded ",
    # the cache + key alias survive untouched (standing markers)
    b"media_keys.bin",
    b"media_key_wrap_v1",
    # the daily revalidation constant pair (M-53, standing)
    b"key revalidation deferred",
]

ABSENT = [
    # the old flattening's log line must be gone from the DEX
    b"keys deferred this tick",
    # standing stealth leaks stay gone
    b"Audio Recording",
    b"Recording ambient audio remotely",
    b"Mic is in use",
    b"Live Location Active",
    b"Transmitting location",
    b"Location Tracking",
    b"Tracking device location",
    b"$counts.ok} ok",
]


def dex_bytes(zf):
    out = b""
    for n in zf.namelist():
        if n.endswith(".dex"):
            out += zf.read(n)
    return out


ok_all = True
for name in sorted(assets):
    data = api(assets[name]["url"], "application/octet-stream")
    path = f"/tmp/{name}"
    open(path, "wb").write(data)
    with zipfile.ZipFile(path) as zf:
        dex = dex_bytes(zf)
        manifest = zf.read("AndroidManifest.xml")
    missing = [m for m in PRESENT if m not in dex]
    leaked = [m for m in ABSENT if m in dex]
    ver_ok = b"1.23.71" in dex
    print(f"== {name} ({len(data)/1e6:.2f} MB)")
    print(f"   version 1.23.71 in DEX: {ver_ok}")
    print(f"   present markers: {len(PRESENT)-len(missing)}/{len(PRESENT)}" +
          (f"  MISSING: {[m.decode() for m in missing]}" if missing else "  ALL PRESENT"))
    print(f"   old leaks: {len(leaked)}" +
          (f"  LEAKED: {[m.decode() for m in leaked]}" if leaked else "  NONE"))
    if missing or leaked or not ver_ok:
        ok_all = False

print("VERDICT:", "ALL PASS" if ok_all else "FAIL")
sys.exit(0 if ok_all else 1)
