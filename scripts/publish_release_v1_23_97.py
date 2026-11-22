#!/usr/bin/env python3
"""v1.23.97 release upload — local build (CI still billing-blocked)."""
import json, os, re, subprocess, sys, urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.97"
BASE = "/home/z/my-project/signal-alarm-app-check/release"
APKS = [f"{BASE}/SignalAlarm-1.23.97-full.apk", f"{BASE}/SignalAlarm-1.23.97-kid.apk"]
BODY = (
    "v1.23.97 — the \"live audio to kono vabei kaj korse na / shudhu bole je microphone blocked\" round.\n\n"
    "LIVE AUDIO, THE (SOURCE x RATE) LADDER: LIVE audio failed with \"microphone produced no audio\" on "
    "every attempt, while the same phone's 10-second ambient recording and realtime WebRTC audio both "
    "worked. The v1.23.89 fix changed the audio SOURCE but every rung still opened the mic at 8000 Hz — "
    "and a raw 8 kHz background capture is exactly what several budget HALs (MediaTek/Unisoc/EMUI) "
    "refuse, no matter the source. Every rung now carries its own rate: MIC@8000 -> MIC@16000 (the "
    "native-voice-rate rescue) -> VOICE_RECOGNITION@8k/16k -> CAMCORDER@8k/16k -> "
    "VOICE_COMMUNICATION@16000 (the class WebRTC uses successfully) -> MIC@48000 (last resort). A rung "
    "whose rate the HAL does not offer is skipped instantly; a rung that starts but delivers no frames "
    "or exact digital silence falls through to the next rung — only the last rung's silence reports the "
    "honest mic-muted. Transient empty reads no longer kill a stream. Captures above 8 kHz are folded "
    "back down on-device, so chunk sizes, uplink cost and owner-side playback stay byte-identical for "
    "mixed-version pairs.\n\n"
    "Both flavors signed with the production key (cert 9C:D0:F9:F5:...:4B:D6:20), "
    "12/12 DEX markers verified by scripts/verify_v1_23_97.py, 552+552 unit tests green. "
    "Install is a plain update-over (same key, 215 over 214)."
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
