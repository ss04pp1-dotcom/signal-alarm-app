#!/usr/bin/env python3
"""v1.23.91 delivery: create the GitHub release (CI still billing-blocked)
and upload the two locally-built, release-signed APKs."""
import json
import subprocess
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.91"

BODY = """Locally built + release-signed (CI blocked by the GitHub billing dispute — see 3e089e5).

Includes everything in v1.23.90 plus:
- ON-MAP PLACE/ROAD LABELS: village/town names + named major roads now draw ON the satellite map (OSM data via Overpass, 3 mirrors, cached) — "map er upore je bivinno jaygar name lekha thake"
- ONE MORE ZOOM RUNG (18 -> 19): rung 19 is a 2x enlarged crop of the real z18 imagery (marked with an on-screen badge) — never Esri's "Map data not yet available" placeholder

Certificate SHA-256: 9C:D0:F9:F5:0B:B0:05:11:CF:A1:41:10:13:EF:6D:30:C7:4A:46:F1:45:8D:99:D5:94:11:18:86:8F:4B:D6:20 (same as v1.22.4+ releases — updates install over v1.23.88/89/90)."""


def token():
    url = subprocess.run(
        ["git", "remote", "get-url", "origin"],
        capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app-check"
    ).stdout.strip()
    return url.split("//")[1].split("@")[0]


def api(path, method="GET", data=None):
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        method=method,
        headers={"Accept": "application/vnd.github+json",
                 "Authorization": "Bearer " + token()},
        data=data,
    )
    with urllib.request.urlopen(req, timeout=120) as r:
        body = r.read()
        return json.loads(body) if body else {}


def upload(url, path):
    with open(path, "rb") as f:
        data = f.read()
    req = urllib.request.Request(
        url, method="PUT", data=data,
        headers={"Authorization": "Bearer " + token(),
                 "Content-Type": "application/octet-stream"},
    )
    with urllib.request.urlopen(req, timeout=600) as r:
        print("upload", path, "->", r.status)


def main():
    try:
        rel = api(f"/repos/{REPO}/releases/tags/{TAG}")
        print("release exists:", rel["id"])
    except Exception:
        rel = api(f"/repos/{REPO}/releases", "POST",
                  json.dumps({"tag_name": TAG, "name": TAG, "body": BODY}).encode())
        print("release created:", rel["id"])
    for name in ("SignalAlarm-v1.23.91-full.apk", "SignalAlarm-v1.23.91-kid.apk"):
        upload(rel["upload_url"].replace("{?name,label}", f"?name={name}"),
               f"/home/z/my-project/download/{name}")
    assets = api(f"/repos/{REPO}/releases/tags/{TAG}")["assets"]
    print("ASSETS:", [(a["name"], a["size"]) for a in assets])


if __name__ == "__main__":
    main()
