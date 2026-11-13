#!/usr/bin/env python3
"""Fetch the v1.23.58 release assets (both flavors) into the download
folder + zip/version/DEX-marker forensics (the consecutive-command fix)."""
import json
import os
import pathlib
import subprocess
import sys
import urllib.request
import zipfile

REMOTE = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "remote", "get-url", "origin"],
    capture_output=True, text=True).stdout.strip()
TOKEN = os.environ.get("GH_TOKEN") or (REMOTE.split("https://")[1].split("@", 1)[0])
REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.58"
DL = pathlib.Path("/home/z/my-project/download")

# The v1.23.58 train's DEX string-pool markers (kid-side fix — must be in
# BOTH flavors; the wake-nudge branch + the sweep + the presence tick).
MARKERS = [
    b"wake-nudge forced catch-up failed",
    b"post-signal sweep failed",
    b"post-fallback presence tick failed",
    b"post-signal sweep scheduling failed",
]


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


rel = api(f"https://api.github.com/repos/{REPO}/releases?per_page=10")
v = [r for r in rel if r.get("tag_name", "").startswith(TAG)]
if not v:
    print(f"NO {TAG} RELEASE FOUND")
    sys.exit(1)
v = v[0]
print(f"release: {v['tag_name']} — {v['name']}")
ok = True
for a in v["assets"]:
    if not a["name"].endswith(".apk"):
        continue
    print(f"  asset: {a['name']}  {a['size']/1048576:.2f} MB")
    data = api(a["url"], accept="application/octet-stream")
    path = DL / a["name"]
    with open(path, "wb") as f:
        f.write(data)
    try:
        z = zipfile.ZipFile(path)
    except zipfile.BadZipFile:
        print(f"    CORRUPT ZIP — FAIL")
        ok = False
        continue
    if z.testzip() is not None:
        print(f"    CORRUPT ZIP ENTRY — FAIL")
        ok = False
        continue
    # version from the (deflated) manifest string pool — AXML strings are
    # UTF-16LE (the raw UTF-8 probe of the first round found nothing)
    raw = z.read("AndroidManifest.xml")
    have = [m for m in (b"1.23.58", b"1.23.58-kid") if m.decode().encode("utf-16-le") in raw]
    # DEX markers — search the EXTRACTED dex files (naive raw-APK search
    # misses deflated entries, the v1.23.52 lesson)
    dex_all = b"".join(z.read(n) for n in z.namelist() if n.startswith("classes") and n.endswith(".dex"))
    missing = [m.decode() for m in MARKERS if m not in dex_all]
    vok = len(have) >= 1
    dok = not missing
    print(f"    zip OK; version strings: {have if have else 'NOT FOUND'} -> {'PASS' if vok else 'FAIL'}")
    print(f"    DEX markers: {len(MARKERS)-len(missing)}/{len(MARKERS)} present -> {'PASS' if dok else 'FAIL'}"
          + (f" (missing: {missing})" if missing else ""))
    ok = ok and vok and dok

print("FORENSICS: ALL PASS" if ok else "FORENSICS: FAILED")
sys.exit(0 if ok else 1)
