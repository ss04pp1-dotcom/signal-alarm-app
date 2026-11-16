#!/usr/bin/env python3
"""Fetch the failed job + its log for run 43786266755 (v1.23.61 build r1).
Log download: 302 -> follow WITHOUT the Authorization header (401 trap)."""
import json
import re
import subprocess
import urllib.request

RUN = "43786266755"
ROOT = "/home/z/my-project/signal-alarm-app"


def get_token():
    url = subprocess.check_output(
        ["git", "remote", "get-url", "origin"], cwd=ROOT, text=True
    ).strip()
    m = re.match(r"https://([^@]+)@github\.com/", url)
    return m.group(1) if m else None


def api(path):
    token = get_token()
    req = urllib.request.Request(
        "https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app" + path,
        headers={"Authorization": f"Bearer {token}",
                 "Accept": "application/vnd.github+json",
                 "User-Agent": "ci-check"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.load(r)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


jobs = api(f"/actions/runs/{RUN}/jobs")["jobs"]
failed = None
for j in jobs:
    print(f"{j['conclusion'] or j['status']:>10}  {j['name']}", flush=True)
    if j["conclusion"] == "failure" and failed is None:
        failed = j

if failed is None:
    raise SystemExit("no failed job?")

print("\nFAILED JOB: " + failed["name"])
print("failed steps: " + ", ".join(
    s["name"] for s in failed["steps"] if s["conclusion"] == "failure"))

token = get_token()
req = urllib.request.Request(
    f"https://api.github.com/repos/ss04pp1-dotcom/signal-alarm-app/actions/jobs/{failed['id']}/logs",
    headers={"Authorization": f"Bearer {token}", "User-Agent": "ci-check"},
)
opener = urllib.request.build_opener(NoRedirect)
try:
    opener.open(req, timeout=30)
    raise SystemExit("expected a 302, got a direct response")
except urllib.error.HTTPError as e:
    if e.code != 302:
        raise
    location = e.headers["Location"]

# Strip the Authorization header on the redirect target.
req2 = urllib.request.Request(location, headers={"User-Agent": "ci-check"})
with urllib.request.urlopen(req2, timeout=60) as r:
    log = r.read().decode("utf-8", "replace")

with open("/home/z/my-project/tool-results/v1_23_61_build_r1_failed_job.txt", "w") as f:
    f.write(log)
print(f"\nlog saved: {len(log)} chars -> tool-results/v1_23_61_build_r1_failed_job.txt")
