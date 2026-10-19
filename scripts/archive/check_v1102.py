#!/usr/bin/env python3
"""v1.10.2 verification: brace/paren balance + symbol checks on changed files,
JS syntax check on both backends."""
import subprocess
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/firebase/FcmTokenRegistrar.kt",
]

SYMBOLS = {
    "app/src/main/java/com/signal/receiver/firebase/FcmTokenRegistrar.kt": [
        'val needsRealToken = force || token.isBlank() || token.startsWith("direct_")',
        "val tokenChanged = token != settings.fcmToken",
        "if (!settings.fcmRegistered || force || tokenChanged)",
        "socket.connect(InetSocketAddress(\"mtalk.google.com\", 5228), 2_500)",
        "fcmRegistrationAttempted = true",
        "token = \"direct_${deviceId}\"",
    ],
    "functions/src/index.js": [
        "leaving for catch-up",
        "Push-CHANNEL failure",
    ],
    "vercel-backend/api/send.js": [
        "leaving signal for catch-up",
        "deferred: true",
    ],
}

# brace balance for Kotlin
def balance(path):
    s = open(path, encoding="utf-8").read()
    depth_curly = depth_paren = 0
    i, n = 0, len(s)
    in_line_comment = in_block_comment = in_string = in_char = False
    string_delim = ""
    while i < n:
        c = s[i]
        nxt = s[i + 1] if i + 1 < n else ""
        if in_line_comment:
            if c == "\n":
                in_line_comment = False
        elif in_block_comment:
            if c == "*" and nxt == "/":
                in_block_comment = False
                i += 1
        elif in_string:
            if c == "\\":
                i += 1
            elif c == string_delim:
                in_string = False
        elif in_char:
            if c == "\\":
                i += 1
            elif c == "'":
                in_char = False
        else:
            if c == "/" and nxt == "/":
                in_line_comment = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block_comment = True
                i += 1
            elif c == '"':
                in_string = True
                string_delim = '"'
            elif c == "'":
                in_char = True
            elif c == "{":
                depth_curly += 1
            elif c == "}":
                depth_curly -= 1
                if depth_curly < 0:
                    return False, f"unbalanced }} at offset {i}"
            elif c == "(":
                depth_paren += 1
            elif c == ")":
                depth_paren -= 1
                if depth_paren < 0:
                    return False, f"unbalanced ) at offset {i}"
        i += 1
    return depth_curly == 0 and depth_paren == 0, f"curly={depth_curly} paren={depth_paren}"

fails = 0
for f in FILES:
    ok, msg = balance(f)
    print(("PASS" if ok else "FAIL"), f"balance {f}: {msg}")
    fails += 0 if ok else 1

for f, syms in SYMBOLS.items():
    content = open(f, encoding="utf-8").read()
    for sym in syms:
        ok = sym in content
        print(("PASS" if ok else "FAIL"), f"symbol in {f}: {sym[:60]}")
        fails += 0 if ok else 1

# JS syntax checks
for f in ["functions/src/index.js", "vercel-backend/api/send.js"]:
    r = subprocess.run(["node", "--check", f], capture_output=True, text=True)
    ok = r.returncode == 0
    print(("PASS" if ok else "FAIL"), f"node --check {f}")
    if not ok:
        print(r.stderr[:500])
    fails += 0 if ok else 1

# gradle version check
g = open("app/build.gradle.kts").read()
ok = 'versionCode = 24' in g and 'versionName = "1.10.2"' in g
print(("PASS" if ok else "FAIL"), "gradle version 24 / 1.10.2")
fails += 0 if ok else 1

print(f"\n{'ALL PASS' if fails == 0 else str(fails) + ' FAILURES'}")
sys.exit(1 if fails else 0)
