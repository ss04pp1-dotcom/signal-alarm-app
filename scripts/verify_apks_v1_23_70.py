#!/usr/bin/env python3
"""v1.23.70 APK delivery proof — byte-verify the audit round's fix markers
in BOTH flavors' DEX (release 44079464336, both APKs 36.33/36.39 MB)."""
import json
import subprocess
import sys
import urllib.request
import zipfile

TOKEN = subprocess.run(
    ["git", "config", "--get", "remote.origin.url"], capture_output=True, text=True
).stdout
import re
m = re.search(r"https://([^@]+)@", TOKEN)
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
assert rel["tag_name"] == "v1.23.70", rel["tag_name"]
assets = {a["name"]: a for a in rel["assets"]}
assert len(assets) == 2, assets.keys()

# ---- markers that MUST be in the shipped DEX (the audit round) ----
PRESENT = [
    # #3 the report fast lane (worker + app)
    b"observeReportFieldResilient",
    b"callsReport",
    b"notifReport",
    b"fileDone", b"fileList",
    # #1 the account_link delete reorder
    b"device now on the shared account",
    # #6 the rt_ optimistic dispatch + session bridge read
    b"dispatching optimistically (v1.23.70)",
    b"rt_sessions/",
    # #7 the bounded delivered write
    b"markSignalDelivered direct write stalled",
    # #9 the twin-callback dedup
    b"attachedTrackIds",
    # #10 the stealth channels
    b"Keeping things up to date",
    b"Background Updates",
    # #11 callrec state guard + keep policy
    b"left the shared state alone",
    b"no mid-chunk cancel",
    # #12 the merged keyguard apply + Global STAY_ON
    b"applyOneMerged",
    # #13 the honest partial mute
    b"mute_partial:",
    b"mute_partial",
    # #19 pending audio extra terminal verdicts
    b"bad_field",
    # #21 the unlatch
    b"dimWakeActive",
    # #24 the fixed status strings + frozen target
    b"screen brighten refused",
    # #25 the streamed save + honest texts
    b"saveDownloadedFileStreamed",
    b"file_empty",
    b"64 MB on an up-to-date",
    # #26 the kid-honest write-settings text
    b"the kid app has no Power tab",
    # #27 the quran duck + qibla normalize (compose strings)
    b" steps sent (",
]

ABSENT = [
    # the old stealth leaks must be gone from the DEX
    b"Audio Recording",
    b"Recording ambient audio remotely",
    b"Mic is in use",
    b"Live Location Active",
    b"Transmitting location",
    b"Location Tracking",
    b"Tracking device location",
    # the broken status interpolation must be gone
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
    ver_ok = b"1.23.70" in dex
    print(f"== {name} ({len(data)/1e6:.2f} MB)")
    print(f"   version 1.23.70 in DEX: {ver_ok}")
    print(f"   present markers: {len(PRESENT)-len(missing)}/{len(PRESENT)}" +
          (f"  MISSING: {[m.decode() for m in missing]}" if missing else "  ALL PRESENT"))
    print(f"   old leaks: {len(leaked)}" +
          (f"  LEAKED: {[m.decode() for m in leaked]}" if leaked else "  NONE"))
    if missing or leaked or not ver_ok:
        ok_all = False

print("VERDICT:", "ALL PASS" if ok_all else "FAIL")
sys.exit(0 if ok_all else 1)
