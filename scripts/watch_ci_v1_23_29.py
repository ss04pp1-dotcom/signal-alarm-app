#!/usr/bin/env python3
"""watch_ci_v1_23_29.py — poll the v1.23.29 CI run until it ends; print the
conclusion + the release the workflow auto-creates."""
import json
import os
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "888e083"  # the v1.23.29 release commit itself (docstring checked: no drift)


def token():
    # v1.23.33 (audit M-69): GH_TOKEN env first — the remote-URL parse below
    # is only the fallback (machine-bound + accidental-leak pattern).
    env = os.environ.get("GH_TOKEN")
    if env:
        return env
    url = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], cwd="/home/z/my-project/signal-alarm-app"
    ).decode().strip()
    return url.split("https://", 1)[1].split("@", 1)[0]


def api(path):
    req = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/{path}",
        headers={"Authorization": f"token {token()}", "User-Agent": "ci-watch"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def find_run():
    for wf in api("actions/workflows")["workflows"]:
        if wf["path"].endswith("build.yml") or wf["name"].lower() in ("build", "android ci"):
            runs = api(f"actions/workflows/{wf['id']}/runs?per_page=10")["workflow_runs"]
            for run in runs:
                if run["head_sha"].startswith(SHA):
                    return run
    # fallback: search all recent runs
    for run in api("actions/runs?per_page=25")["workflow_runs"]:
        if run["head_sha"].startswith(SHA):
            return run
    return None


def main():
    run = None
    for _ in range(30):
        run = find_run()
        if run:
            break
        print("waiting for the run to appear…")
        time.sleep(15)
    if not run:
        print("NO RUN FOUND for", SHA)
        sys.exit(1)
    print(f"run {run['id']} ({run['name']}) status={run['status']}")
    # v1.23.33 (audit L-83): the poll was UNBOUNDED — a wedged run kept this
    # watcher alive forever. 4 h is generous (the longest green build on
    # record is well under 30 min); past it the watcher exits red.
    deadline = time.time() + 4 * 3600
    while time.time() < deadline:
        time.sleep(30)
        r = api(f"actions/runs/{run['id']}")
        if r["status"] == "completed":
            print(f"COMPLETED: {r['conclusion']}")
            sys.exit(0 if r["conclusion"] == "success" else 2)
        print(f"  …{r['status']} ({r['run_started_at']})")
    print("TIMEOUT after 4h — run never completed")
    sys.exit(3)


if __name__ == "__main__":
    main()
