#!/usr/bin/env python3
"""v1.23.65 CI watch — polls the GitHub Actions run for THIS head SHA
every 60 s until it completes, then prints the per-step verdicts.
Uses the token embedded in the origin remote URL (same as the previous
watch scripts)."""
import json
import subprocess
import sys
import time
import urllib.request

ROOT = "/home/z/my-project/signal-alarm-app"


def get_token():
    url = subprocess.run(
        ["git", "config", "--get", "remote.origin.url"],
        cwd=ROOT, capture_output=True, text=True,
    ).stdout.strip()
    if "@" in url and "://" in url:
        return url.split("://")[1].split("@")[0].split(":")[-1]
    return None


def api(path, token):
    req = urllib.request.Request(f"https://api.github.com{path}")
    if token:
        req.add_header("Authorization", f"Bearer {token}")
    req.add_header("Accept", "application/vnd.github+json")
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode())


def main():
    sha = subprocess.run(
        ["git", "rev-parse", "HEAD"], cwd=ROOT,
        capture_output=True, text=True,
    ).stdout.strip()
    token = get_token()
    repo = "ss04pp1-dotcom/signal-alarm-app"
    print(f"head SHA: {sha}")
    deadline = time.time() + 60 * 60
    while time.time() < deadline:
        try:
            runs = api(f"/repos/{repo}/actions/runs?head_sha={sha}", token)
            entries = runs.get("workflow_runs", [])
            if not entries:
                print("no run yet, waiting...")
                time.sleep(60)
                continue
            run = entries[0]
            status = run["status"]
            concl = run.get("conclusion")
            print(f"run {run['id']} [{run['name']}]: {status} / {concl}")
            if status == "completed":
                jobs = api(
                    f"/repos/{repo}/actions/runs/{run['id']}/jobs", token
                )
                for job in jobs.get("jobs", []):
                    print(f"  job {job['name']}: {job['status']}/{job.get('conclusion')}")
                    for step in job.get("steps", []):
                        mark = {
                            "success": "+", "failure": "x",
                            "skipped": "-",
                        }.get(step.get("conclusion"), "?")
                        print(f"    [{mark}] {step['name']} ({step.get('conclusion')})")
                print(f"RUN URL: {run['html_url']}")
                sys.exit(0 if concl == "success" else 1)
        except Exception as e:  # noqa: BLE001
            print(f"poll error: {e}")
        time.sleep(60)
    print("watch deadline exceeded")
    sys.exit(2)


if __name__ == "__main__":
    main()
