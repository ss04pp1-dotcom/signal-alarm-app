#!/usr/bin/env python3
"""watch_ci_v1_23_45.py — poll the v1.23.45 CI run until it ends; print the
conclusion + job steps (same mechanism as v1.23.44's)."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "fbf239a"  # v1.23.45 — ran GREEN (run 42976738877): tests both flavors, both APKs built + verified + attached to the v1.23.45 release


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
    sha = sys.argv[1] if len(sys.argv) > 1 else SHA
    run = None
    print(f"looking for the workflow run of {sha} ...")
    for _ in range(24):
        try:
            for r in api("actions/runs?per_page=25")["workflow_runs"]:
                if r["head_sha"].startswith(sha):
                    run = r
                    break
        except Exception as e:
            print("  poll error:", e)
        if run:
            break
        time.sleep(15)
    if not run:
        print("no run found for that SHA yet — giving up")
        return 1

    rid = run["id"]
    print(f"run {rid} ({run['name']}) status={run['status']}")
    while True:
        time.sleep(30)
        run = api(f"actions/runs/{rid}")
        print(f"  status={run['status']} conclusion={run.get('conclusion')}")
        if run["status"] == "completed":
            break

    print(f"FINAL: {run.get('conclusion')}")
    for j in api(f"actions/runs/{rid}/jobs")["jobs"]:
        print(f" job: {j['name']} -> {j.get('conclusion')}")
        for s in j.get("steps", []):
            print(f"   step: {s['name']} -> {s.get('conclusion')}")
    return 0 if run.get("conclusion") == "success" else 2


if __name__ == "__main__":
    sys.exit(main())
