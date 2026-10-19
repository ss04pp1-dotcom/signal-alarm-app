#!/usr/bin/env python3
"""Print a compact summary of the issues in a lint XML report (CI helper)."""
import re
import sys

path = sys.argv[1]
xml = open(path, encoding="utf8", errors="replace").read()
pat = re.compile(
    r'<issue\s[^>]*?id="([^"]+)"[^>]*?severity="([^"]+)"[^>]*?message="([^"]*)"'
    r'[^>]*?(?:errorLine1="([^"]*)")?',
    re.S,
)
shown = 0
for m in pat.finditer(xml):
    line = (m.group(4) or "").strip()[:120]
    print(f"{m.group(2):8} {m.group(1):28} | {m.group(3)[:150]} | {line}")
    shown += 1
if not shown:
    print("(no <issue> entries parsed — dumping first 3000 chars)")
    print(xml[:3000])
