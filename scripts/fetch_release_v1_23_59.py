#!/usr/bin/env python3
"""Fetch the v1.23.59 (RT-D) release assets (both flavors) into the download
folder + zip/version/DEX-marker forensics + the deployed Worker's new-route
probe (401 on the exact-match router proves the route exists; 404 would mean
the deploy missed it)."""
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
TAG = "v1.23.59"
DL = pathlib.Path("/home/z/my-project/download")

# The v1.23.59 (RT-D) train's DEX string-pool markers — must be in BOTH
# flavors (the kid carries the lanes; the full flavor compiles the same
# sources). One marker per delivery lane + the honest-failure fallback.
MARKERS = [
    b"Screenshot uploaded via HTTPS bridge",       # D2 screenshot ladder
    b"Photo for ",                                  # D2 photo ladder (template prefix)
    b"Audio uploaded via HTTPS bridge",             # D2 audio in-service
    b"Pending audio uploaded via HTTPS bridge",     # D2 audio retry queue
    b"Catch-up page-0 timed out",                   # D3 catch-up fallback
    b"sig-bridge write failed for",                 # SignalBridgeClient write lane
    b"dev-bridge presence failed",                  # D4 presence lane
    b"pending poll failed",                         # D3 poll failure log
    b"failed-mark bridge write failed",             # honest-failure fallback (camera)
    b"photo-set marker bridge write failed",        # D2 photo-set marker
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
    print(f"asset: {a['name']} {round(a['size']/1048576, 1)} MB")
    data = api(a["url"], accept="application/octet-stream")
    out = DL / a["name"]
    out.write_bytes(data)
    print(f"downloaded: {len(data)} bytes -> {out}")

    # zip integrity
    try:
        with zipfile.ZipFile(out) as z:
            bad = z.testzip()
            names = z.namelist()
        if bad is not None:
            print(f"FAIL: zip corrupt at {bad}")
            ok = False
            continue
        print(f"zip integrity: OK ({len(names)} entries)")
    except Exception as e:
        print(f"FAIL: not a zip: {e}")
        ok = False
        continue

    # version forensics from AndroidManifest (binary AXML) — the string
    # pool is UTF-16LE, so the version must be searched in that encoding
    # (the v1.23.58 script's lesson: a raw UTF-8 probe finds nothing)
    with zipfile.ZipFile(out) as z:
        manifest = z.read("AndroidManifest.xml")
    def has_utf16(s: str) -> bool:
        return s.encode("utf-16-le") in manifest
    has_name = has_utf16("1.23.59")
    kid_suffix = has_utf16("1.23.59-kid")
    # versionCode 177 appears in the AXML as a little-endian int32 attr value
    has_code = (177).to_bytes(4, "little") in manifest
    expect_kid = a["name"].endswith("-kid.apk")
    name_ok = has_name and (kid_suffix == expect_kid)
    print(f"versionName: {'1.23.59-kid' if kid_suffix else ('1.23.59' if has_name else 'MISSING')} "
          f"(expect {'-kid' if expect_kid else 'plain'}: {'OK' if name_ok else 'FAIL'})")
    print(f"versionCode 177: {'OK' if has_code else 'FAIL'}")
    ok = ok and name_ok and has_code

    # DEX markers — search the EXTRACTED classes*.dex (naive raw-APK search
    # hits deflated entries, the v1.23.52 lesson)
    import io
    missing = []
    with zipfile.ZipFile(out) as z:
        dexes = [n for n in z.namelist() if n.startswith("classes") and n.endswith(".dex")]
        blob = b"".join(z.read(n) for n in dexes)
    for m in MARKERS:
        if m not in blob:
            missing.append(m.decode())
    if missing:
        print(f"FAIL: missing DEX markers: {missing}")
        ok = False
    else:
        print(f"DEX markers: all {len(MARKERS)} present in {len(dexes)} dex files")

# Deployed Worker route probe — the exact-match router 404s unknown paths,
# so 401 (unauthorized) proves the route is LIVE; 404 would mean the
# deploy missed. Observation-mode App Check: no token -> 401 before AC.
print("--- deployed Worker route probe ---")
for route in ("/api/sig-bridge/write", "/api/sig-bridge/pending", "/api/dev-bridge/write"):
    try:
        req = urllib.request.Request(
            "https://signal-alarm-push.salman61902.workers.dev" + route,
            data=b"{}", method="POST",
            headers={"Content-Type": "application/json", "User-Agent": "verify-script"})
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                code = r.status
        except urllib.error.HTTPError as e:
            code = e.code
        verdict = "LIVE" if code == 401 else ("MISSING?" if code == 404 else f"code {code}")
        print(f"{route}: HTTP {code} -> {verdict}")
        if code == 404:
            ok = False
    except Exception as e:
        print(f"{route}: probe error {e}")

print("=" * 50)
print("ALL FORENSICS PASS" if ok else "FORENSICS FAILED")
sys.exit(0 if ok else 1)
