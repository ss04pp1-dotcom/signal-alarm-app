#!/usr/bin/env python3
"""Fetch the v1.23.31 release assets from GitHub (both flavors) into the
download folder for the owner to install + zip/version sanity."""
import json
import subprocess
import sys
import urllib.request
import zipfile
import os
import pathlib

REMOTE = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "remote", "get-url", "origin"],
    capture_output=True, text=True).stdout.strip()
TOKEN = os.environ.get("GH_TOKEN") or (REMOTE.split("https://")[1].split("@", 1)[0])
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


rel = api(f"https://api.github.com/repos/{REPO}/releases?per_page=10")
v = [r for r in rel if r.get("tag_name", "").startswith("v1.23.31")]
if not v:
    print("NO v1.23.31 RELEASE FOUND")
    sys.exit(1)
v = v[0]
print(f"release: {v['tag_name']} — {v['name']}")
for a in v["assets"]:
    if not a["name"].endswith(".apk"):
        continue
    print(f"  asset: {a['name']}  {a['size']/1048576:.2f} MB")
    data = api(a["url"], accept="application/octet-stream")
    path = str(pathlib.Path(__file__).resolve().parent.parent / "download" / a['name'])
    with open(path, "wb") as f:
        f.write(data)
    z = zipfile.ZipFile(path)
    bad = z.testzip()
    # v1.23.33 (audit L-83): a CORRUPT zip used to print "CORRUPT" and still
    # exit 0 — the red state was painted green and a broken artifact could
    # ride downstream as a verified release.
    if bad is not None:
        print(f"FATAL: corrupt zip entry {bad} — refusing to verify a broken artifact")
        sys.exit(1)
    mf = z.read("AndroidManifest.xml")
    print(f"    saved -> {path} ({len(data)} bytes)")
    print(f"    zip: OK | manifest carries 1.23.31: {b'1.23.31' in mf}")
