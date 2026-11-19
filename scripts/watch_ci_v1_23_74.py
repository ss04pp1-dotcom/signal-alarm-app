#!/usr/bin/env python3
"""v1.23.74 CI watcher — polls the run for head 9241b67 until done.
Token comes from env (GH_PAT) — never persisted in the tree."""
import json
import os
import subprocess
import sys
import time

PAT = os.environ.get("GH_PAT", "")
assert PAT, "set GH_PAT"
REPO = "ss04pp1-dotcom/signal-alarm-app"
HEAD = "9241b67"

def runs():
    out = subprocess.run(
        ["curl", "-s", "-H", f"Authorization: Bearer {PAT}",
         f"https://api.github.com/repos/{REPO}/actions/runs?head_sha={HEAD}&per_page=5"],
        capture_output=True, text=True, timeout=30)
    return json.loads(out.stdout).get("workflow_runs", [])

deadline = time.time() + 18 * 60
seen = set()
while time.time() < deadline:
    rs = runs()
    if not rs:
        print("no runs yet...", flush=True)
    for r in rs:
        key = r["id"]
        if key in seen:
            continue
        seen.add(key)
        print(f"run {r['id']} [{r['name']}] {r['status']} {r.get('conclusion')}", flush=True)
    if rs and all(r["status"] == "completed" for r in rs):
        for r in rs:
            print(f"FINAL run {r['id']}: {r['conclusion']} -> {r['html_url']}", flush=True)
        sys.exit(0 if all(r["conclusion"] == "success" for r in rs) else 1)
    time.sleep(30)
print("TIMEOUT waiting for CI", flush=True)
sys.exit(2)
