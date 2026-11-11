#!/usr/bin/env python3
"""Watch CI for the v1.23.47 CI-fix push (77cd487) until completion.

Used for the green run; kept as the template for the next bump.

Reads the token from the git remote URL (never prints it).
"""
import json
import re
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "77cd487fb58a41d023f0608d627fe25ed1e7d4cc"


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
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return json.load(r), r.status
    except urllib.error.HTTPError as e:
        return {"_err": e.code}, e.code


def main():
    token = get_token()
    deadline = time.time() + 9 * 60
    seen = {}
    while time.time() < deadline:
        runs, code = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=10", token)
        wf = runs.get("workflow_runs", [])
        for r in wf:
            key = (r["name"], r["id"])
            state = f"{r['status']}/{r['conclusion']}"
            if seen.get(key) != state:
                seen[key] = state
                print(f"{time.strftime('%H:%M:%S')}  {r['name']}  ->  {state}", flush=True)
        if wf and all(r["status"] == "completed" for r in wf):
            print("\n=== ALL RUNS COMPLETED ===")
            for r in wf:
                print(f"{r['name']}: {r['conclusion']}  ({r['html_url']})")
            bad = [r for r in wf if r["conclusion"] not in ("success", "skipped")]
            sys.exit(1 if bad else 0)
        if not wf:
            print(f"{time.strftime('%H:%M:%S')}  no runs visible yet for {SHA}...", flush=True)
        time.sleep(30)
    print("TIMEOUT waiting for CI (still running — re-invoke this script)")
    sys.exit(2)


if __name__ == "__main__":
    main()
