#!/usr/bin/env python3
"""v1.23.85 — watch the Build APK + Deploy Backends workflows until both finish."""
import json
import re
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "4dd782c"  # v1.23.85 (versionCode 203)


def token():
    out = subprocess.run(
        ["git", "remote", "get-url", "origin"],
        capture_output=True, text=True,
        cwd="/home/z/my-project/signal-alarm-app-check",
    ).stdout.strip()
    m = re.search(r"https://([^@:/]+)@", out)
    if not m:
        sys.exit("no token in remote url")
    return m.group(1)


def api(path):
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        headers={"Authorization": f"Bearer {token()}", "Accept": "application/vnd.github+json"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def runs():
    data = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=20")
    return {w["name"]: w for w in data.get("workflow_runs", [])}


POLL = 60
DEADLINE = time.time() + 55 * 60
seen = {}
while time.time() < DEADLINE:
    try:
        cur = runs()
    except Exception as e:
        print(f"poll error: {e}", flush=True)
        time.sleep(POLL)
        continue
    for name, w in cur.items():
        key = (name, w["status"], w["conclusion"])
        if seen.get((name, w["id"])) != key:
            seen[(name, w["id"])] = key
            print(f"{name}: {w['status']}/{w['conclusion']} run={w['id']}", flush=True)
    wanted = ["Build APK", "Deploy Backends"]
    done = {n: cur.get(n, {}).get("status") == "completed" for n in wanted}
    if all(done.values()):
        print("ALL COMPLETE", flush=True)
        for n in wanted:
            print(f"{n} -> {cur[n]['conclusion']} ({cur[n]['html_url']})", flush=True)
        sys.exit(0)
    missing = [n for n in wanted if n not in cur]
    if missing:
        print(f"waiting for runs to appear: {missing}", flush=True)
    time.sleep(POLL)
print("TIMEOUT", flush=True)
sys.exit(2)
