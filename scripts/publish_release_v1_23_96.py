#!/usr/bin/env python3
"""v1.23.96 release upload — local build (CI still billing-blocked)."""
import json, os, re, subprocess, sys, urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.96"
BASE = "/home/z/my-project/signal-alarm-app-check/release"
APKS = [f"{BASE}/SignalAlarm-1.23.96-full.apk", f"{BASE}/SignalAlarm-1.23.96-kid.apk"]
BODY = (
    "v1.23.96 — the \"map er name sudhu loading e ase + standard/HD photo same lage\" round.\n\n"
    "MAP LABELS, TWO-TIER: the Overpass mirrors now need 25-30+ s for a rural query, so the "
    "old label ladder failed on every field attempt and the LOADING chip read as stuck forever. "
    "The area name now comes from Nominatim reverse (~0.5 s, Bengali) and draws on the map "
    "within a second; the rich village+road set retries behind it and replaces the fast label "
    "when it lands. A cancelled load can no longer strand the chip, and a genuine total failure "
    "now says AREA NAMES UNAVAILABLE instead of a fake eternal loading.\n\n"
    "1:1 PHOTO BUTTON: the full-screen viewer opened fit-to-screen, where an HD copy and its "
    "standard preview look identical. 1:1 jumps to true pixel scale in one tap — the standard "
    "copy turns visibly soft, the HD copy stays sharp. FIT goes back.\n\n"
    "Both flavors signed with the production key (cert 9C:D0:F9:F5:...:4B:D6:20), "
    "17/17 DEX markers verified by scripts/verify_v1_23_96.py. Install is a plain "
    "update-over (same key, 214 over 213)."
)

def main():
    token = subprocess.check_output(["git", "remote", "get-url", "origin"], text=True,
                                    cwd="/home/z/my-project/signal-alarm-app-check")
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
                           "draft": False}).encode()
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
    for apk in APKS:
        with open(apk, "rb") as f:
            data = f.read()
        req = urllib.request.Request(
            f"{upload}?name={os.path.basename(apk)}", data=data, method="POST",
            headers={"Authorization": f"token {tok}",
                     "Content-Type": "application/vnd.android.package-archive"})
        with urllib.request.urlopen(req) as r:
            print(f"uploaded {os.path.basename(apk)}: {r.status} ({len(data):,} B)")

    print(f"\n{TAG} released: https://github.com/{REPO}/releases/tag/{TAG}")

if __name__ == "__main__":
    main()
