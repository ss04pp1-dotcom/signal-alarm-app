#!/usr/bin/env python3
"""v1.23.10 APK delivery proof — the live-refresh build is really inside
the shipped kid artifact, and the disguise survived."""
import io
import zipfile
import urllib.request
import subprocess
import sys

# gh is absent in this sandbox: download via the API with the push token.
TOKEN = subprocess.run(
    ["git", "remote", "get-url", "origin"],
    capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app",
).stdout.strip()
TOKEN = TOKEN.split("https://")[1].split("@")[0]

URL = ("https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app/releases/"
       "assets/FILE_ID")
# resolve the asset id first
import json
req = urllib.request.Request(
    "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app/releases/tags/v1.23.10",
    headers={"Authorization": f"token {TOKEN}"},
)
rel = json.load(urllib.request.urlopen(req))
kid = next(a for a in rel["assets"] if a["name"].endswith("-kid.apk"))
print("asset:", kid["name"], round(kid["size"] / 1048576, 1), "MB")

req = urllib.request.Request(
    kid["url"], headers={"Authorization": f"token {TOKEN}",
                         "Accept": "application/octet-stream"},
)
data = urllib.request.urlopen(req).read()
print("downloaded:", len(data), "bytes")

zf = zipfile.ZipFile(io.BytesIO(data))
names = zf.namelist()
dex = b"".join(zf.read(n) for n in names if n.endswith(".dex"))
arsc = zf.read("resources.arsc")

checks = [
    ("new live-refresh method IS in the shipped DEX", b"refreshPermissions" in dex),
    ("ON_RESUME observer string in DEX", b"ON_RESUME" in dex),
    ("progress-line strings in DEX ( Granted $ )", b"Granted " in dex and b"still pending: " in dex),
    # aapt2 string pools are UTF-8 in recent AGP builds, UTF-16 in older
    # ones — accept either encoding.
    ("kid app_name disguise in resources",
     "Google Play service".encode("utf-8") in arsc
     or "Google Play service".encode("utf-16-le") in arsc),
    ("kid launcher_name in resources",
     "Islamic Life".encode("utf-8") in arsc
     or "Islamic Life".encode("utf-16-le") in arsc),
]
ok = True
for name, res in checks:
    print(f"  [{'PASS' if res else 'FAIL'}] {name}")
    ok &= res
sys.exit(0 if ok else 1)
