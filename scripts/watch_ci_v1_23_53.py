#!/usr/bin/env python3
"""Watch CI for the v1.23.53 push (50adc12) until completion.

Reads the token from the git remote URL (never prints it).
"""
import json
import re
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "50adc1254279a1e0fb8f29248e97a1eba49e7c6b"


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
    deadline = time.time() + 50 * 60
    seen = {}
    final = {}
    while time.time() < deadline:
        runs, code = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=20", token)
        for r in runs.get("workflow_runs", []):
            key = (r["name"], r["id"])
            state = f"{r['status']}/{r['conclusion']}"
            if seen.get(key) != state:
                seen[key] = state
                print(f"[{time.strftime('%H:%M:%S')}] {r['name']} #{r['run_number']}: {state}", flush=True)
            if r["status"] == "completed":
                final[key] = r["conclusion"]
        if len(final) >= 2:  # build + deploy-backends(rules-tests)
            ok = all(v == "success" for v in final.values())
            print(f"\nALL DONE: {len(final)} workflow(s), "
                  f"{'GREEN' if ok else 'RED: ' + str(final)}", flush=True)
            # job-level detail on failure
            if not ok:
                for (name, rid), concl in final.items():
                    if concl != "success":
                        jobs, _ = api(f"/repos/{REPO}/actions/runs/{rid}/jobs?per_page=50", token)
                        for j in jobs.get("jobs", []):
                            if j["conclusion"] != "success":
                                print(f"  FAILED JOB in {name}: {j['name']} -> {j['conclusion']}")
            return 0 if ok else 1
        time.sleep(30)
    print("TIMEOUT waiting for CI", flush=True)
    return 2


if __name__ == "__main__":
    sys.exit(main())
