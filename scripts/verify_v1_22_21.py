#!/usr/bin/env python3
"""v1.22.21 pre-push checks: PATH VERDICT (DIRECT vs TURN RELAY) + the
sharper, quota-aware encoder ladder — (A) the kid's relay-aware ladder
(250 kbps floor, 5 Mbps direct ceiling, 2 Mbps while a TURN allocation
carries the bytes) inside applyPreferFramerate, driven by relayingNow;
(B) kid-side via detection in collectNetStats (candidate types of the
selected pair) shipped as netinfo "|via=relay|direct" and re-applying
the ladder only on a CHANGE; (C) owner-side independent via detection in
inboundNetNow (InboundNetSnapshot.viaRelay) + "|via=" appended to the
onLocalNet detail; (D) UI: RtUiState.netViaRelay tri-state, VM
viaFromDetail feeding both overrides, the persistent badge (small card
+ BIG VIEW) and the connection line in both places; (E) version bump.
"""
import sys

FILES = {
    "engine": "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "client": "app/src/main/java/com/signal/receiver/realtime/RealtimeClient.kt",
    "models": "app/src/main/java/com/signal/receiver/ui/sender/SenderUiModels.kt",
    "vm": "app/src/main/java/com/signal/receiver/ui/sender/SenderViewModel.kt",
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

def expect(src, needle, count=None, at_least=1):
    got = src.count(needle)
    if count is not None and got != count:
        return [f"expected {needle!r} exactly {count}x, found {got}"]
    if count is None and got < at_least:
        return [f"expected {needle!r} >= {at_least}x, found {got}"]
    return []

def main():
    errors = []
    srcs = {}
    for key, path in FILES.items():
        probs, src = balanced(path)
        srcs[key] = src
        if probs:
            errors.append(f"{path}: " + "; ".join(probs))

    src_e = srcs["engine"]
    src_c = srcs["client"]
    src_m = srcs["models"]
    src_v = srcs["vm"]
    src_s = srcs["screen"]
    src_g = srcs["gradle"]

    # (A) relay-aware ladder: floor raised, path-aware ceiling, inside
    # applyPreferFramerate (still re-applied on CONNECTED), driven by
    # the @Volatile relayingNow verdict written by the stats round.
    errors += expect(src_e, "enc.minBitrateBps = 250_000", count=1)
    errors += expect(src_e, "if (relayingNow == true) 2_000_000 else 5_000_000", count=1)
    errors += expect(src_e, "@Volatile private var relayingNow: Boolean? = null", count=1)
    for stale in ("enc.minBitrateBps = 150_000", "enc.maxBitrateBps = 3_000_000"):
        if stale in src_e:
            errors.append(f"engine: stale v1.22.20 ladder member survived: {stale!r}")
    if "if (relayingNow == true) 2_000_000 else 5_000_000" in src_e:
        idx_ladder = src_e.index("if (relayingNow == true) 2_000_000 else 5_000_000")
        idx_fun = src_e.index("private fun applyPreferFramerate()")
        if idx_ladder < idx_fun:
            errors.append("engine: relay-aware ladder must be inside applyPreferFramerate")

    # (B) kid-side via detection: single-pass candidate-type map, ids on
    # the selected pair, verdict computed after the loop, ladder re-apply
    # only on CHANGE, and the netinfo member.
    errors += expect(src_e, '"local-candidate", "remote-candidate" ->', count=1)
    errors += expect(src_e, '"localCandidateId"] as? String', count=1)
    errors += expect(src_e, '"remoteCandidateId"] as? String', count=1)
    errors += expect(src_e, 'if (via != null) append("|via=").append(via)', count=1)
    errors += expect(src_e, "relayingNow = relayNow", count=1)
    errors += expect(src_e, "post { applyPreferFramerate() }", at_least=1)
    # the CHANGE guard must precede ITS re-apply (never churn on a
    # steady state). The CONNECTED hook also calls
    # post { applyPreferFramerate() } earlier in the file, so scope the
    # search to the text AFTER the guard.
    if "relayingNow != relayNow" in src_e:
        after_guard = src_e[src_e.index("relayingNow != relayNow"):]
        if "post { applyPreferFramerate() }" not in after_guard[:400]:
            errors.append("engine: via change guard must come before the ladder re-apply")
    # the via computation must be inside collectNetStats (not some other
    # stats reader).
    if 'val via = when {' in src_e:
        if not (src_e.index("private fun collectNetStats()") <
                src_e.index('val via = when {') <
                src_e.index('append("netinfo:")')):
            errors.append("engine: via verdict must live inside collectNetStats")

    # (C) owner-side independent detection: snapshot member, candidate
    # scan, resolved verdict, member appended to the onLocalNet detail.
    errors += expect(src_c, "val viaRelay: Boolean? = null,", count=1)
    errors += expect(src_c, '"local-candidate", "remote-candidate" ->', count=1)
    errors += expect(src_c, "snap?.copy(rttMs = rtt, bwBps = bw, viaRelay = viaRelay)", count=1)
    errors += expect(src_c, 'true -> append("|via=relay")', count=1)
    errors += expect(src_c, 'false -> append("|via=direct")', count=1)
    # the resolution must sit inside inboundNetNow's stats reader.
    if "val viaRelay = when {" in src_c:
        if not (src_c.index("private suspend fun inboundNetNow()") <
                src_c.index("val viaRelay = when {") <
                src_c.index("snap?.copy(rttMs = rtt, bwBps = bw, viaRelay = viaRelay)")):
            errors.append("client: viaRelay must be resolved inside inboundNetNow")

    # (D) UI chain: state tri-state, VM helper + both overrides carry
    # netViaRelay, badge + line in BOTH the small card and BIG VIEW.
    errors += expect(src_m, "val netViaRelay: Boolean? = null,", count=1)
    errors += expect(src_v, "private fun viaFromDetail(detail: String): Boolean?", count=1)
    errors += expect(src_v, 'detail.contains("via=relay") -> true', count=1)
    errors += expect(src_v, 'detail.contains("via=direct") -> false', count=1)
    errors += expect(src_v, "netViaRelay = via ?: r.netViaRelay,", count=2)
    errors += expect(src_s, "private val ViaRelayColor = Color(0xFF1565C0)", count=1)
    errors += expect(src_s, "private val ViaDirectColor = Color(0xFF2E7D32)", count=1)
    errors += expect(src_s, "private fun netViaLine(relay: Boolean): String", count=1)
    errors += expect(src_s, '"\u2601 TURN RELAY"', count=2)   # badge, card + BIG VIEW
    errors += expect(src_s, '"DIRECT P2P \u2713"', count=2)   # badge, card + BIG VIEW
    errors += expect(src_s, "netViaLine(relay)", count=2)  # card + BIG VIEW call sites
    errors += expect(src_s, "state.rt.netViaRelay?.let { relay ->", at_least=4)  # badges + lines
    # netPretty renders the new member.
    errors += expect(src_s, '"via" -> if (v == "relay") "via TURN relay" else "direct P2P"', count=1)
    # both badge stacks are Columns now (the TopStart badges stack).
    errors += expect(src_s, "verticalArrangement =\n                                                Arrangement.spacedBy(4.dp),", count=1)
    errors += expect(src_s, "verticalArrangement =\n                                Arrangement.spacedBy(4.dp),", count=1)

    # (E) version bump.
    errors += expect(src_g, "versionCode = 100", count=1)
    errors += expect(src_g, 'versionName = "1.22.21"', count=1)

    if errors:
        print("FAILED:")
        for e in errors:
            print("  -", e)
        sys.exit(1)
    print("OK: v1.22.21 checks passed (relay-aware ladder, via detection on "
          "both sides, DIRECT/TURN-RELAY badge + line, version bump)")

if __name__ == "__main__":
    main()
