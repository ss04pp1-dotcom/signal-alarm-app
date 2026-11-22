#!/usr/bin/env python3
"""v1.23.98 release upload — local build (CI still billing-blocked)."""
import json, os, re, subprocess, sys, urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.98"
BASE = "/home/z/my-project/signal-alarm-app-live/release"
APKS = [f"{BASE}/SignalAlarm-1.23.98-full.apk", f"{BASE}/SignalAlarm-1.23.98-kid.apk"]
BODY = (
    "v1.23.98 — the \"sobi r niche HD lekha thake na, kintu dhokar age lekha thake\" round.\n\n"
    "THE VIEWER'S HD PILL: the owner confirmed the v1.23.96 zoom works (1:1 zooms in, FIT goes "
    "back), but reported that the HD text under every photo — visible on the Snapshots card "
    "BEFORE tapping in — disappeared once inside the full-screen viewer, exactly where you need "
    "it: at 1:1 you cannot tell whether you are looking at the sharp HD copy or the soft 1600 px "
    "standard preview without backing out. The honest size/quality line now rides INSIDE the "
    "viewer as a bottom pill under the photo: green \"HD COPY 2448×3264 • 3.3 MB\" or dark "
    "\"STANDARD 1600×1200 • 240.0 KB\". The pill swallows its own taps, so touching it never "
    "closes the viewer, and the card hint now names it (\"The pill under the photo tells you "
    "which copy it is (green = HD)\").\n\n"
    "Both flavors signed with the production key (cert 9C:D0:F9:F5:...:4B:D6:20), "
    "3/3 DEX markers verified per flavor by scripts/verify_v1_23_98.py, 552+552 unit tests green. "
    "Install is a plain update-over (same key, 216 over 215)."
)

def main():
    token = subprocess.check_output(["git", "remote", "get-url", "origin"], text=True,
                                    cwd="/home/z/my-project/signal-alarm-app-live")
    m = re.search(r"https://([^@]+)@", token)
    if not m:
        sys.exit("no token in remote URL")
    tok = m.group(1)
    api = f"https://api.github.com/repos/{REPO}/releases"

    # release by tag (create if missing)
    try:
        req = urllib.request.Request(f"{api}/tags/{TAG}",
                                     headers={"Authorization": f"token {tok}"})
        with urllib.request.urlopen(req) as r:
            release = json.loads(r.read())
    except urllib.error.HTTPError:
        body = json.dumps({"tag_name": TAG, "name": TAG, "body": BODY,
                           "draft": False, "target_commitish": "main"}).encode()
        req = urllib.request.Request(api, data=body, method="POST",
                                     headers={"Authorization": f"token {tok}",
                                              "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req) as r:
            release = json.loads(r.read())

    # wipe any stale assets with the same names (idempotent re-run)
    for a in release.get("assets", []):
        if a["name"] in [os.path.basename(p) for p in APKS]:
            dreq = urllib.request.Request(a["url"], method="DELETE",
                                          headers={"Authorization": f"token {tok}"})
            try:
                urllib.request.urlopen(dreq)
                print(f"deleted stale asset {a['name']}")
            except urllib.error.HTTPError as e:
                print(f"could not delete {a['name']}: {e.code}")

    upload = release["upload_url"].replace("{?name,label}", "")
    for path in APKS:
        name = os.path.basename(path)
        data = open(path, "rb").read()
        req = urllib.request.Request(f"{upload}?name={name}", data=data, method="POST",
                                     headers={"Authorization": f"token {tok}",
                                              "Content-Type": "application/vnd.android.package-archive"})
        with urllib.request.urlopen(req) as r:
            asset = json.loads(r.read())
        print(f"uploaded {name}: {asset['size']} bytes (id {asset['id']})")

    print(f"release {TAG} live: {release.get('html_url')}")

if __name__ == "__main__":
    main()
