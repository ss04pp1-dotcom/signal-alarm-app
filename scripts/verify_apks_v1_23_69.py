#!/usr/bin/env python3
"""v1.23.69 APK delivery proof — byte-level verification of both shipped
flavors against the stability-round fix set.

Run:  GH_WATCH_TOKEN=... python3 scripts/verify_apks_v1_23_69.py
(APKs must already be in /home/z/my-project/download; the script works on
the local bytes — no re-download.)
"""
import io
import pathlib
import re
import struct
import sys
import zipfile

DL = pathlib.Path("/home/z/my-project/download")

# ---- v1.23.69 stability-round markers (must be IN the shipped bytes) ----
PRESENT_NEW = [
    # A2: rejection-swallowing capture executor
    b"captureExecutorImpl",
    b"late capture delivery dropped",
    # A3: config-change recreation guard
    b"recreated after config change",
    # A4: dead-service capture retry guard
    b"capture retry skipped",
    # B1: relay-retry engine build guard
    b"relay-only retry build failed",
    # B4: honest send Booleans + paced pull
    b"rt lane refused a send",
    b"both rtc and rt refused",
    b"unlock pull aborted mid-trail",
    # B5: terminal session-scope cancels (cancel reasons are string literals)
    b"attempt 2 (relay-only) dead",
    b"attempt 1 dead, no relay possible",
    # B3: atomic wifi lock generation (field name, minify off)
    b"wifiLockGeneration",
    # C2: the legacy-plaintext ambiguity gate
    b"looksLikeLegacyPlaintext",
    # C3: transient open-failure retry + 3-day bound
    b"not openable right now (transient?)",
    b"unopenable for ",
    # C8/C12: honest callrec sync counters + lying-meta eviction
    b"refused to wipe",
    b"corrupt anchor, deleting the cloud copy",
]

# ---- prior-release regression markers (must keep riding along) ----
PRESENT_PRIOR = [
    # v1.23.64/65/67/68 capture lanes
    b"Lcom/signal/receiver/util/CaptureUploadPlanner;",
    b"millisSinceLastStall",
    b"Lcom/signal/receiver/util/BridgeTelemetry;",
    b"stalledRecently",
    b"degraded FAST upload lane (6 s probe + bridge)",
    b"runDegradedWatch",
    b"/api/sig-bridge/pending",
    b"SCREENSHOT_BRIDGE_OUTER_MS",
    # control normal-by-default + DIM/LIGHT pair (v1.23.64)
    b"dimControlDisplay",
    b"controlDisplayDim",
    b"DIM (stealth)",
    b"LIGHT (un-dim)",
    # unlock / R2 / CrashGuard sample
    b"ugpull", b"PULL UNLOCK", b"unlock_gestures",
    b"CrashGuard", b"WRITE_SETTINGS",
    b"/api/media/put", b"kidSupportsR2Lane",
]

# ---- the blackout stays gone ----
ABSENT = [
    b"Lcom/signal/receiver/blackout/",
    b"BlackoutController", b"BlackoutService", b"BlackoutActivity",
    b"blackout_toggle", b"ctlarm", b"armFromKey", b"sessionCurtain",
    b"setDeviceBlackoutOn", b"blackoutOn", b"onControlArmed",
    b"BLACKOUT_ARMED", b"ARM BLACKOUT", b"RELEASE BLACKOUT",
]
ABSENT_MANIFEST = [
    "FOREGROUND_SERVICE_SPECIAL_USE",
    ".blackout.BlackoutActivity",
    ".blackout.BlackoutService",
]


def find_config(zf):
    probe16 = "canTakeScreenshot".encode("utf-16-le")
    for n in zf.namelist():
        if n.startswith("res/") and n.endswith(".xml"):
            blob = zf.read(n)
            if "canTakeScreenshot".encode() in blob or probe16 in blob:
                return n
    return None


