#!/usr/bin/env python3
"""v1.22.22 pre-push checks: PURE FULLSCREEN — the field report circled the
BIG VIEW's bottom diagnostics strip (the 55%-black shadow block carrying
'Live Video:', 'Connection:', the two net lines, 'Camera mode:', 'Camera
really sends:' and 'TAP ANYWHERE TO EXIT FULLSCREEN') and asked for it to
be gone so the fullscreen video is clean. (A) the strip is REMOVED from
BIG VIEW — no BottomCenter column, no black-shadow background, no exit
hint text (tap-anywhere still exits); (B) the BIG VIEW itself survives
(overlay gate, renderer, auto-close, tap-exit) and the top-corner badges
are untouched — crop verdict / whose-net / DIRECT-P2P-vs-TURN-RELAY in
BOTH views; (C) the small card keeps every diagnostics line UNDER the
video (the numbers stay available, just not on the fullscreen picture);
(D) version bump.
"""
import sys

FILES = {
    "screen": "app/src/main/java/com/signal/receiver/ui/sender/SenderScreen.kt",
    "gradle": "app/build.gradle.kts",
}

def balanced(path):
    src = open(path, encoding="utf-8").read()
    out, i, n = [], 0, len(src)
    in_line = in_block = in_str = False
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        if in_line:
            if c == "\n":
                in_line = False
                out.append(c)
        elif in_block:
            if c == "*" and nxt == "/":
                in_block = False
                i += 1
        elif in_str:
            if c == "\\":
                i += 1
            elif c == '"':
                in_str = False
        else:
            if c == "/" and nxt == "/":
                in_line = True
                i += 1
            elif c == "/" and nxt == "*":
                in_block = True
                i += 1
            elif c == '"':
                in_str = True
            else:
                out.append(c)
        i += 1
    clean = "".join(out)
    problems = []
    if clean.count("{") != clean.count("}"):
        problems.append(f"braces {clean.count('{')} vs {clean.count('}')}")
    if clean.count("(") != clean.count(")"):
        problems.append(f"parens {clean.count('(')} vs {clean.count(')')}")
    return problems, src

def expect(src, needle, count=None, at_least=1, at_most=None):
    got = src.count(needle)
    if count is not None and got != count:
        return [f"expected {needle!r} exactly {count}x, found {got}"]
    if count is None and got < at_least:
        return [f"expected {needle!r} >= {at_least}x, found {got}"]
    if at_most is not None and got > at_most:
        return [f"expected {needle!r} <= {at_most}x, found {got}"]
    return []

def gone(src, needle):
    got = src.count(needle)
    return [] if got == 0 else [f"{needle!r} must be GONE, found {got}x"]

def main():
    errors = []
    srcs = {}
    for key, path in FILES.items():
        probs, src = balanced(path)
        srcs[key] = src
        if probs:
            errors.append(f"{path}: " + "; ".join(probs))

    src_s = srcs["screen"]
    src_g = srcs["gradle"]

    # (A) the bottom strip is GONE from BIG VIEW — the black shadow block,
    # its BottomCenter anchor, and every text that lived on it.
    errors += gone(src_s, "TAP ANYWHERE TO EXIT FULLSCREEN")
    errors += gone(src_s, "Alignment.BottomCenter")
    errors += gone(src_s, "Color.Black.copy(alpha = 0.55f)")
    errors += gone(src_s, "0.55f")
    errors += gone(src_s, "Diagnostics stay readable in fullscreen")
    # the replacement comment documents the change at the strip's old site.
    errors += expect(src_s, "v1.22.22 PURE FULLSCREEN", count=1)

    # (B) the BIG VIEW survives, clean: the overlay gate, the auto-close,
    # the tap-exit gesture, the FIT renderer, and the new explanatory
    # comment must all still be there.
    errors += expect(src_s, "if (bigView) {", count=1)
    errors += expect(src_s, "bigView = false", count=2)   # auto-close + tap exit
    errors += expect(src_s, "bigView = true", count=1)    # the card's tap-in
    errors += expect(src_s, ".clickable { bigView = false }", count=1)
    errors += expect(src_s, "SCALE_ASPECT_FIT", at_least=2)  # card + fullscreen
    # the fullscreen explanatory comment sits INSIDE the bigView block.
    if "v1.22.22 PURE FULLSCREEN" in src_s:
        if not (src_s.index("if (bigView) {") <
                src_s.index("v1.22.22 PURE FULLSCREEN")):
            errors.append("screen: pure-fullscreen comment must sit inside the BIG VIEW block")

    # (C) the top-corner badges survive in BOTH views — the persistent
    # DIRECT-vs-TURN verdict the user asked for stays on the video.
    errors += expect(src_s, '"DIRECT P2P \u2713"', count=2)   # card + BIG VIEW
    errors += expect(src_s, '"\u2601 TURN RELAY"', count=2)   # card + BIG VIEW
    errors += expect(src_s, "FULL AREA \u2713", count=3)      # 2 badges + wording
    errors += expect(src_s, "netBadgeFor(", count=3)          # def + 2 call sites
    errors += expect(src_s, "state.rt.netViaRelay?.let { relay ->", count=3)  # card badge + card line + BIG VIEW badge
    errors += expect(src_s, "Alignment.TopStart", count=2)    # the two badge stacks
    # both badge stacks are still Columns (card indent + BIG VIEW indent).
    errors += expect(src_s, "verticalArrangement =\n                                                Arrangement.spacedBy(4.dp),", count=1)
    errors += expect(src_s, "verticalArrangement =\n                                Arrangement.spacedBy(4.dp),", count=1)

    # (D) the small card keeps every diagnostics line UNDER the video —
    # each former BIG VIEW duplicate is gone, the card copy remains.
    errors += expect(src_s, "netViaLine(", count=2)           # def + card call
    errors += expect(src_s, "netKidLine(", count=2)
    errors += expect(src_s, "netOwnLine(", count=2)
    errors += expect(src_s, "netViaLine(relay)", count=1)     # card call only
    errors += expect(src_s, "Camera mode: ", count=1)
    errors += expect(src_s, "Camera really sends: ", count=1)
    errors += expect(src_s, "videoInfo", count=2)             # card isNotBlank + usage
    errors += expect(src_s, "cameraInfo", count=2)
    errors += expect(src_s, "cameraActual", count=2)
    errors += expect(src_s, "Tap the video for FULLSCREEN", count=1)

    # (E) version bump.
    errors += expect(src_g, "versionCode = 101", count=1)
    errors += expect(src_g, 'versionName = "1.22.22"', count=1)

    if errors:
        print("FAILED:")
        for e in errors:
            print("  -", e)
        sys.exit(1)
    print("OK: v1.22.22 checks passed (BIG VIEW bottom strip removed, "
          "badges + card diagnostics intact, version bump)")

if __name__ == "__main__":
    main()
