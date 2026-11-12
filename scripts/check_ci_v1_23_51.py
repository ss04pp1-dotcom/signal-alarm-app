#!/usr/bin/env python3
"""Check CI status for HEAD 57433c6 + v1.23.51 release assets."""
import json
import re
import subprocess
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
SHA = "57433c6"  # will resolve full sha below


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
        return {"_err": e.code, "_body": e.read().decode()[:500]}, e.code


def main():
    token = get_token()
    full = subprocess.run(
        ["git", "-C", "/home/z/my-project/signal-alarm-app", "rev-parse", "HEAD"],
        capture_output=True, text=True).stdout.strip()
    print(f"HEAD full sha: {full}")
    runs, code = api(f"/repos/{REPO}/actions/runs?head_sha={full}&per_page=10", token)
    for r in runs.get("workflow_runs", []):
        print(f"run {r['id']} {r['name']}: {r['status']}/{r['conclusion']} sha={r['head_sha'][:10]}")
        jobs, _ = api(f"/repos/{REPO}/actions/runs/{r['id']}/jobs?per_page=50", token)
        for j in jobs.get("jobs", []):
            print(f"  job {j['name']}: {j['status']}/{j['conclusion']}")
    # release check
    rel, code = api(f"/repos/{REPO}/releases/tags/v1.23.51", token)
    if code == 200:
        print(f"\nrelease v1.23.51: {rel['name']} draft={rel['draft']}")
        for a in rel.get("assets", []):
            print(f"  asset {a['name']} {a['size']}B id={a['id']}")
    else:
        print(f"\nrelease v1.23.51: HTTP {code}")


if __name__ == "__main__":
    main()
