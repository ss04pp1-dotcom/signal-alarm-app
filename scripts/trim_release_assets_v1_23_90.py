#!/usr/bin/env python3
"""v1.23.90 billing-unblock step 2: trim release APK assets — keep the
newest 3 releases, delete every APK asset from the rest (~6.5 GB of dead
weight; the app has no in-app GitHub updater, old APKs are never fetched)."""
import json
import subprocess
import urllib.request

REPO = "ss04pp1-dotcom/signal-alarm-app"
KEEP = 3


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
    # newest-first by published_at (None sorts last defensively)
    rels = api(f"/repos/{REPO}/releases?per_page=100")
    rels.sort(key=lambda r: (r.get("published_at") is None,
                             r.get("published_at") or ""), reverse=True)
    keep_ids = {r["id"] for r in rels[:KEEP]}
    keep_tags = [r["tag_name"] for r in rels[:KEEP]]
    print(f"KEEPING (newest {KEEP}): {keep_tags}")

    deleted = 0
    freed = 0
    for rel in rels[KEEP:]:
        assets = rel.get("assets", [])
        if not assets:
            continue
        for a in assets:
            try:
                api(f"/repos/{REPO}/releases/assets/{a['id']}", method="DELETE")
                deleted += 1
                freed += a.get("size", 0)
            except Exception as e:
                print(f"  delete failed {rel['tag_name']}/{a['name']}: {e}")
        print(f"  {rel['tag_name']}: pruned {len(assets)} assets")
    print(f"DELETED {deleted} release assets, freed {freed/1e9:.2f} GB")

    # confirm
    rels2 = api(f"/repos/{REPO}/releases?per_page=100")
    total = sum(a.get("size", 0) for r in rels2 for a in r.get("assets", []))
    print(f"REMAINING release asset storage: {total/1e6:.0f} MB")


if __name__ == "__main__":
    main()
