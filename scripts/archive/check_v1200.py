#!/usr/bin/env python3
"""v1.20.0 pre-push checks: brace/paren/bracket balance on every changed
Kotlin file + presence of each new symbol, mirroring check_v11915.py."""
import sys

FILES = [
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "app/build.gradle.kts",
]

SYMBOLS = {
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt": [
        "cameraFacingFront",
        "currentCameraName",
        "handleCameraSwapRequest",
        '"camswap"',
        '"camswapped:$side"',
        "startCapture(1600, 1200, 15)",
        "startCapture(1280, 960, 15)",
        "cameraEvents()",
    ],
    "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt": [
        "fun onCameraSide(side: String) {}",
        "fun onCameraSideFailed(reason: String) {}",
        '"camswapped:"',
        '"camswap_failed:"',
        "fun flipCamera(): Boolean",
        '"camswap"',
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt": [
        "val cameraSide: String = \"\"",
        "val flipPending: Boolean = false",
        "fun rtFlipCamera()",
        "override fun onCameraSide(side: String)",
        "override fun onCameraSideFailed(reason: String)",
    ],
    "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt": [
        "viewModel.rtFlipCamera()",
        "FLIP CAMERA",
        "renderer.setMirror(mirror)",
        'state.rt.cameraSide.ifBlank',
    ],
    "app/build.gradle.kts": [
        'versionCode = 63',
        'versionName = "1.20.0"',
    ],
}

# Every real (non-comment, non-string) occurrence of these in
# RealtimeEngine.kt must be exactly once — the doubled-edit guard.
COUNTS = {
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt": {
        "private var cameraFacingFront: Boolean? = null": 1,
        "private var currentCameraName: String? = null": 1,
        "private fun handleCameraSwapRequest()": 1,
        "capturer.startCapture(1600, 1200, 15)": 3,  # back-camera start + swap + revert
    },
}


def strip_comments_and_strings(src: str) -> str:
    out, i, n = [], 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if c == "/" and nxt == "/":
            j = src.find("\n", i)
            i = n if j < 0 else j
        elif c == "/" and nxt == "*":
            j = src.find("*/", i + 2)
            i = n if j < 0 else j + 2
        elif c == '"':
            triple = src.startswith('"""', i)
            if triple:
                j = src.find('"""', i + 3)
                i = n if j < 0 else j + 3
            else:
                j = i + 1
                while j < n:
                    if src[j] == "\\":
                        j += 2
                        continue
                    if src[j] == '"':
                        break
                    j += 1
                i = j + 1
        elif c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == "'":
                    break
                j += 1
            i = j + 1
        else:
            out.append(c)
            i += 1
    return "".join(out)


def main() -> int:
    ok = True
    for path in FILES:
        try:
            src = open(path, encoding="utf-8").read()
        except OSError as e:
            print(f"FAIL {path}: {e}")
            ok = False
            continue
        code = strip_comments_and_strings(src)
        for op, cl, name in ("{}", "}", "brace"), ("()", ")", "paren"), ("[]", "]", "bracket"):
            if code.count(op[0]) != code.count(cl):
                print(f"FAIL {path}: unbalanced {name} "
                      f"{code.count(op[0])} vs {code.count(cl)}")
                ok = False
        for sym in SYMBOLS.get(path, []):
            if sym not in src:
                print(f"FAIL {path}: missing symbol {sym!r}")
                ok = False
        for sym, want in COUNTS.get(path, {}).items():
            got = code.count(sym)
            if got != want:
                print(f"FAIL {path}: {sym!r} count {got} != {want}")
                ok = False
        print(f"OK   {path}")
    print("ALL PASS" if ok else "CHECK FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
