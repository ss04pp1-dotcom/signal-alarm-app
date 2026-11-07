#!/usr/bin/env python3
"""v1.23.24 APK delivery proof — the FULL RESTORE is really inside the
shipped artifacts (kid + full): the APK is BIG again (~34 MB, the library
mountain unshrunk — every ~47k descriptor ships), the v1.23.16..v1.23.23
feature surface rides along byte-identical, and the manifest carries
1.23.24 with no stale version.

Run: python3 check_apk_v1_23_24.py <gh_token>   (downloads both APKs from
the v1.23.24 release of ss04pp1-dotcom/signal-alarm-app first).
"""
import io
import json
import struct
import sys
import urllib.request
import zipfile

REPO = "ss04pp1-dotcom/signal-alarm-app"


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
    if "v1.23.24" not in by_tag:
        print("FAIL: v1.23.24 release not found")
        sys.exit(1)
    assets = {a["name"]: a for a in by_tag["v1.23.24"]["assets"]}
    paths = {}
    for aname, kind in [(n, "full" if n.endswith("-full.apk") else "kid")
                        for n in assets]:
        a = assets[aname]
        path = f"/tmp/v1224-{kind}.apk"
        with open(path, "wb") as f:
            f.write(fetch(
                f"https://api.github.com/repos/{REPO}/releases/assets/{a['id']}",
                token, binary=True, accept="application/octet-stream"))
        paths[kind] = path
        print(f"downloaded {path} ({aname})")
    return paths


EM = "\u2014"   # em dash
EL = "\u2026"   # ellipsis


def u(s):
    return s.encode("utf-8")


DEX_MARKERS = [
    # --- v1.23.23 the ack-follow (the green lie fix) ---
    u(f"Sent {EM} waiting for that phone to confirm{EL}"),
    u("Saved, but the phone is unreachable right now"),
    u(f"That phone is unreachable right now {EM} the setting is saved and "),
    u(f"That phone is unreachable right now {EM} the block is saved and applies "),
    u("That phone refused this power: "),
    u("That phone refused the camera block: "),
    u(f"Could not send {EM} check your connection and try again."),
    # --- v1.23.23 the reason translator ---
    u("Device admin is OFF on that phone"),
    u("Every admin power stays dead until then."),
    u('has not granted "Modify system settings"'),
    u("this ROM reserves the force-network-time power"),
    u("that phone rejected the PIN"),
    # --- v1.23.23 the ADMIN HEALTH card ---
    u("DEVICE ADMIN IS OFF on that phone"),
    u("green but does NOTHING until it is turned back on"),
    u("Last check-in on that phone refused:"),
    u("saved and keeps retrying every ~15 min."),
    # --- v1.23.23 the powerErr doc fields ---
    u("powerErr"),
    u("powerErrAt"),
    # --- the wire is UNCHANGED (no new signal type) ---
    b"ctl:",
    b"ctl_ok:",
    b"ctl_fail:",
    b"admin_power",
    # --- prior-release regression markers ---
    b"unlock_gestures",                              # v1.23.22
    b"WATCH THE FEED BELOW",
    b"Lcom/signal/receiver/admin/AdminPowers;",      # v1.23.21
    b"Power Console",
    b"APPLY ON THAT PHONE",
    b"screen_off_timeout",
    b"stay_on_while_plugged_in",
    b"Lcom/signal/receiver/admin/SecurityAdmin;",   # v1.23.19
    b"wipe_now",
    b"SET NEW UNLOCK PIN",
    b"SignalReceiver::RtOwner",                     # v1.23.20 session power
    b"SignalReceiver::HeartbeatTick",
    b"oemBackgroundLabel",
    b"=== signal-alarm report ===",                 # v1.23.18 CrashGuard
    b"crash_history.log",
    b"TURN credential cache invalidated",           # v1.23.17 self-healing
    b"rateSafeTakeScreenshot",                      # v1.23.15 capture gate
    b"ScreenshotHoldService",                       # v1.23.14 escort
    b"armLinkLossDeadline",                         # v1.23.13 link-loss watchdog
    b"PeerConnectionFactory",                       # WebRTC surface intact
]

# v1.23.24 RESTORE PROOF: in the shrunk builds these were KID-ONLY (the
# full flavor's R8 stripped the unreachable kid chain); with minify OFF
# again they must ship in BOTH flavors — dead code rides along again.
RESTORE_MARKERS = [
    b"power err merge failed",   # mergePowerErr writer
    b"write_settings",           # the kid chain step key
    b"requestDeviceAdmin",       # the kid chain admin step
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


def main(token):
    paths = download_apks(token)
    ok = True
    for kind in ("full", "kid"):
        path = paths[kind]
        data = open(path, "rb").read()
        zf = zipfile.ZipFile(io.BytesIO(data))
        print(f"\n{kind} — {round(len(data) / 1048576, 2)} MB")
        dex_names = [n for n in zf.namelist() if n.endswith(".dex")]
        dex = b"".join(zf.read(n) for n in dex_names)
        manifest = zf.read("AndroidManifest.xml")

        # THE RESTORE: the APK is BIG again — v1.23.15 measured 33.99 MB;
        # the shrunk v1.23.23 was 23.03/23.08. Anything >= 30 MB proves
        # the shrinker is gone (the ~11 MB library mountain is back).
        res = 30 * 1048576 <= len(data) <= 40 * 1048576
        print(f"  [{'PASS' if res else 'FAIL'}] FULL size restored "
              f"(30-40 MB; v1.23.23 shrunk was 23.0/23.1)")
        ok &= res
        total, ours = count_ours(dex_names, zf)
        # THE RESTORE: the unshrunk v1.23.15 carried 47,095 total
        # descriptors; the shrinker amputated the library fat. >= 45,000
        # proves the whole library set ships again.
        res = total >= 45_000
        print(f"  [{'PASS' if res else 'FAIL'}] library mountain restored "
              f">= 45,000 descriptors (now {total})")
        ok &= res
        res = ours >= 1_818
        print(f"  [{'PASS' if res else 'FAIL'}] our package intact >= 1,818 "
              f"(the v1.23.15 count; now {ours})")
        ok &= res
        for m in DEX_MARKERS:
            res = m in dex
            shown = m.decode("utf-8", "replace")
            print(f"  [{'PASS' if res else 'FAIL'}] DEX marker: {shown}")
            ok &= res
        for m in RESTORE_MARKERS:
            res = m in dex
            print(f"  [{'PASS' if res else 'FAIL'}] restore marker "
                  f"(kid chain ships unshrunk): {m.decode('utf-8', 'replace')}")
            ok &= res
        res = ("1.23.24".encode("utf-8") in manifest
               or "1.23.24".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.24")
        ok &= res
        res = not ("1.23.23".encode("utf-8") in manifest
                   or "1.23.23".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.23")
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
    main(sys.argv[1] if len(sys.argv) > 1 else None)
