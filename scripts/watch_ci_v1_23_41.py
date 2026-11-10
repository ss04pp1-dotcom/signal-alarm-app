#!/usr/bin/env python3
"""watch_ci_v1_23_41.py — poll the v1.23.41 CI run (commit b751e41c04990c53b9f92f35b19400b5effdd2b6) until
it ends; print the conclusion + job steps (same mechanism as v1.23.40's)."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "b751e41c04990c53b9f92f35b19400b5effdd2b6"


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
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def main():
    run = None
    print(f"looking for the workflow run of {SHA} …")
    for _ in range(24):
        try:
            for r in api("actions/runs?per_page=25")["workflow_runs"]:
                if r["head_sha"].startswith(SHA):
                    run = r
                    break
        except Exception as e:
            print("  poll error:", e)
        if run:
            break
        time.sleep(10)
    if not run:
        print("NO RUN FOUND for the commit yet")
        sys.exit(2)
    run_id = run["id"]
    print(f"  run {run_id}: {run['status']}")

    while True:
        r = api(f"actions/runs/{run_id}")
        status = r.get("status", "unknown")
        conclusion = r.get("conclusion")
        print(f"  run {run_id}: status={status} conclusion={conclusion}")
        if status == "completed":
            print(f"FINAL: {conclusion}")
            try:
                jobs = api(f"actions/runs/{run_id}/jobs")
                for j in jobs.get("jobs", []):
                    print(f"  job: {j['name']} -> {j['conclusion']}")
                    for s in j.get("steps", []):
                        print(f"    {s['name']}: {s['conclusion']}")
            except Exception as e:
                print("  jobs dump failed:", e)
            sys.exit(0 if conclusion == "success" else 1)
        time.sleep(45)


if __name__ == "__main__":
    main()
