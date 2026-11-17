#!/usr/bin/env python3
"""Fetch the v1.23.67 release assets (both flavors) into the download
folder + the full APK delivery proof:

  - version forensics (1.23.67 / code 185 / kid suffix / no stale 1.23.66)
  - THE v1.23.67 FIX (deep-review parity): the screenshot bridge budget
    pair — SCREENSHOT_CALL_TIMEOUT_MS (35 s inner) + SCREENSHOT_BRIDGE_OUTER_MS
    (30 s outer, the named constant ScreenshotService now rides)
  - THE v1.23.66 FIX (restart-safe fast lane): installPersistence + the
    bridge_telemetry prefs file + the lastStallAt key + the wiring log
  - the v1.23.65/64 regression set (shared planner + fast lanes + degraded
    watch + pending poll + DIM/LIGHT control)
  - the blackout stays gone (class + string + manifest set)
  - flavor discipline: kid a11y config == 0x4801 exactly + content
    retrieval; FULL config event-less
  - packaging band + our-descriptor count + zip integrity + v2 signature
  - deployed Worker probe: the routes the ladders depend on.
"""
import io
import json
import os
import pathlib
import re
import struct
import subprocess
import sys
import urllib.request
import zipfile

REMOTE = subprocess.run(
    ["git", "-C", "/home/z/my-project/latest-src/signal-alarm-app", "remote", "get-url", "origin"],
    capture_output=True, text=True).stdout.strip()
TOKEN = os.environ.get("GH_TOKEN") or (REMOTE.split("https://")[1].split("@", 1)[0])
REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.67"
DL = pathlib.Path("/home/z/my-project/download")

# ---- must be IN the shipped bytes (both flavors; minify stays off) ----
PRESENT = [
    # the v1.23.67 fix (the screenshot bridge budget pair)
    b"SCREENSHOT_CALL_TIMEOUT_MS",            # the 35 s inner ceiling
    b"SCREENSHOT_BRIDGE_OUTER_MS",            # the 30 s named outer bound
    # the v1.23.66 fix (the restart-safe stall stamp)
    b"installPersistence",
    b"bridge_telemetry",                      # the SharedPreferences file
    b"lastStallAt",                           # the persisted key / field
    b"stall-stamp persistence deferred",      # the SignalApp wiring log
    # the v1.23.65 fix (the shared planner + age surface)
    b"Lcom/signal/receiver/util/CaptureUploadPlanner;",
    b"millisSinceLastStall",
    b"photo write timed out (Firestore channel stalled?)",
    b"no direct attempt, straight to the HTTPS bridge",
    b"skipping the direct probe, straight to ",
    b"photo fast lane (6 s probe + bridge)",
    # the v1.23.64 round-1 fix (must keep riding along)
    b"Lcom/signal/receiver/util/BridgeTelemetry;",
    b"stalledRecently",
    b"degraded FAST upload lane (6 s probe + bridge)",
    b"runDegradedWatch",
    b"/api/sig-bridge/pending",
    b"degraded fast poll served ",
    # control normal-by-default + the DIM pair (v1.23.64)
    b"dimControlDisplay",
    b"controlDisplayDim",
    b"DIM (stealth)",
    b"LIGHT (un-dim)",
    # prior-release regression sample (must keep riding along)
    b"ugpull", b"PULL UNLOCK",
    b"unlock_gestures",
    b"CrashGuard",
    b"WRITE_SETTINGS",
    b"proactively kicking the Firestore channel",
    b"/api/media/put",                       # the R2 media lane (v1.23.61+)
    b"kidSupportsR2Lane",                    # the R2 opt-in gate (v1.23.62+)
]

# ---- must be OUT of the shipped bytes (the blackout is gone) ----
ABSENT = [
    b"Lcom/signal/receiver/blackout/",
    b"BlackoutController",
    b"BlackoutService",
    b"BlackoutActivity",
    b"blackout_toggle",
    b"ctlarm",
    b"armFromKey",
    b"sessionCurtain",
    b"setDeviceBlackoutOn",
    b"blackoutOn",
    b"onControlArmed",
    b"BLACKOUT_ARMED",
    b"ARM BLACKOUT",
    b"BLACKOUT ARMED",
    b"RELEASE BLACKOUT",
]

