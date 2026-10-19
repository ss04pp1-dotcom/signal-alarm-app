#!/usr/bin/env python3
"""v1.5.3 pre-flight scanner: brace balance + fix-verification for the
files touched in the audit-fix round."""
import re, sys

BASE = "/home/z/my-project/signal-alarm-app"
checks = []

def check(name, ok, detail=""):
    checks.append((name, ok, detail))

def balance(path):
    src = open(path, encoding="utf-8").read()
    src2 = re.sub(r'"(?:\\.|[^"\\])*"', '""', src)
    src2 = re.sub(r"'(?:\\.|[^'\\])*'", "''", src2)
    src2 = re.sub(r"//[^\n]*", "", src2)
    src2 = re.sub(r"/\*.*?\*/", "", src2, flags=re.S)
    bal = {"{": 0, "(": 0, "[": 0}
    close = {"}": "{", ")": "(", "]": "["}
    for ch in src2:
        if ch in bal: bal[ch] += 1
        elif ch in close: bal[close[ch]] -= 1
    return bal

vm = f"{BASE}/app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt"
co = f"{BASE}/app/src/main/java/com/signal/receiver/util/Constants.kt"
fn = f"{BASE}/functions/src/index.js"
vc = f"{BASE}/vercel-backend/api/send.js"

for label, path in [("SenderViewModel", vm), ("Constants", co), ("functions/index.js", fn), ("vercel/send.js", vc)]:
    b = balance(path)
    check(f"brace balance {label}", all(v == 0 for v in b.values()), str(b))

src = open(vm, encoding="utf-8").read()
check("no leftover this.cancel()", "this.cancel()" not in src)
gates = src.count("val gate = Job()")
check("3 gate declarations", gates == 3, f"found {gates}")
launches = len(re.findall(r"viewModelScope\.launch\(gate\)", src))
check("6 gate-attached launches", launches == 6, f"found {launches}")
cancels = len(re.findall(r"gate\.cancel\(\)", src))
check("6 gate.cancel() calls", cancels == 6, f"found {cancels}")
check("Job import present", "import kotlinx.coroutines.Job" in src)

src = open(co, encoding="utf-8").read()
check("APP_VERSION uses BuildConfig.VERSION_NAME",
      "val APP_VERSION = BuildConfig.VERSION_NAME" in src and "const val APP_VERSION" not in src)

fnsrc = open(fn, encoding="utf-8").read()
vcsrc = open(vc, encoding="utf-8").read()
check("function TTL fixed (86400s)", "ttl: 24 * 60 * 60," in fnsrc)
check("vercel TTL fixed (86400s)", "ttl: 24 * 60 * 60 }" in vcsrc)

gradle = open(f"{BASE}/app/build.gradle.kts", encoding="utf-8").read()
check("versionCode = 11", "versionCode = 11" in gradle)
check("versionName = 1.5.3", 'versionName = "1.5.3"' in gradle)

fails = [c for c in checks if not c[1]]
for name, ok, detail in checks:
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  [{detail}]" if detail and not ok else ""))
print(f"\n{len(checks)-len(fails)}/{len(checks)} checks passed")
sys.exit(1 if fails else 0)
