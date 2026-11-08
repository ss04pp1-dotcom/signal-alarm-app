#!/usr/bin/env python3
"""v1.23.29 APK delivery proof — the KID-SIDE PATTERN CAPTURE build is
really inside the shipped artifacts (kid + full): the PatternRecorder
class + its FIXED detour geometry (both sides, per-axis bands, every-dot
clearance — the CI-caught soundness bug), the ScreenshotService pattern
wiring (content-changed arm, announcement arm, 120 ms ticker,
persistPattern naming), the kid flavor's event config
(viewClicked|announcement|contentChanged == 0x4801), the owner's
bestUnlockTrail promotion + honest verdicts, the ugpull/ugrec protocol,
prior-release regression markers, the packaging band and package intact.

Run: python3 check_apk_v1_23_29.py   (both APKs already fetched into the
download folder; the v1.23.27 script's shape).
"""
import io
import re
import struct
import sys
import zipfile

FULL = "/home/z/my-project/download/SignalAlarm-v1.23.29-full.apk"
KID = "/home/z/my-project/download/SignalAlarm-v1.23.29-kid.apk"

fails = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        fails.append(name)


def find_config(zf):
    """aapt2 shortens res file names (res/0K.xml...) — identify the a11y
    service config by CONTENT (the v1.23.27 proof's approach)."""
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
    """{attrName: (dataType, intData)} of the accessibility-service
    element. aapt2 compiles flag strings to ints: typeViewClicked=0x1,
    typeAnnouncement=0x4000, typeWindowContentChanged=0x800 ->
    accessibilityEventTypes == 0x4801 for v1.23.29."""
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
        # resolve string data offsets once (NUL-terminated MUTF-8)
        str_data = []
        for i in range(str_count):
            (po,) = struct.unpack_from("<I", data, str_off + 4 * i)
            # skip the ULEB128 utf16 length prefix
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


DEX_MARKERS = [
    # the new v1.23.29 pattern capture surface (minify stays off)
    b"Lcom/signal/receiver/unlock/PatternRecorder;",
    b"axisCellSpans",
    b"detourPoint",
    b"skippedIntermediates",
    b"buildPathStep",
    b"cellFromText",
    b"gridNumbers",
    b"closeIfIdle",
    b"discardOpenBurst",
    b"HIT_HALF_CELLS",
    b"DETOUR_DEPTH_LADDER",
    b"pattern trail saved: ",
    b"pattern trail observed but not replayable ",
    b"pattern trail persist failed",
    # owner-side promotion + honest verdicts (v1.23.29)
    b"unlocks with a PIN (v1.23.27+) or a pattern (v1.23.29+, ",
    b"PINs record on v1.23.27+; PATTERNs record on v1.23.29+ ",
    b"(AOSP-style pads only \xe2\x80\x94 some maker pads stay silent).",
    # the pull machinery (v1.23.27/28 regression)
    b"ugpull", b"ugrec:", b"PULL UNLOCK",
    b"unlock records pull answered: ",
    b"unlock records pull failed",
    b"unlock trail saved: ",
    b"Asking that phone for its recorded unlock trails",
    # prior release regression markers (sample across versions)
    b"answer received \xe2\x80\x94 negotiating ICE",
    b"wake-timeout status write failed",
    b"power err merge failed",
    b"unlock_gestures",
    b"WRITE_SETTINGS",
    b"admin_power",
    b"CrashGuard",
]


def main():
    print("== v1.23.29 APK delivery proof ==")
    for kind, path in (("full", FULL), ("kid", KID)):
        data = open(path, "rb").read()
        zf = zipfile.ZipFile(io.BytesIO(data))
        print(f"\n{kind} {round(len(data) / 1048576, 2)} MB")
        dex_names = [n for n in zf.namelist() if re.match(r"classes\d*\.dex$", n)]
        dex = b"".join(zf.read(n) for n in dex_names)
        manifest = zf.read("AndroidManifest.xml")

        check("restored packaging band 30-37 MB", 30 * 1048576 < len(data) < 37 * 1048576)
        total, ours = count_ours(dex_names, zf)
        check(f"our package intact >= 2,100 (now {ours}; total {total})", ours >= 2_100)

        for m in DEX_MARKERS:
            shown = m.decode("utf-8", "replace")
            check(f"DEX marker: {shown[:52]}", m in dex)

        # the compiled a11y service config
        cfg_name = find_config(zf)
        check(f"a11y config present ({cfg_name})", cfg_name is not None)
        if cfg_name:
            attrs = parse_axml_attrs(zf.read(cfg_name))
            if kind == "kid":
                ev = attrs.get("accessibilityEventTypes")
                got = ev[1] if ev else None
                check(
                    "kid config: event types == 0x4801 "
                    f"(clicked|announcement|contentChanged; got {hex(got) if got is not None else 'ABSENT'})",
                    got == 0x4801,
                )
                check(
                    "kid config: canRetrieveWindowContent == true",
                    attrs.get("canRetrieveWindowContent", (0, 0))[1] == 0xFFFFFFFF,
                )
                check(
                    "kid config: no windowStateChanged chatter bit",
                    not (got is not None and got & 0x20),
                )
            else:
                check(
                    "FULL config still event-less (owner gains no observation power)",
                    "canRetrieveWindowContent" not in attrs
                    and "accessibilityEventTypes" not in attrs,
                )

        v129 = "1.23.29".encode("utf-16-le") in manifest or b"1.23.29" in manifest
        check("manifest carries 1.23.29", v129)
        v128 = "1.23.28".encode("utf-16-le") in manifest or b"1.23.28" in manifest
        check("manifest free of stale 1.23.28", not v128)

        # zip integrity
        bad = zf.testzip()
        check("zip integrity clean", bad is None)
        zf.close()

    print()
    if fails:
        print(f"RESULT: {len(fails)} FAIL(S)")
        for f in fails:
            print(f"  - {f}")
        sys.exit(1)
    print("RESULT: ALL PASS")


if __name__ == "__main__":
    main()
