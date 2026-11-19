#!/usr/bin/env python3
"""v1.23.74 CI watcher round 2 — full-SHA poll for 633d1d3.
Token comes from env (GH_PAT) — never persisted in the tree."""
import json
import os
import subprocess
import sys
import time

PAT = os.environ.get("GH_PAT", "")
assert PAT, "set GH_PAT"
REPO = "ss04pp1-dotcom/signal-alarm-app"
HEAD = "633d1d3"

def api(path):
    out = subprocess.run(
        ["curl", "-s", "-H", f"Authorization: Bearer {PAT}",
         f"https://api.github.com/repos/{REPO}/{path}"],
        capture_output=True, text=True, timeout=30)
    return json.loads(out.stdout)

deadline = time.time() + 9 * 60
while time.time() < deadline:
    rs = api(f"actions/runs?head_sha={HEAD}&per_page=5").get("workflow_runs", [])
    line = " | ".join(f"{r['id']}:{r['status']}:{r.get('conclusion')}" for r in rs) or "none yet"
    print(f"[{time.strftime('%H:%M:%S')}] {line}", flush=True)
    if rs and all(r["status"] == "completed" for r in rs):
        ok = all(r["conclusion"] == "success" for r in rs)
        for r in rs:
            print(f"FINAL {r['id']}: {r['conclusion']} -> {r['html_url']}", flush=True)
        sys.exit(0 if ok else 1)
    time.sleep(45)
print("TIMEOUT", flush=True)
sys.exit(2)
