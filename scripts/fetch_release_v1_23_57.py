#!/usr/bin/env python3
"""Fetch the v1.23.57 release APKs from GitHub into download/ (the CI
release-attach step uploaded them)."""
import json
import os
import pathlib
import re
import subprocess
import sys
import urllib.request

REMOTE = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "remote", "get-url", "origin"],
    capture_output=True, text=True).stdout.strip()
TOKEN = os.environ.get("GH_TOKEN") or (REMOTE.split("https://")[1].split("@")[0])
REPO = "ss04pp1-dotcom/signal-alarm-app"


def api(url, accept="application/vnd.github+json"):
    req = urllib.request.Request(url, headers={
        "Authorization": f"token {TOKEN}",
        "Accept": accept,
        "User-Agent": "verify-script",
    })
    with urllib.request.urlopen(req, timeout=180) as r:
        if accept == "application/octet-stream":
            return r.read()
        return json.load(r)


rel = api(f"https://api.github.com/repos/{REPO}/releases?per_page=10")
v = [r for r in rel if r.get("tag_name", "").startswith("v1.23.57")]
if not v:
    print("NO v1.23.57 RELEASE FOUND")
    sys.exit(1)
v = v[0]
print(f"release: {v['tag_name']} — {v['name']}")
for a in v["assets"]:
    if not a["name"].endswith(".apk"):
        continue
    print(f"  asset: {a['name']}  {a['size']/1048576:.2f} MB")
    data = api(a["url"], accept="application/octet-stream")
    path = str(pathlib.Path("/home/z/my-project/download") / a["name"])
    with open(path, "wb") as f:
        f.write(data)
    print(f"    saved -> {path} ({len(data)} bytes)")
print("DONE")
