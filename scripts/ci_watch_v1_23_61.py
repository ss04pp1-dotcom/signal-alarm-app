#!/usr/bin/env python3
"""v1.23.61 CI watch: polls the runs for HEAD (d986d02) until both the
build and the deploy-backends workflows finish. Token from the git remote,
never printed."""
import json, re, subprocess, sys, time, urllib.request

SHA = "6c79eb73701cc5a108fe31f1df6a68f2f003b0ae"

def get_token():
    url = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], cwd="/home/z/my-project/signal-alarm-app", text=True
    ).strip()
    m = re.match(r"https://([^@]+)@github\.com/", url)
    return m.group(1) if m else None

def api(path):
    token = get_token()
    req = urllib.request.Request(
        "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app" + path,
        headers={"Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json",
                 "User-Agent": "ci-check"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)

def runs_for_head():
    d = api(f"/actions/runs?head_sha={SHA}&per_page=20")
    return d.get("workflow_runs", [])

rounds = 0
while True:
    rounds += 1
    try:
        runs = runs_for_head()
    except Exception as e:
        print(f"poll {rounds}: api error {e}")
        time.sleep(30)
        continue
    if not runs:
        print(f"poll {rounds}: no runs seen yet for {SHA[:9]}")
        time.sleep(20)
        continue
    done = all(r["status"] == "completed" for r in runs)
    lines = []
    for r in sorted(runs, key=lambda x: x["run_number"]):
        lines.append(
            f"  #{r['run_number']:<9} {r['name'][:30]:<31} {r['status']:<11} "
            f"{str(r['conclusion']):<10} {r['html_url']}"
        )
    print(f"poll {rounds} ({len(runs)} run(s)):")
    print("\n".join(lines), flush=True)
    if done:
        bad = [r for r in runs if r["conclusion"] != "success"]
        print("\nFINAL: " + ("ALL GREEN" if not bad else f"{len(bad)} FAILED"))
        for r in bad:
            print(f"  FAILED: #{r['run_number']} {r['name']} -> {r['html_url']}")
        sys.exit(0 if not bad else 1)
    time.sleep(45)
