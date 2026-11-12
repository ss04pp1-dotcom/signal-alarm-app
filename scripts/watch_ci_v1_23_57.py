#!/usr/bin/env python3
"""CI watch for the v1.23.57 push (commit 6d88a56).

Polls the GitHub Actions run for THIS head SHA every 60 s until it
completes, then prints the per-step verdicts. Uses the token embedded
in the git remote (never printed).
"""
import json
import re
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = subprocess.run(
    ["git", "-C", "/home/z/my-project/signal-alarm-app", "rev-parse", "HEAD"],
    capture_output=True, text=True,
).stdout.strip()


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
    print(f"watching runs for {SHA[:7]} (v1.23.57)...")
    run = None
    for _ in range(20):
        runs = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=5", token)
        for r in runs.get("workflow_runs", []):
            if r["name"] == "Android CI" or r["path"].endswith("android.yml"):
                run = r
                break
        if run:
            break
        print("  no run visible yet...")
        time.sleep(30)
    if not run:
        print("ERROR: no Android CI run appeared for this SHA")
        return 1
    rid = run["id"]
    print(f"run {rid} ({run['name']}) -> {run['status']}")
    while True:
        r = api(f"/repos/{REPO}/actions/runs/{rid}", token)
        if r["status"] == "completed":
            print(f"FINAL: {r['conclusion'].upper()}")
            jobs = api(f"/repos/{REPO}/actions/runs/{rid}/jobs?per_page=20", token)
            for j in jobs.get("jobs", []):
                print(f"  job {j['name']}: {j['conclusion']}")
                for s in j.get("steps", []):
                    print(f"    {s['name']}: {s['conclusion']}")
            return 0 if r["conclusion"] == "success" else 2
        time.sleep(60)
        print(f"  still {r['status']}...")


if __name__ == "__main__":
    sys.exit(main())
