#!/usr/bin/env python3
"""CI watch for the v1.23.64 push (blackout reverted + control
normal-by-default + the captures-faster fix).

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
    print(f"watching runs for {SHA[:10]} …")
    deadline = time.time() + 55 * 60
    while time.time() < deadline:
        try:
            runs = api(f"/repos/{REPO}/actions/runs?head_sha={SHA}&per_page=10", token)
        except Exception as e:
            print(f"poll failed: {e}")
            time.sleep(60)
            continue
        interesting = [r for r in runs.get("workflow_runs", [])
                       if r["name"] in ("build", "deploy-backends")]
        if not interesting:
            print("no runs yet…")
            time.sleep(60)
            continue
        all_done = True
        for r in sorted(interesting, key=lambda x: x["created_at"]):
            status, concl = r["status"], r["conclusion"]
            print(f"  {r['name']}: {status} / {concl}")
            if status != "completed":
                all_done = False
        if all_done:
            print("\n=== FINAL VERDICTS ===")
            bad = 0
            for r in sorted(interesting, key=lambda x: x["created_at"]):
                mark = "GREEN" if r["conclusion"] == "success" else f"RED ({r['conclusion']})"
                print(f"  {r['name']}: {mark}  ({r['html_url']})")
                if r["conclusion"] != "success":
                    bad += 1
            sys.exit(1 if bad else 0)
        time.sleep(60)
    print("watch timed out")
    sys.exit(2)


if __name__ == "__main__":
    main()
