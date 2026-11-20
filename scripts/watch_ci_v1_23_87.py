#!/usr/bin/env python3
"""v1.23.87 CI watcher — polls the two workflows for commit f735e9c."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "f735e9ca833334cdd65d3c315acbe8f51a00dd54"


def token():
    url = subprocess.run(
        ["git", "remote", "get-url", "origin"],
        capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app-check"
    ).stdout.strip()
    # https://<token>@github.com/...
    if url.startswith("https://") and "@" in url:
        return url.split("//")[1].split("@")[0]
    return None


def api(path):
    t = token()
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        headers={"Accept": "application/vnd.github+json",
                 **({"Authorization": f"Bearer {t}"} if t else {})},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


def main():
    deadline = time.time() + 40 * 60
    seen = {}
    while time.time() < deadline:
        try:
            runs = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=20")
            done = 0
            for run in runs.get("workflow_runs", []):
                name = run["name"]
                status = run["status"]
                concl = run["conclusion"]
                key = (name, run["id"])
                if key not in seen or seen[key] != (status, concl):
                    seen[key] = (status, concl)
                    print(f"[{time.strftime('%H:%M:%S')}] {name}: {status} {concl or ''}",
                          flush=True)
                if status == "completed":
                    done += 1
                    if concl != "success":
                        # Print the failed job steps for a quick diagnosis.
                        jobs = api(f"/repos/{REPO}/actions/runs/{run['id']}/jobs")
                        for job in jobs.get("jobs", []):
                            if job["conclusion"] not in ("success", "skipped", None):
                                print(f"  FAILED JOB: {job['name']}", flush=True)
                                for step in job.get("steps", []):
                                    if step["conclusion"] not in ("success", "skipped", None):
                                        print(f"    step: {step['name']} -> {step['conclusion']}",
                                              flush=True)
            if done >= 2:
                print("BOTH WORKFLOWS COMPLETE", flush=True)
                # Was the release published with both APKs?
                try:
                    rel = api(f"/repos/{REPO}/releases/tags/v1.23.87")
                    assets = [a["name"] for a in rel.get("assets", [])]
                    print(f"RELEASE v1.23.87 assets: {assets}", flush=True)
                except Exception as e:
                    print(f"release check skipped: {e}", flush=True)
                return 0
        except Exception as e:
            print(f"[{time.strftime('%H:%M:%S')}] poll error: {e}", flush=True)
        time.sleep(45)
    print("TIMEOUT waiting for CI", flush=True)
    return 1


if __name__ == "__main__":
    sys.exit(main())
