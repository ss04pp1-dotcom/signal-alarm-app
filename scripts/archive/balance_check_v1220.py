#!/usr/bin/env python3
"""v1.22.0 pre-push brace/paren balance checker.

No local Android SDK exists in this environment, so this is the first gate
before pushing to CI: a string/comment-aware bracket balance scan over every
file the release touched. (Shell-heredoc python mangled an earlier attempt;
this file version is the trustworthy one.)
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

FILES = [
    "app/src/main/java/com/signal/receiver/realtime/ControlProtocol.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/camera/DimWakeActivity.kt",
    "app/src/main/java/com/signal/receiver/handler/SignalHandler.kt",
    "app/src/main/java/com/signal/receiver/model/SignalType.kt",
    "app/src/main/java/com/signal/receiver/ui/control/ScreenControlScreen.kt",
    "app/src/main/java/com/signal/receiver/ui/control/ScreenControlViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt",
    "app/src/test/java/com/signal/receiver/realtime/ControlProtocolTest.kt",
]


def strip_kotlin(src: str) -> str:
    """Remove comments, regular strings, char literals and raw strings."""
    out = []
    i, n = 0, len(src)
    while i < n:
        three = src[i : i + 3]
        if three == '"""':  # raw string (no escapes except $ interpolation, keep simple)
            j = i + 3
            while j < n and src[j : j + 3] != '"""':
                j += 1
            out.append('""')
            i = j + 3
            continue
        c = src[i]
        if c == "/" and i + 1 < n and src[i + 1] == "/":
            j = src.find("\n", i)
            i = n if j < 0 else j
            continue
        if c == "/" and i + 1 < n and src[i + 1] == "*":
            j = src.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        if c == '"':
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == '"':
                    break
                j += 1
            out.append('""')
            i = j + 1
            continue
        if c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == "'":
                    break
                j += 1
            out.append("''")
            i = j + 1
            continue
        out.append(c)
        i += 1
    return "".join(out)


def main() -> int:
    bad = False
    for rel in FILES:
        path = ROOT / rel
        if not path.exists():
            print(f"MISSING {rel}")
            bad = True
            continue
        stripped = strip_kotlin(path.read_text(encoding="utf-8"))
        for a, b in [("{", "}"), ("(", ")"), ("[", "]")]:
            ca, cb = stripped.count(a), stripped.count(b)
            if ca != cb:
                print(f"BALANCE FAIL {rel}: {a}={ca} {b}={cb}")
                bad = True
    if bad:
        print("RESULT: FAIL")
        return 1
    print("RESULT: ALL BALANCED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
