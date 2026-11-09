#!/usr/bin/env python3
"""Print a compact summary of the issues in a lint XML report (CI helper)."""
import re
import sys

path = sys.argv[1]
xml = open(path, encoding="utf8", errors="replace").read()
# v1.23.33 (audit L-85): attribute-ORDER-INDEPENDENT parse — the old single
# regex required id -> severity -> message -> errorLine1 in exactly that
# order and silently skipped every <issue> whose attributes were emitted
# differently.
ATTR = re.compile(r'(id|severity|message|errorLine1)="([^"]*)"', re.S)
shown = 0
for tag in re.finditer(r"<issue\s[^>]*>", xml):
    attrs = {k: v for k, v in ATTR.findall(tag.group(0))}
    if not attrs.get("id"):
        continue
    line = (attrs.get("errorLine1") or "").strip()[:120]
    print(f"{attrs.get('severity','?'):8} {attrs['id']:28} | {(attrs.get('message') or '')[:150]} | {line}")
    shown += 1
if not shown:
    print("(no <issue> entries parsed — dumping first 3000 chars)")
    print(xml[:3000])
