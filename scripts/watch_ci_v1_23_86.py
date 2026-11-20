#!/usr/bin/env python3
"""v1.23.86 CI watcher — polls the two workflows for commit ffb05ec."""
import json
import subprocess
import sys
import time
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "ffb05eccff8916e2acec20da9100ed660c5c7f15"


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
        except Exception as e:
            print(f"poll error: {e}", flush=True)
            time.sleep(20)
            continue
        for run in runs.get("workflow_runs", []):
            key = run["id"]
            if key not in seen or seen[key][0] != run["status"] or seen[key][1] != run["conclusion"]:
                seen[key] = (run["status"], run["conclusion"])
                print(
                    f"[{time.strftime('%H:%M:%S')}] {run['name']}: "
                    f"{run['status']} / {run['conclusion']} "
                    f"(attempt {run['run_attempt']})",
                    flush=True,
                )
        live = [v for v in seen.values() if v[0] != "completed"]
        if len(seen) >= 2 and not live:
            conclusions = {k: v[1] for k, v in seen.items()}
            ok = all(c == "success" for c in conclusions.values())
            print("FINAL:", "ALL SUCCESS" if ok else f"FAILURES: {conclusions}", flush=True)
            sys.exit(0 if ok else 1)
        time.sleep(30)
    print("TIMEOUT waiting for CI", flush=True)
    sys.exit(2)


if __name__ == "__main__":
    main()
