#!/usr/bin/env python3
"""v1.23.71 deploy-backends watch — polls the manual deploy_rules=true run
until it completes, printing only state changes and the final verdicts."""
import json
import re
import subprocess
import sys
import time
import urllib.request

RAW = subprocess.run(["git", "config", "--get", "remote.origin.url"],
                     capture_output=True, text=True).stdout
M = re.search(r"https://([^@]+)@", RAW)
TOKEN = M.group(1) if M else ""
REPO = "ss04pp1-dotcom/signal-alarm-app"


def api(path):
    req = urllib.request.Request(f"https://api.github.com{path}")
    req.add_header("Authorization", f"token {TOKEN}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("User-Agent", "deploy-watch")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def main():
    deadline = time.time() + 20 * 60
    last = None
    while time.time() < deadline:
        runs = api(f"/repos/{REPO}/actions/workflows/deploy-backends.yml/runs?per_page=3")
        entries = [r for r in runs.get("workflow_runs", [])
                   if r["event"] == "workflow_dispatch"]
        run = entries[0] if entries else None
        if not run:
            print("no dispatch run yet...", flush=True)
            time.sleep(15)
            continue
        state = (run["status"], run.get("conclusion"))
        if state != last:
            print(f"run {run['id']}: {state[0]} / {state[1]}", flush=True)
            last = state
        if run["status"] == "completed":
            jobs = api(f"/repos/{REPO}/actions/runs/{run['id']}/jobs")
            for job in jobs.get("jobs", []):
                print(f"  job {job['name']}: {job.get('conclusion')}")
                for st in job.get("steps", []):
                    print(f"    {st['name']}: {st.get('conclusion')}")
            print(f"RUN URL: {run['html_url']}")
            sys.exit(0 if run.get("conclusion") == "success" else 1)
        time.sleep(30)
    print("TIMEOUT waiting for deploy run")
    sys.exit(2)


if __name__ == "__main__":
    main()