def parse_axml_attrs(data):
    off, strings = 8, []
    while off < len(data):
        ctype, hsize, csize = struct.unpack_from("<HHI", data, off)
        if ctype == 0x0001:
            scount = struct.unpack_from("<I", data, off + 8)[0]
            soffset = struct.unpack_from("<I", data, off + 20)[0]
            for i in range(scount):
                (po,) = struct.unpack_from("<I", data, off + 28 + 4 * i)
                p = off + soffset + po
                l1 = data[p]; p += 1
                if l1 & 0x80: p += 1
                l2 = data[p]; p += 1
                if l2 & 0x80:
                    l2b = data[p]; p += 1
                    l2 = ((l2 & 0x7F) << 8) | l2b
                strings.append(data[p:p + l2].decode("utf-8", "replace"))
        elif ctype == 0x0102:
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
    total = ours = 0
    for n in dex_names:
        data = zf.read(n)
        (str_count, str_off) = struct.unpack_from("<II", data, 0x38)
        str_data = []
        for i in range(str_count):
            (po,) = struct.unpack_from("<I", data, str_off + 4 * i)
            p = po
            while data[p] & 0x80: p += 1
            p += 1
            end = p
            while data[end] != 0: end += 1
            str_data.append(data[p:end])
        (t, toff) = struct.unpack_from("<II", data, 0x40)
        for i in range(t):
            (sidx,) = struct.unpack_from("<I", data, toff + 4 * i)
            s = str_data[sidx].decode("utf-8", "replace")
            total += 1
            if s.startswith("Lcom/signal/receiver/"):
                ours += 1
    return total, ours


def v2_signed(path):
    data = path.read_bytes()
    for off in range(len(data) - 22, max(len(data) - 22 - 65536, -1), -1):
        if data[off:off + 4] == b"PK\x05\x06":
            cd_offset = struct.unpack_from("<I", data, off + 16)[0]
            if cd_offset >= 24 and data[cd_offset - 16:cd_offset] == b"APK Sig Block 42":
                return True
            return False
    return False


fails = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        fails.append(name)


for kind in ("full", "kid"):
    path = DL / f"SignalAlarm-v1.23.69-{kind}.apk"
    print(f"\n===== {kind.upper()} — {path.name} ({round(path.stat().st_size/1048576, 2)} MB) =====")
    zf = zipfile.ZipFile(path)
    dex_names = [n for n in zf.namelist() if re.match(r"classes\d*\.dex$", n)]
    dex = b"".join(zf.read(n) for n in dex_names)
    manifest = zf.read("AndroidManifest.xml")

    def has16(s):
        return s.encode("utf-16-le") in manifest

    check("zip integrity clean", zf.testzip() is None)
    check("packaging band 33-38 MB", 33 * 1048576 < path.stat().st_size < 38 * 1048576)
    check("v2-signed (APK Sig Block present)", v2_signed(path))

    expect_kid = kind == "kid"
    check(
        f"versionName 1.23.69{'-kid' if expect_kid else ''}",
        has16("1.23.69") and (has16("1.23.69-kid") == expect_kid),
    )
    check("no stale 1.23.68", not has16("1.23.68"))
    check("versionCode 187", (187).to_bytes(4, "little") in manifest)

    for s in ABSENT_MANIFEST:
        check(f"manifest free of {s}", not has16(s))

    for m in PRESENT_NEW:
        check(f"DEX has (new): {m.decode('utf-8', 'replace')[:56]}", m in dex)
    for m in PRESENT_PRIOR:
        check(f"DEX has (prior): {m.decode('utf-8', 'replace')[:56]}", m in dex)
    for m in ABSENT:
        check(f"DEX free of: {m.decode('utf-8', 'replace')[:56]}", m not in dex)

    cfg = find_config(zf)
    check(f"a11y config present ({cfg})", cfg is not None)
    if cfg:
        attrs = parse_axml_attrs(zf.read(cfg))
        if expect_kid:
            ev = attrs.get("accessibilityEventTypes")
            got = ev[1] if ev else None
            check(f"kid a11y events == 0x4801 (got {hex(got) if got is not None else 'ABSENT'})", got == 0x4801)
            check("kid a11y canRetrieveWindowContent", attrs.get("canRetrieveWindowContent", (0, 0))[1] == 0xFFFFFFFF)
            check("kid a11y no motion-events phantom", "motionEventSources" not in attrs and "motionEventRoutes" not in attrs)
        else:
            check("FULL a11y config event-less", "accessibilityEventTypes" not in attrs)
            check("FULL a11y no window content", "canRetrieveWindowContent" not in attrs)

    total, ours = count_ours(dex_names, zf)
    print(f"  type descriptors: {total} total, {ours} ours (com/signal/receiver)")
    check("our descriptor count in band 2600-2800", 2600 < ours < 2800)

print()
if fails:
    print(f"RESULT: FAILED {len(fails)} check(s):")
    for f in fails:
        print("  -", f)
    sys.exit(1)
print("RESULT: ALL PASS — the v1.23.69 stability round is live in the shipped bytes")
