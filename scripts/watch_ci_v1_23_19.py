#!/usr/bin/env python3
"""Poll the GitHub Actions run triggered by the v1.23.19 push."""
import json
import subprocess
import sys
import time
import os
import urllib.request

REMOTE = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "remote", "get-url", "origin"],
    capture_output=True, text=True).stdout.strip()
TOKEN = os.environ.get("GH_TOKEN") or (REMOTE.split("https://")[1].split("@")[0])
REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "rev-parse", "HEAD"],
    capture_output=True, text=True).stdout.strip()

def api(url):
    req = urllib.request.Request(url, headers={
        "Authorization": f"token {TOKEN}",
        "Accept": "application/vnd.github+json",
        "User-Agent": "verify-script",
    })
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)

deadline = time.time() + 11 * 60
print(f"HEAD {SHA[:8]} — polling CI…", flush=True)
while time.time() < deadline:
    runs = api(f"https://api.github.com/repos/{REPO}/actions/runs?head_sha={SHA}")
    for run in runs.get("workflow_runs", []):
        if run["head_sha"] == SHA:
            status, concl = run["status"], run["conclusion"]
            print(f"  run {run['id']} [{run['name']}]: {status} {concl or ''}", flush=True)
            if status == "completed":
                print(f"RESULT: {concl} (run {run['id']}, url {run['html_url']})", flush=True)
                sys.exit(0 if concl == "success" else 2)
    time.sleep(30)
print("TIMEOUT waiting for CI", flush=True)
sys.exit(3)