# ---- must be OUT of the compiled manifest (AXML strings are UTF-16LE) ----
ABSENT_MANIFEST = [
    "FOREGROUND_SERVICE_SPECIAL_USE",
    ".blackout.BlackoutActivity",
    ".blackout.BlackoutService",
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


def find_config(zf):
    """aapt2 shortens res file names — identify the a11y config by content."""
    probe = b"canTakeScreenshot"
    probe16 = "canTakeScreenshot".encode("utf-16-le")
    for n in zf.namelist():
        if not (n.startswith("res/") and n.endswith(".xml")):
            continue
        blob = zf.read(n)
        if probe in blob or probe16 in blob:
            return n
    return None


def parse_axml_attrs(data):
    """{attrName: (dataType, intData)} of the accessibility-service element."""
    off, strings = 8, []
    while off < len(data):
        ctype, hsize, csize = struct.unpack_from("<HHI", data, off)
        if ctype == 0x0001:  # string pool
            scount = struct.unpack_from("<I", data, off + 8)[0]
            soffset = struct.unpack_from("<I", data, off + 20)[0]
            for i in range(scount):
                (po,) = struct.unpack_from("<I", data, off + 28 + 4 * i)
                p = off + soffset + po
                l1 = data[p]
                p += 1
                if l1 & 0x80:
                    p += 1
                l2 = data[p]
                p += 1
                if l2 & 0x80:
                    l2b = data[p]
                    p += 1
                    l2 = ((l2 & 0x7F) << 8) | l2b
                strings.append(data[p:p + l2].decode("utf-8", "replace"))
        elif ctype == 0x0102:  # START_ELEMENT
            name = struct.unpack_from("<I", data, off + 20)[0]
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", data, off + 24)
            base = off + 16 + attr_start
            out = {}
            for i in range(attr_count):
                a = base + i * attr_size
                aname = struct.unpack_from("<I", data, a + 4)[0]
                dtype = data[a + 15]
                (ddata,) = struct.unpack_from("<I", data, a + 16)
                out[strings[aname] if aname != 0xFFFFFFFF else "?"] = (dtype, ddata)
            if name != 0xFFFFFFFF and strings[name] == "accessibility-service":
                return out
        off += csize
    return {}


def count_ours(dex_names, zf):
    """(total, ours) type-descriptor counts across every classes dex."""
    total = ours = 0
    for n in dex_names:
        data = zf.read(n)
        (str_count, str_off) = struct.unpack_from("<II", data, 0x38)
        str_data = []
        for i in range(str_count):
            (po,) = struct.unpack_from("<I", data, str_off + 4 * i)
            p = po
            while data[p] & 0x80:
                p += 1
            p += 1
            end = p
            while data[end] != 0:
                end += 1
            str_data.append(data[p:end])
        (t, toff) = struct.unpack_from("<II", data, 0x40)
        for i in range(t):
            (sidx,) = struct.unpack_from("<I", data, toff + 4 * i)
            s = str_data[sidx].decode("utf-8", "replace")
            total += 1
            if s.startswith("Lcom/signal/receiver/"):
                ours += 1
    return total, ours


fails = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        fails.append(name)


rel = api(f"https://api.github.com/repos/{REPO}/releases?per_page=10")
v = [r for r in rel if r.get("tag_name", "").startswith(TAG)]
if not v:
    print(f"NO {TAG} RELEASE FOUND")
    sys.exit(1)
v = v[0]
print(f"release: {v['tag_name']} — {v['name']}")

for a in v["assets"]:
    if not a["name"].endswith(".apk"):
        continue
    kind = "kid" if a["name"].endswith("-kid.apk") else "full"
    print(f"\n===== {kind.upper()} — {a['name']} ({round(a['size']/1048576, 2)} MB) =====")
    data = api(a["url"], accept="application/octet-stream")
    out = DL / a["name"]
    out.write_bytes(data)
    print(f"  downloaded: {len(data)} bytes -> {out}")

    zf = zipfile.ZipFile(io.BytesIO(data))
    dex_names = [n for n in zf.namelist() if re.match(r"classes\d*\.dex$", n)]
    dex = b"".join(zf.read(n) for n in dex_names)
    manifest = zf.read("AndroidManifest.xml")

    # zip + packaging band
    bad = zf.testzip()
    check("zip integrity clean", bad is None)
    check("packaging band 33-38 MB", 33 * 1048576 < len(data) < 38 * 1048576)

    # version forensics
    def has16(s):
        return s.encode("utf-16-le") in manifest
    expect_kid = kind == "kid"
    name_ok = has16("1.23.67") and (has16("1.23.67-kid") == expect_kid)
    check(f"versionName 1.23.67{'-kid' if expect_kid else ''}", name_ok)
    check("no stale 1.23.66", not has16("1.23.66"))
    check("versionCode 185", (185).to_bytes(4, "little") in manifest)

    # manifest absence (the blackout components + its permission)
    for s in ABSENT_MANIFEST:
        check(f"manifest free of {s}", not has16(s))

    # DEX presence
    for m in PRESENT:
        check(f"DEX has: {m.decode('utf-8', 'replace')[:56]}", m in dex)
    # DEX absence
    for m in ABSENT:
        check(f"DEX free of: {m.decode('utf-8', 'replace')[:56]}", m not in dex)

    # the compiled a11y service config (flavor discipline)
    cfg = find_config(zf)
    check(f"a11y config present ({cfg})", cfg is not None)
    if cfg:
        attrs = parse_axml_attrs(zf.read(cfg))
        if expect_kid:
            ev = attrs.get("accessibilityEventTypes")
            got = ev[1] if ev else None
            check(
                "kid config: event types == 0x4801 (v1.23.31 recorder minimum; "
                f"got {hex(got) if got is not None else 'ABSENT'})",
                got == 0x4801,
            )
            check(
                "kid config: canRetrieveWindowContent == true",
                attrs.get("canRetrieveWindowContent", (0, 0))[1] == 0xFFFFFFFF,
            )
            check("kid config: no motion-events phantom flag",
                  "flagRequestMotionEvents" not in attrs)
        else:
            check(
                "FULL config still event-less (owner gains no observation power)",
                "canRetrieveWindowContent" not in attrs
                and "accessibilityEventTypes" not in attrs,
            )

    # our package intact
    total, ours = count_ours(dex_names, zf)
    check(f"our package intact >= 2,100 (now {ours}; total {total})", ours >= 2_100)

    # v2 signature block (v2-only signing, minSdk 26)
    check("v2 signature block present", b"APK Sig Block 42" in data)
    zf.close()

# ---- deployed Worker probe: the routes the ladders depend on ----
print("\n===== deployed Worker route probe =====")
PROBES = [
    ("/api/sig-bridge/pending", [401]),   # the degraded poll route
    ("/api/sig-bridge/write", [401]),     # THE photo/screenshot bridge lane
    ("/api/health", [200]),
    ("/api/media/put", [401, 503]),       # R2 lane regression probes
    ("/api/media/get", [401, 503]),
    ("/api/media/delete", [401, 503]),
]
for route, acceptable in PROBES:
    method = "GET" if route == "/api/health" else "POST"
    d = None if method == "GET" else b"{}"
    try:
        req = urllib.request.Request(
            "https://signal-alarm-push.salman61902.workers.dev" + route,
            data=d, method=method,
            headers={"Content-Type": "application/json", "User-Agent": "verify-script"})
        try:
            with urllib.request.urlopen(req, timeout=20) as r:
                code = r.status
                r.read(200)
        except urllib.error.HTTPError as e:
            code = e.code
            e.read(200)
        verdict = "LIVE" if code in acceptable else ("MISSING?" if code == 404 else "UNEXPECTED")
        print(f"  [{'PASS' if code in acceptable else 'FAIL'}] {route}: HTTP {code} -> {verdict}")
        if code not in acceptable:
            fails.append(route)
    except Exception as e:
        print(f"  [FAIL] {route}: probe error {e}")
        fails.append(route)

print("\n" + "=" * 50)
if fails:
    print(f"RESULT: {len(fails)} FAIL(S)")
    for f in fails:
        print(f"  - {f}")
    sys.exit(1)
print("RESULT: ALL PASS — v1.23.67 is live in the shipped bytes")
