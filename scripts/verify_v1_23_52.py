#!/usr/bin/env python3
"""Forensics for v1.23.52: download both APKs, verify manifests, DEX markers, signing."""
import json
import re
import subprocess
import sys
import urllib.request
import os

REPO = "ss04pp1-dotcom/signal-alarm-app"
TAG = "v1.23.52"
OUT = "/home/z/my-project/download"


def get_token():
    url = subprocess.run(
        ["git", "-C", "/home/z/my-project/signal-alarm-app", "remote", "get-url", "origin"],
        capture_output=True, text=True,
    ).stdout.strip()
    m = re.search(r"https://([^:@]+)@github\.com", url)
    return m.group(1) if m else None


def api(path, token):
    req = urllib.request.Request(f"https://api.github.com{path}")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def main():
    token = get_token()
    rel = api(f"/repos/{REPO}/releases/tags/{TAG}", token)
    assets = {a["name"]: a for a in rel.get("assets", [])}
    print(f"release {TAG}: {rel['name']} draft={rel['draft']}")
    os.makedirs(OUT, exist_ok=True)
    paths = {}
    for name in (f"SignalAlarm-{TAG}-full.apk", f"SignalAlarm-{TAG}-kid.apk"):
        a = assets.get(name)
        if not a:
            print(f"MISSING asset {name}")
            return 1
        p = os.path.join(OUT, name)
        print(f"downloading {name} ({a['size']}B)...")
        req = urllib.request.Request(
            f"https://api.github.com/repos/{REPO}/releases/assets/{a['id']}")
        if token:
            req.add_header("Authorization", f"token {token}")
        req.add_header("Accept", "application/octet-stream")
        req.add_header("User-Agent", "verify-script")
        with urllib.request.urlopen(req, timeout=300) as r, open(p, "wb") as f:
            f.write(r.read())
        paths[name] = p
        print(f"  -> {p} ({os.path.getsize(p)}B)")

    ok = True
    # aapt for manifest version
    aapt = "/tmp/my-project/android-sdk/build-tools/36.0.0/aapt2"
    for name, p in paths.items():
        dump = subprocess.run([aapt, "dump", "badging", p], capture_output=True, text=True).stdout
        m = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", dump)
        if not m:
            print(f"  {name}: BADGING PARSE FAIL")
            ok = False
            continue
        want_name = "1.23.52" if "full" in name else "1.23.52-kid"
        vok = m.group(2) == "170" and m.group(3) == want_name
        print(f"  {name}: code={m.group(2)} name={m.group(3)} -> {'OK' if vok else 'MISMATCH'}")
        ok = ok and vok

    # zip integrity
    for name, p in paths.items():
        zt = subprocess.run(["python3", "-c", f"import zipfile,sys; z=zipfile.ZipFile(sys.argv[1]); bad=z.testzip(); sys.exit(1 if bad else 0)", p])
        print(f"  {name}: zip integrity {'OK' if zt.returncode == 0 else 'FAIL'}")
        ok = ok and zt.returncode == 0

    # v2 signing: APK Signing Block presence via apksigner if available
    apksigner = "/tmp/my-project/android-sdk/build-tools/36.0.0/apksigner"
    if os.path.exists(apksigner):
        for name, p in paths.items():
            sv = subprocess.run(["java", "-jar", os.path.join(os.path.dirname(apksigner), "lib", "apksigner.jar"),
                                 "verify", "--print-certs", "-v", p], capture_output=True, text=True)
            # fallback: apksigner wrapper script needs java in PATH with specific setup; try wrapper directly
            if sv.returncode != 0:
                sv = subprocess.run([apksigner, "verify", "--print-certs", p], capture_output=True, text=True)
            schemes = "v2" in sv.stdout or "Verified using v2 scheme: true" in sv.stdout
            print(f"  {name}: apksigner rc={sv.returncode} v2={schemes} err={sv.stderr[:120]!r}")
    else:
        print("  apksigner not present — checking APK Sig Block v2 magic bytes")
        for name, p in paths.items():
            with open(p, "rb") as f:
                data = f.read()
            has_v2 = b"APK Sig Block 42" in data
            print(f"  {name}: APK Sig Block 42 magic = {has_v2}")
            ok = ok and has_v2

    # DEX markers for this train (string pool — search the EXTRACTED,
    # UNCOMPRESSED classes*.dex; the release APK's zip entries are deflated)
    markers = {
        "LV-2 wifi lock tag": b"SignalReceiver::LiveStreamWifi",
        "LV-9 mic muted honesty": b"live_audio_mic_muted",
        "UG-6 ugtotal wire": b"ugtotal:",
        "UG-2 lockq wire": b"lockq",
        "UG-14 store_corrupt": b"store_corrupt",
        "UG-1 replay refusal": b"recorded on a DIFFERENT phone",
        "baseline LiveStream tag": b"SignalReceiver::LiveStream",
    }
    import zipfile
    for name, p in paths.items():
        with zipfile.ZipFile(p) as z:
            dexes = [z.read(n) for n in z.namelist() if n.startswith("classes") and n.endswith(".dex")]
        blob = b"".join(dexes)
        print(f"  {name}: {len(dexes)} dex files, {len(blob)} bytes of dex")
        for label, needle in markers.items():
            found = needle in blob
            print(f"  {name}: DEX[{label}] {'FOUND' if found else 'ABSENT'}")
            if not found:
                ok = False
    print("\nFORENSICS:", "ALL PASS" if ok else "ISSUES FOUND")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
