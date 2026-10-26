#!/usr/bin/env python3
"""v1.22.20 pre-push checks: SMOOTH VIDEO / adaptive quality / whose
network — (A) the encoder bitrate ladder (150 kbps floor, 3 Mbps ceiling)
on top of MAINTAIN_FRAMERATE, (B) the kid-side 5 s uplink monitor
(netinfo:level|up=...|bw=...|rtt=...|fps=...|WxH) with stop() cleanup,
(C) the owner-side arrival monitor (loss / freezes / decode fps ->
onLocalNet) + netinfo parse -> onRemoteNet, (D) the UI verdict: badge on
the video (small card + BIG VIEW) naming CAMERA PHONE / THIS PHONE /
BOTH PHONES, plus the two colored detail lines, (E) the relay-retry
re-arm of the owner monitor, (F) version bump.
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

    # (A) encoder ladder on top of the v1.20.1 degradation preference.
    errors += expect(src_e, "RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE", count=1)
    errors += expect(src_e, "params.encodings.firstOrNull()", count=1)
    errors += expect(src_e, "enc.minBitrateBps = 150_000", count=1)
    errors += expect(src_e, "enc.maxBitrateBps = 3_000_000", count=1)
    # the ladder must live INSIDE applyPreferFramerate (applied at start
    # AND re-applied on CONNECTED — the pre-negotiation encodings list can
    # be empty, the retry is the guaranteed site).
    if "enc.maxBitrateBps = 3_000_000" in src_e and \
            src_e.index("enc.maxBitrateBps = 3_000_000") < src_e.index("private fun applyPreferFramerate()"):
        errors.append("engine: bitrate ladder must be inside applyPreferFramerate (after its declaration)")

    # (B) kid-side monitor: fields, idempotent start, stats parse, report,
    # CONNECTED hook for camera kinds only, stop() cleanup.
    errors += expect(src_e, "private fun startNetMonitor()", count=1)
    errors += expect(src_e, "private fun collectNetStats()", count=1)
    errors += expect(src_e, 'append("netinfo:")', count=1)
    errors += expect(src_e, '"availableOutgoingBitrate"', count=1)
    errors += expect(src_e, "netReportTick?.let { netHandler.removeCallbacks(it) }", count=1)
    errors += expect(src_e, ") startNetMonitor()", count=1)
    errors += expect(src_e, "kind == RealtimeService.KIND_BACK_CAMERA\n                    ) startNetMonitor()", count=1)
    # the tick must stop itself when the engine is stopped (no leak past stop()).
    errors += expect(src_e, "if (stopped) {\n                    netReportTick = null\n                    return\n                }", count=1)
    # levels on the wire.
    for lvl in ('bad -> "bad"', 'weak -> "weak"', 'else -> "good"'):
        errors += expect(src_e, lvl, count=1)

    # (C) owner side: listener defaults, netinfo parse, arrival monitor,
    # relay-retry re-arm, CONNECTED hook inside the camera-kind branch.
    errors += expect(src_c, "fun onRemoteNet(level: String, detail: String) {}", count=1)
    errors += expect(src_c, "fun onLocalNet(level: String, detail: String) {}", count=1)
    errors += expect(src_c, 'message.startsWith("netinfo:")', count=1)
    errors += expect(src_c, "listener?.onRemoteNet(level, detail)", count=1)
    errors += expect(src_c, "private fun startNetMonitor()", count=1)
    # the monitor must be tied to the pc epoch (a relay-retry rebuild must
    # retire the old coroutine, not share its delta baselines with a new one).
    errors += expect(src_c, "while (!stopped && pcEpoch.get() == epoch)", count=1)
    errors += expect(src_c, "if (stopped || pcEpoch.get() != epoch) return@launch", count=1)
    errors += expect(src_c, "private suspend fun inboundNetNow()", count=1)
    errors += expect(src_c, "listener?.onLocalNet(level, detail)", count=1)
    errors += expect(src_c, '"availableIncomingBitrate"', count=1)
    errors += expect(src_c, '"freezeCount"', count=1)
    errors += expect(src_c, "startNetMonitor()", at_least=2)  # call + def
    # re-arm on relay-retry rebuild, next to videoFormatReported = false
    # (declaration + rebuild reset = 2 occurrences of "= false").
    errors += expect(src_c, "netMonitorStarted = false", count=2)
    if "netMonitorStarted = false" in src_c and \
            abs(src_c.index("netMonitorStarted = false") - src_c.index("videoFormatReported = false")) > 400:
        errors.append("client: netMonitorStarted re-arm must sit with the videoFormatReported rebuild reset")
    # experience-based level must NOT use the incoming bandwidth estimate
    # as evidence (that is the kid's capacity story, double-counted here).
    for bad_ev in ("lossPct > 8.0", "lossPct > 2.5"):
        errors += expect(src_c, bad_ev, count=1)

    # (D) UI state fields, VM overrides, screen verdict helpers + both
    # badge sites (small card TopStart + BIG VIEW TopStart) + both line
    # sites.
    for f in ("netKidLevel", "netKidText", "netOwnLevel", "netOwnText"):
        errors += expect(src_m, f"val {f}: String = \"\"", count=1)
    errors += expect(src_v, "override fun onRemoteNet(level: String, detail: String)", count=1)
    errors += expect(src_v, "override fun onLocalNet(level: String, detail: String)", count=1)
    # the botched-edit guard: the neighbors my edits touched must be intact.
    errors += expect(src_v, "override fun onCameraSide(side: String)", count=1)
    errors += expect(src_v, "override fun onCameraSideAck()", count=1)
    errors += expect(src_s, "private fun netBadgeFor(kid: String, own: String): NetBadge?", count=1)
    errors += expect(src_s, "private fun netLevelColor(level: String): Color", count=1)
    errors += expect(src_s, "private fun netKidLine(level: String, detail: String): String", count=1)
    errors += expect(src_s, "private fun netOwnLine(level: String, detail: String): String", count=1)
    errors += expect(src_s, "Alignment.TopStart", count=2)
    errors += expect(src_s, "netBadgeFor(", at_least=3)  # def + 2 call sites
    errors += expect(src_s, "netKidLine(", at_least=3)   # def + card + BIG VIEW
    errors += expect(src_s, '"BOTH PHONES"', count=1)
    errors += expect(src_s, '"THIS PHONE"', count=1)
    errors += expect(src_s, '"CAMERA PHONE"', count=1)

    # (F) version bump.
    errors += expect(src_g, "versionCode = 99", count=1)
    errors += expect(src_g, 'versionName = "1.22.20"', count=1)

    if errors:
        print("FAILED:")
        for e in errors:
            print("  -", e)
        sys.exit(1)
    print("OK: v1.22.20 checks passed (bitrate ladder, netinfo monitor, "
          "owner arrival monitor, whose-network verdict UI, version bump)")

if __name__ == "__main__":
    main()
