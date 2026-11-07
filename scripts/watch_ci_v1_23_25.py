#!/usr/bin/env python3
"""watch_ci_v1_23_24.py — poll the v1.23.25 WAKE-TIMEOUT AUTOPSY CI run until it
ends; print the conclusion + the release the workflow auto-creates."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"


def token():
    url = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], cwd="/home/z/my-project/signal-alarm-app"
    ).decode().strip()
    return url.split("https://", 1)[1].split("@", 1)[0]


def api(path):
    req = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/{path}",
        headers={"Authorization": f"token {token()}", "User-Agent": "ci-watch"},
    )
    with urllib.request.urlopen(req) as r:
        return json.load(r)


# Find the run for head SHA d7a2ce0 (the v1.23.25 commit); fall back to
# the newest run on main.
sha = subprocess.check_output(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "rev-parse", "HEAD"]
).decode().strip()
runs = api(f"actions/runs?head_sha={sha}&per_page=5")["workflow_runs"]
if not runs:
    runs = [r for r in api("actions/runs?branch=main&per_page=10")["workflow_runs"]
            if r["head_sha"].startswith(sha[:10])]
RUN = str(runs[0]["id"]) if runs else None
if RUN is None:
    runs = api("actions/runs?branch=main&per_page=1")["workflow_runs"]
    RUN = str(runs[0]["id"])
print(f"watching run {RUN} for {sha[:10]}")

deadline = time.time() + 40 * 60
last = None
while time.time() < deadline:
    run = api(f"actions/runs/{RUN}")
    status, conclusion = run["status"], run.get("conclusion")
    key = (status, conclusion)
    if key != last:
        print(f"[{time.strftime('%H:%M:%S')}] status={status} conclusion={conclusion}", flush=True)
        last = key
    if status == "completed":
        if conclusion != "success":
            for j in api(f"actions/runs/{RUN}/jobs")["jobs"]:
                for s in j["steps"]:
                    if s["conclusion"] not in ("success", "skipped", None):
                        print(f"  FAILED step: {s['name']} ({s['conclusion']})")
            sys.exit(1)
        print("CI GREEN.")
        for attempt in range(20):
            try:
                rel = api("releases/tags/v1.23.25")
                assets = [(a["name"], a["size"]) for a in rel["assets"]]
                if assets:
                    print(f"Release v1.23.25 assets: {assets}")
                    sys.exit(0)
            except Exception:
                pass
            time.sleep(15)
        print("Release assets not visible yet (workflow may still be uploading).")
        sys.exit(0)
    time.sleep(30)
