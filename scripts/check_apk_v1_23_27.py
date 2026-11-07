#!/usr/bin/env python3
"""v1.23.27 APK delivery proof — the UNLOCK RECORDS PULL build is really
inside the shipped artifacts (kid + full): the ugpull/ugrec protocol, the
UnlockRecorder burst machine + injection guard, the ScreenshotService
keyguard wiring, the pull's session flow + honest verdicts, the PULL
button + digit hints, the kid flavor's event config, every prior-release
regression marker, the restored (~34 MB) size band and our package intact.

Run: python3 check_apk_v1_23_27.py <gh_token>   (downloads both APKs from
the v1.23.27 release of ss04pp1-dotcom/signal-alarm-app first).
"""
import io
import json
import struct
import sys
import urllib.request
import zipfile

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.27"


class NoAuthRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return urllib.request.Request(newurl, method="GET")


def fetch(url, token, binary=False, accept=None):
    headers = {"User-Agent": "apk-proof"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    if accept:
        headers["Accept"] = accept
    opener = urllib.request.build_opener(NoAuthRedirect)
    with opener.open(urllib.request.Request(url, headers=headers), timeout=180) as r:
        data = r.read()
    return data if binary else data.decode("utf-8", "replace")


def download_apks(token):
    rel = json.loads(fetch(f"https://api.github.com/repos/{REPO}/releases", token))
    by_tag = {r["tag_name"]: r for r in rel}
    if TAG not in by_tag:
        print("FAIL: release not found")
        sys.exit(1)
    assets = {a["name"]: a for a in by_tag[TAG]["assets"]}
    paths = {}
    for aname in assets:
        kind = "full" if aname.endswith("-full.apk") else "kid"
        a = assets[aname]
        path = f"/tmp/v1227-{kind}.apk"
        with open(path, "wb") as f:
            f.write(fetch(
                f"https://api.github.com/repos/{REPO}/releases/assets/{a['id']}",
                token, binary=True, accept="application/octet-stream"))
        paths[kind] = path
        print(f"downloaded {path} ({aname})")
    return paths


EM = "\u2014"   # em dash
EL = "\u2026"   # ellipsis
MD = "\u00b7"   # middle dot (the digitsHint separator)


def u(s):
    return s.encode("utf-8")


DEX_MARKERS = [
    # --- v1.23.27 the ugpull / ugrec protocol ---
    b"ugpull",
    b"ugrec:",
    b"Lcom/signal/receiver/unlock/UnlockRecorder;",   # the new kid-side class
    b"Lcom/signal/receiver/ui/control/UnlockGestureStore$WireAssembler;",
    # --- v1.23.27 the kid-side recorder (method names ship: minify OFF) ---
    b"controlSessionActive",
    b"digitFrom",
    b"looksLikeWrongTry",
    b"discardOpenBurst",
    b"onKeyguardLocked",
    u("unlock trail saved: "),
    u("unlock trail persist failed"),
    # NOTE: "unlock-record event failed: " is deliberately NOT here — the
    # onAccessibilityEvent body sits behind `if (!AppMode.KID) return` and
    # AppMode.KID is a compile-time constant per flavor, so the FULL build
    # dead-code-eliminates that whole path (verified: absent from the full
    # DEX, present in the kid DEX — the flavor discipline working).
    # --- v1.23.27 the pull answer (kid service) ---
    u("unlock records pull answered: "),
    b"pull_failed",
    # --- v1.23.27 the owner's pull flow + honest verdicts ---
    b"pullFromPhone",
    b"onUnlockRecords",
    b"ugrecAssembler",
    u(f") to fetch its recorded unlocks{EL}"),
    u("Asking that phone for its recorded unlock trails" + EL),
    u("Could not start the pull session"),
    u("That phone refused the pull ("),
    u("That phone has no recorded unlock trails yet. It records "),
    u(f" them automatically whenever its holder unlocks with a PIN {EM} "),
    u(" trail(s) still arrived and were saved."),
    u("Pulled "),
    u(f" trail(s) from that phone {EM} they are in the list above, ready to REPLAY."),
    # --- v1.23.27 the screen: PULL button + hints + docs ---
    u("\u2b07 PULL FROM THAT PHONE"),
    u("digits "),
    u(" trail(s) arrived so far" + EL),
    u("v1.23.27 or newer"),
    u("pattern unlocks leave no recordable trail"),
    u("never through any server"),
    u("the holder's real"),
    b"digitsHint",
    b"wireChunks",
    # --- the wire surface is EXTENDED, the old commands unchanged ---
    b"ctl:",
    b"ctl_ok:",
    b"ctl_fail:",
    b"admin_power",
    # --- prior-release regression markers ---
    b"unlock_gestures",                              # v1.23.22
    b"WATCH THE FEED BELOW",
    u("Sent \u2014 waiting for that phone to confirm"),  # v1.23.23
    u("DEVICE ADMIN IS OFF on that phone"),
    b"powerErr",
    b"powerErrAt",
    u("wake-timeout status write failed"),           # v1.23.25
    u("answer received \u2014 negotiating ICE"),     # v1.23.26
    b"Lcom/signal/receiver/admin/AdminPowers;",      # v1.23.21
    b"APPLY ON THAT PHONE",
    b"Lcom/signal/receiver/admin/SecurityAdmin;",   # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"SignalReceiver::RtOwner",                     # v1.23.20 session power
    b"SignalReceiver::HeartbeatTick",
    b"=== signal-alarm report ===",                 # v1.23.18 CrashGuard
    b"TURN credential cache invalidated",           # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                      # v1.23.15 capture gate
    b"ScreenshotHoldService",                       # v1.23.14 escort
    b"armLinkLossDeadline",                         # v1.23.13 link-loss watchdog
    b"PeerConnectionFactory",                       # WebRTC surface intact
]

# Minify is OFF since the v1.23.24 restore — the kid chain ships in BOTH
# flavors; we still assert it on the kid APK (the flavor it must never miss).
KID_CHAIN_MARKERS = [
    b"power err merge failed",
    b"write_settings",
    # The a11y-event wiring string — compile-time dead in the FULL flavor
    # (AppMode.KID constant + early return), alive in the kid flavor:
    u("unlock-record event failed: "),
]


def count_ours(dex_names, zf):
    total = ours = 0
    for name in dex_names:
        data = zf.read(name)
        ssz, soff = struct.unpack_from("<II", data, 56)
        for i in range(ssz):
            (off,) = struct.unpack_from("<I", data, soff + 4 * i)
            p = off
            while data[p] & 0x80:
                p += 1
            p += 1
            end = data.index(b"\x00", p)
            s = data[p:end]
            if s.startswith(b"L") and s.endswith(b";") and s.count(b"/") >= 2:
                total += 1
                if s.startswith(b"Lcom/signal/receiver/"):
                    ours += 1
    return total, ours


def find_config(zf):
    """aapt2 shortens res file names (res/0K.xml...) — identify the a11y
    service config by CONTENT: it is the only res XML whose string pool
    carries the accessibility-service attribute names."""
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
    """{attrName: (dataType, intData)} of the accessibility-service element.
    aapt2 compiles flag strings to ints: typeViewClicked=0x1,
    typeAnnouncement=0x4000 -> accessibilityEventTypes == 0x4001."""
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
            base = off + 16 + attr_start  # attrExt begins at off+16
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


def main(token):
    paths = download_apks(token)
    ok = True
    for kind in ("full", "kid"):
        path = paths[kind]
        data = open(path, "rb").read()
        zf = zipfile.ZipFile(io.BytesIO(data))
        print(f"\n{kind} {round(len(data) / 1048576, 2)} MB")
        dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
        dex = b"".join(zf.read(n) for n in dex_names)
        manifest = zf.read("AndroidManifest.xml")

        res = 30 * 1048576 < len(data) < 37 * 1048576
        print(f"  [{'PASS' if res else 'FAIL'}] restored packaging band 30-37 MB")
        ok &= res
        total, ours = count_ours(dex_names, zf)
        res = ours >= 2_100
        print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 2,100 "
              f"(now {ours}; total {total})")
        ok &= res
        for m in DEX_MARKERS:
            res = m in dex
            shown = m.decode("utf-8", "replace") if isinstance(m, bytes) else m
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {shown}")
            ok &= res
        if kind == "kid":
            for m in KID_CHAIN_MARKERS:
                res = m in dex
                print(f"  [{'PASS' if res else 'FAIL'}] DEX marker (kid chain): "
                      f"{m.decode('utf-8', 'replace')}")
                ok &= res

        # --- the compiled a11y service config: kid watches exactly the two
        #     keyguard event types + content; the FULL build stays event-less
        cfg_name = find_config(zf)
        res = cfg_name is not None
        print(f"  [{'PASS' if res else 'FAIL'}] a11y config present ({cfg_name})")
        ok &= res
        if cfg_name:
            attrs = parse_axml_attrs(zf.read(cfg_name))
            if kind == "kid":
                ev = attrs.get("accessibilityEventTypes")
                res = ev is not None and ev[1] == 0x4001  # clicked|announcement
                print(f"  [{'PASS' if res else 'FAIL'}] kid config: event types == "
                      f"0x4001 (typeViewClicked|typeAnnouncement; got "
                      f"{hex(ev[1]) if ev else 'ABSENT'})")
                ok &= res
                res = ("canRetrieveWindowContent" in attrs and
                       attrs["canRetrieveWindowContent"][1] == 0xFFFFFFFF)
                print(f"  [{'PASS' if res else 'FAIL'}] kid config: "
                      f"canRetrieveWindowContent == true")
                ok &= res
                res = not (ev is not None and ev[1] & 0x20)  # windowStateChanged
                print(f"  [{'PASS' if res else 'FAIL'}] kid config: no v1.22.31 "
                      f"window-chatter flag in the event mask")
                ok &= res
            else:
                res = ("canRetrieveWindowContent" not in attrs and
                       "accessibilityEventTypes" not in attrs)
                print(f"  [{'PASS' if res else 'FAIL'}] FULL config still event-less "
                      f"(owner phone gains no observation power)")
                ok &= res

        res = ("1.23.27".encode("utf-8") in manifest
               or "1.23.27".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.27")
        ok &= res
        res = not ("1.23.26".encode("utf-8") in manifest
                   or "1.23.26".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.26")
        ok &= res
        res = (b"android.permission.WRITE_SETTINGS" in manifest
               or "android.permission.WRITE_SETTINGS".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] WRITE_SETTINGS still declared (v1.23.21)")
        ok &= res
        res = zf.testzip() is None
        print(f"  [{'PASS' if res else 'FAIL'}] zip integrity")
        ok &= res

    print("\nRESULT:", "ALL PASS" if ok else "FAILURES PRESENT")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "")
