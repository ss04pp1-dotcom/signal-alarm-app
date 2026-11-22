#!/usr/bin/env python3
"""v1.23.99 release upload — local build (CI still billing-blocked)."""
import json, os, re, subprocess, sys, urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.99"
PROJ = "/home/z/my-project/signal-alarm-app-check"
APKS = [
    f"{PROJ}/app/build/outputs/apk/full/release/app-full-release.apk",
    f"{PROJ}/app/build/outputs/apk/kid/release/app-kid-release.apk",
]
NAMES = ["SignalAlarm-1.23.99-full.apk", "SignalAlarm-1.23.99-kid.apk"]
BODY = (
    "v1.23.99 — the \"phone akai lock hosse bar bar\" round: THE STALE-LOCK GUARD.\n\n"
    "THE FIELD REPORT: the protected phone kept locking BY ITSELF, again and again, with "
    "nobody sending anything.\n\n"
    "ROOT CAUSE — the lock_now twin of the disease v1.23.80's stale-ring guard cured for the "
    "siren. A lock_now doc whose delivered-mark failed both lanes (dead Firestore channel + a "
    "refused bridge write on a half-broken session) stays non-terminal for its whole 24 h TTL "
    "while the delivery safety nets keep re-serving it. lockNow() is the one command that runs "
    "NO foreground service — it finishes instantly, darkens the screen and the process loses "
    "priority, so its terminal write is the likeliest of all to die with the process. Every "
    "time the 30-min dedupe window expired, the next catch-up re-dispatched the SAME doc and "
    "the screen locked AGAIN — mid-use, every ~30-45 min, for up to 24 h.\n\n"
    "THE FIX: a lock_now command older than 10 minutes (the owner's own give-up point, the "
    "observeLockResult ceiling) NEVER locks — a stale doc skips the DPM lock and falls to the "
    "hardened delivered ladder so the honest terminal lands and the re-serving stops. "
    "staleLockVerdict() is JVM-locked in StaleLockVerdictTest. The owner's 10-min give-up text "
    "now says to press Lock again instead of promising a late lock.\n\n"
    "Both flavors signed with the production key (cert 9C:D0:F9:F5:...:4B:D6:20), "
    "versionCode 217 over 216, DEX markers verified per flavor by scripts/verify_v1_23_99.py, "
    "50 unit-test suites green. Install is a plain update-over (same key)."
)

def main():
    token = subprocess.check_output(["git", "remote", "get-url", "origin"], text=True, cwd=PROJ)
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
        if a["name"] in NAMES:
            dreq = urllib.request.Request(a["url"], method="DELETE",
                                          headers={"Authorization": f"token {tok}"})
            try:
                urllib.request.urlopen(dreq)
                print(f"deleted stale asset {a['name']}")
            except urllib.error.HTTPError as e:
                print(f"could not delete {a['name']}: {e.code}")

    upload = release["upload_url"].replace("{?name,label}", "")
    for path, name in zip(APKS, NAMES):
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
