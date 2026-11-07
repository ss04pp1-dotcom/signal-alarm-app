#!/usr/bin/env python3
"""v1.23.23 APK delivery proof — the HONEST POWER FEEDBACK build is really
inside the shipped artifacts (kid + full): the ack-follow result texts, the
reason translator, the ADMIN HEALTH card, the powerErr doc fields + writer,
every prior-release regression marker, the slim size held and our package
intact.

Run: python3 check_apk_v1_23_23.py <gh_token>   (downloads both APKs from
the v1.23.23 release of ss04pp1-dotcom/signal-alarm-app first).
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
    if "v1.23.23" not in by_tag:
        print("FAIL: v1.23.23 release not found")
        sys.exit(1)
    # Private-repo asset download goes through the API asset endpoint with
    # the octet-stream Accept header (the browser URL 404s without a web
    # session); the redirect target must NOT carry the auth header.
    assets = {a["name"]: a for a in by_tag["v1.23.23"]["assets"]}
    paths = {}
    for aname, kind in [(n, "full" if n.endswith("-full.apk") else "kid")
                        for n in assets]:
        a = assets[aname]
        path = f"/tmp/v1223-{kind}.apk"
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
    # --- v1.23.23 the powerErr doc fields (decoder literal: both flavors;
    #     the writer literal is kid-only below) ---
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

# Kid-only: lives in mergePowerErr / the ensure report path — the FULL
# flavor's R8 strips the unreachable kid chain (the established shape).
KID_ONLY_MARKERS = [
    b"power err merge failed",
    (b"write_settings"),  # the v1.23.21 kid chain step shape, re-asserted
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

        res = len(data) < 26 * 1048576
        print(f"  [{'PASS' if res else 'FAIL'}] slim size kept (< 26 MB)")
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
            for m in KID_ONLY_MARKERS:
                res = m in dex
                print(f"  [{'PASS' if res else 'FAIL'}] DEX marker (kid-only): "
                      f"{m.decode('utf-8', 'replace')}")
                ok &= res
        res = ("1.23.23".encode("utf-8") in manifest
               or "1.23.23".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest carries 1.23.23")
        ok &= res
        res = not ("1.23.22".encode("utf-8") in manifest
                   or "1.23.22".encode("utf-16-le") in manifest)
        print(f"  [{'PASS' if res else 'FAIL'}] manifest free of stale 1.23.22")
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
