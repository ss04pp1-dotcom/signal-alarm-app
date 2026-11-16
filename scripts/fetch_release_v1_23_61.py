#!/usr/bin/env python3
"""Fetch the v1.23.61 (audit round-07 execution) release assets (both
flavors) into the download folder + zip/version/DEX-marker forensics +
the deployed Worker's new-route probe (401 on the exact-match router
proves the route exists; 404 would mean the deploy missed it; the media
routes answer 503 r2_not_configured — the staged-activation contract)."""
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
TAG = "v1.23.61"
DL = pathlib.Path("/home/z/my-project/download")

# The v1.23.61 train's DEX string-pool markers — must be in BOTH flavors.
# Method names survive (-dontobfuscate); KDoc comments do NOT (the
# reason "THE STARVED-CHUNK POLLER" is not on this list), and `const val`
# names inline away (the reason AUDIO_CALL_TIMEOUT_MS is not either).
MARKERS = [
    # DA-1: the bounded write + the now-LIVE kick gate
    b"screenshot write timed out (Firestore channel stalled?)",
    b"updateSignalScreenshotBounded",
    # DA-3: the shared OkHttp transport + its lane marker headers + logs
    b"bridge POST failed for",
    b"X-Rt-Bridge-Client",                       # rt-bridge lane marker header
    b"X-Rec-Bridge-Client",                      # rec-bridge lane marker header
    # RT-F: the owner read bridge
    b"/api/read-bridge/get",                     # the URL path in READ_BRIDGE_GET_URL
    b"readSignalResultOnceViaBridge",
    b"readLiveChunkOnceViaBridge",
    b"readSessionResilient",                     # the owner fallback reuses it
    b"BridgeTransport",                          # the shared transport object
    # idea 2/3: telemetry + self-heal
    b"proactively kicking the Firestore channel",
    b"heartbeat direct write timed out ",
    b"BridgeTelemetry",                          # the telemetry object (class ref)
    # idea 5: the staged media lane client
    b"/api/media/put",
    b"media put rejected",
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

    # version forensics from AndroidManifest (binary AXML) — UTF-16LE pool
    with zipfile.ZipFile(out) as z:
        manifest = z.read("AndroidManifest.xml")
    def has_utf16(s: str) -> bool:
        return s.encode("utf-16-le") in manifest
    has_name = has_utf16("1.23.61")
    kid_suffix = has_utf16("1.23.61-kid")
    has_code = (179).to_bytes(4, "little") in manifest
    expect_kid = a["name"].endswith("-kid.apk")
    name_ok = has_name and (kid_suffix == expect_kid)
    print(f"versionName: {'1.23.61-kid' if kid_suffix else ('1.23.61' if has_name else 'MISSING')} "
          f"(expect {'-kid' if expect_kid else 'plain'}: {'OK' if name_ok else 'FAIL'})")
    print(f"versionCode 179: {'OK' if has_code else 'FAIL'}")
    ok = ok and name_ok and has_code

    # DEX markers — search the EXTRACTED classes*.dex
    missing = []
    with zipfile.ZipFile(out) as z:
        dexes = [n for n in z.namelist() if n.startswith("classes") and n.endswith(".dex")]
        blob = b"".join(z.read(n) for n in dexes)
    for m in MARKERS:
        if m not in blob:
            missing.append(m.decode())
    if missing:
        print(f"FAIL: missing DEX markers ({len(missing)}/{len(MARKERS)}): {missing}")
        ok = False
    else:
        print(f"DEX markers: all {len(MARKERS)} present in {len(dexes)} dex files")

    # v2 signature block presence — v2-ONLY signing (minSdk 26) writes NO
    # META-INF/*.SF (that is the v1 jar scheme); the APK Sig Block 42 magic
    # lives between the zip entries and the central directory in the RAW
    # file (the v1.23.60 lesson, re-encoded: search bytes, not entries).
    raw = out.read_bytes()
    has_v2 = b"APK Sig Block 42" in raw
    print(f"v2 signature block (APK Sig Block 42): {'OK' if has_v2 else 'FAIL'}")
    if not has_v2:
        ok = False

# Deployed Worker route probe — 401 = LIVE on the exact-match router;
# 404 = the deploy missed it; the media routes must answer the honest
# 503 r2_not_configured (staged activation).
print("--- deployed Worker route probe ---")
PROBES = [
    ("/api/read-bridge/get", [401]),
    ("/api/media/put", [401, 503]),      # 503 only when SA missing... actually
    ("/api/media/get", [401, 503]),      # auth (SA) runs BEFORE the binding
    ("/api/media/delete", [401, 503]),   # check — both are honest-LIVE answers
    ("/api/appcheck-stats", [401]),
    ("/api/dev-bridge/write", [401]),    # regression: the DA-2 lane fix is live
    ("/api/rt-bridge/write", [401]),     # regression: DA-4 transactional path
    ("/api/live-bridge/write", [401]),   # regression: DA-5 cache change
]
# /api/health is GET-only — probe it with GET (a POST would 405 honestly).
for route, acceptable in PROBES + [("/api/health", [200])]:
    method = "GET" if route == "/api/health" else "POST"
    data = None if method == "GET" else b"{}"
    try:
        req = urllib.request.Request(
            "https://signal-alarm-push.salman61902.workers.dev" + route,
            data=data, method=method,
            headers={"Content-Type": "application/json", "User-Agent": "verify-script"})
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                code = r.status
                body = r.read(200).decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            code = e.code
            body = e.read(200).decode("utf-8", "replace")
        verdict = "LIVE" if code in acceptable else ("MISSING?" if code == 404 else f"UNEXPECTED")
        print(f"{route}: HTTP {code} -> {verdict} {body[:80]}")
        if code == 404 or code not in acceptable:
            ok = False
    except Exception as e:
        print(f"{route}: probe error {e}")
        ok = False

print("=" * 50)
print("ALL FORENSICS PASS" if ok else "FORENSICS FAILED")
sys.exit(0 if ok else 1)
