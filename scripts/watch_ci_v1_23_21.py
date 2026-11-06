#!/usr/bin/env python3
"""watch_ci_v1_23_21.py — poll the v1.23.21 POWER CONSOLE CI run until it
ends; print the conclusion + the release the workflow auto-creates."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
RUN = "42244059925"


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
            # Surface the failed step names for a quick diagnosis.
            for j in api(f"actions/runs/{RUN}/jobs")["workflow_runs" if False else "jobs"]:
                for s in j["steps"]:
                    if s["conclusion"] not in ("success", "skipped", None):
                        print(f"  FAILED step: {s['name']} ({s['conclusion']})")
            sys.exit(1)
        print("CI GREEN.")
        for attempt in range(20):
            try:
                rel = api("releases/tags/v1.23.21")
                assets = [(a["name"], a["size"]) for a in rel["assets"]]
                if assets:
                    print(f"Release v1.23.21 assets: {assets}")
                    sys.exit(0)
            except Exception as e:
                pass
            time.sleep(15)
        print("Release assets not visible yet (workflow may still be uploading).")
        sys.exit(0)
    time.sleep(30)
print("Timed out waiting for CI.")
sys.exit(2)
