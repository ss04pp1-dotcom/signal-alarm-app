#!/usr/bin/env python3
"""v1.23.90 billing-unblock step 1: measure release assets + delete ALL
old Actions artifacts (4.12 GB vs the 500 MB free storage quota — the
storage overage charge that failed on the card and blocked Actions)."""
import json
import subprocess
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"


def token():
    url = subprocess.run(
        ["git", "remote", "get-url", "origin"],
        capture_output=True, text=True, cwd="/home/z/my-project/signal-alarm-app-check"
    ).stdout.strip()
    return url.split("//")[1].split("@")[0]


def api(path, method="GET"):
    req = urllib.request.Request(
        f"https://api.github.com{path}",
        method=method,
        headers={"Accept": "application/vnd.github+json",
                 "Authorization": "Bearer " + token()},
        data=b"{}" if method != "GET" else None,
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        body = r.read()
        return json.loads(body) if body else {}


def main():
    # 1) release assets total (info only — decide trimming separately)
    rels = api(f"/repos/{REPO}/releases?per_page=100")
    rel_total = 0
    per_rel = []
    for rel in rels:
        sz = sum(a.get("size", 0) for a in rel.get("assets", []))
        rel_total += sz
        per_rel.append((rel["tag_name"], sz))
    print(f"RELEASES: {len(rels)} | total asset size: {rel_total/1e9:.2f} GB")
    for tag, sz in sorted(per_rel):
        print(f"  {tag}: {sz/1e6:.0f} MB")

    # 2) delete ALL active Actions artifacts (redundant copies of the
    #    same APKs that already live on the Releases)
    page = 1
    deleted = 0
    freed = 0
    while True:
        d = api(f"/repos/{REPO}/actions/artifacts?per_page=100&page={page}")
        arts = d.get("artifacts", [])
        if not arts:
            break
        for a in arts:
            if a.get("expired"):
                continue
            try:
                api(f"/repos/{REPO}/actions/artifacts/{a['id']}", method="DELETE")
                deleted += 1
                freed += a.get("size_in_bytes", 0)
            except Exception as e:
                print(f"  delete failed {a['id']} ({a.get('name')}): {e}")
        if len(arts) < 100:
            break
        page += 1
    print(f"DELETED {deleted} artifacts, freed {freed/1e9:.2f} GB")

    # 3) confirm what remains
    d = api(f"/repos/{REPO}/actions/artifacts?per_page=100")
    active = [a for a in d.get("artifacts", []) if not a.get("expired")]
    remain = sum(a.get("size_in_bytes", 0) for a in active)
    print(f"REMAINING active artifacts: {len(active)} files, {remain/1e6:.0f} MB")


if __name__ == "__main__":
    main()
