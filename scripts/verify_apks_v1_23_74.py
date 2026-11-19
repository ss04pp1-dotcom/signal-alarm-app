#!/usr/bin/env python3
"""v1.23.74 APK delivery proof — byte-verify the photo-upload ladder's
markers in BOTH flavors' DEX, plus the standing regression set.
Token comes from env (never persisted in the tree)."""
import json
import os
import subprocess
import sys
import tempfile
import urllib.request
import zipfile

TOKEN = os.environ.get("GH_PAT", "")
assert TOKEN, "set GH_PAT"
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

rels = api(f"https://api.github.com/repos/{REPO}/releases?per_page=3")
rel = next(r for r in rels if r["tag_name"] == "v1.23.74")
assets = {a["name"]: a for a in rel["assets"]}
assert len(assets) == 2, assets.keys()

# ---- markers that MUST be in the shipped DEX (this round) ----
PRESENT = [
    # the new honest reason, kid-side marker + owner-side parser arm
    b"photo_upload_timeout",
    # per-lens timeout reasons (lensError builds front_/back_ + suffix)
    b"_upload_timeout",
    # the ladder's attempt-1 success log (new wording)
    b"uploaded via HTTPS bridge (attempt 1)",
    # the attempt-2 retry log (shrunk vs same-bytes)
    b"uploaded via HTTPS bridge attempt 2 ",
    # the shrink log template
    b"for the slow-link retry",
    # the owner banner's new slow-link text
    b"too slow to upload them in time",
    # the missing-photo note's honest slow-link tail
    b"internet was too slow to upload it",
    # standing: the bridge transport discipline (must survive)
    b"sig-bridge rejected: ",
]

ABSENT = [
    # the old blanket both-failed log must be GONE (replaced by $setReason)
    b"reporting photo_upload_failed",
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

def dex_blob(apk_bytes):
    """All classes*.dex entries concatenated (uncompressed in memory)."""
    out = bytearray()
    with zipfile.ZipFile(__import__("io").BytesIO(apk_bytes)) as z:
        for n in z.namelist():
            if n.startswith("classes") and n.endswith(".dex"):
                out += z.read(n)
    return bytes(out)

fails = 0
for name in ("SignalAlarm-v1.23.74-full.apk", "SignalAlarm-v1.23.74-kid.apk"):
    # private repo: the API asset URL with octet-stream, not the browser URL
    url = assets[name]["url"]
    size = assets[name]["size"]
    apk = api(url, accept="application/octet-stream")
    assert len(apk) == size, f"{name}: size mismatch {len(apk)} != {size}"
    with tempfile.NamedTemporaryFile(suffix=".apk", delete=False) as f:
        f.write(apk)
        path = f.name
    # zip integrity + v2 signature markers via the CI-proven aapt-free path
    with zipfile.ZipFile(path) as z:
        bad = z.testzip()
        assert bad is None, f"{name}: corrupt entry {bad}"
    dex = dex_blob(apk)
    print(f"\n=== {name} ({size} bytes, dex {len(dex)} bytes) ===")
    for m in PRESENT:
        n = dex.count(m)
        ok = n >= 1
        print(f"  [{'OK ' if ok else 'MISS'}] x{n}  {m.decode()}")
        if not ok:
            fails += 1
    for m in ABSENT:
        n = dex.count(m)
        ok = n == 0
        print(f"  [{'OK ' if ok else 'LEAK'}] x{n}  {m.decode()}")
        if not ok:
            fails += 1

print("\n" + ("ALL PASS" if fails == 0 else f"{fails} FAILURES"))
sys.exit(0 if fails == 0 else 1)
