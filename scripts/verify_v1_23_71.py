#!/usr/bin/env python3
"""v1.23.71 structural verification — the audit skip-list closure round.

Two findings were parked in v1.23.70 as by-design/low-impact; the owner's
"shob complete koro" closes them here. One check per fix, brace balance on
every touched file, node --check on the worker, and the standing regression
markers (blackout gone, fast lanes, control contract).

Run from repo root:  python3 scripts/verify_v1_23_71.py
"""
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
OK = 0
FAIL = 0


def check(name, cond, detail=""):
    global OK, FAIL
    if cond:
        OK += 1
        print(f"  PASS  {name}")
    else:
        FAIL += 1
        print(f"  FAIL  {name}  {detail}")


def src(rel):
    return (ROOT / rel).read_text(encoding="utf-8")


def strip_code(text):
    """Remove comments and string/char literals for balance counting."""
    t = re.sub(r'"""[\s\S]*?"""', '""', text)
    t = re.sub(r"//.*", "", t)
    t = re.sub(r"/\*[\s\S]*?\*/", "", t)
    t = re.sub(r'"(?:\\.|[^"\\])*"', '""', text := t)
    t = re.sub(r"'(?:\\.|[^'\\])'", "'c'", t)
    return t


print("== 1. MediaKeyStore: error-vs-empty closed (non-200 THROWS) ==")
s = src("app/src/main/java/com/signal/receiver/storage/MediaKeyStore.kt")
check(
    "non-200 throws IllegalStateException with the status code",
    'throw IllegalStateException("/api/key responded $code")' in s,
)
check(
    "the old flattening (return empty on non-200) is gone",
    "return@withContext FetchedKeys(emptyMap())" not in s,
)
check(
    "v1.23.71 marker documents the rationale in fetchKeys",
    "v1.23.71 (audit follow-through): a non-200 is an ERROR" in s,
)
check(
    "the genuine empty verdict (200 with no usable key) still returns normally",
    "FetchedKeys(out)" in s,
)
check(
    "ensureAllKeys doc now states the honest 5xx contract",
    "offline or 5xx returns Result.failure" in s,
)
check(
    "kid launch fallback untouched (header contract intact)",
    "PayloadCrypto falls back to the enc2/enc1 generations" in s,
)
# All three callers handle Result.failure with a log (no crash paths).
app = src("app/src/main/java/com/signal/receiver/SignalApp.kt")
check(
    "SignalApp logs both ensure failures (no unhandled throw)",
    'onFailure { Log.w(TAG, "Own media key deferred: ${it.message}") }' in app
    and 'onFailure { Log.w(TAG, "All-keys refresh deferred: ${it.message}") }' in app,
)
sc = src("app/src/main/java/com/signal/receiver/ui/sender/SenderCaptureController.kt")
check(
    "SenderCaptureController still retries the decode after a failed refresh",
    'app.mediaKeyStore.ensureAllKeys()\n            .onFailure' in sc
    and "return PayloadCrypto.decodePayload(payload)" in sc,
)
check(
    "the revalidation path keeps its own runCatching (a throw there stays deferred)",
    s.count("runCatching {\n                val fetched = fetchKeys(") == 1
    and "key revalidation deferred" in s,
)

print("== 2. Worker push lane: createdAt fallback -> ts=0 (both lanes agree) ==")
w = src("cloudflare-backend/src/worker.js")
check(
    "tsForPush computed with the 0 fallback",
    "const tsForPush = Number.isFinite(createdAtMs) ? createdAtMs : 0;" in w,
)
check(
    "the FCM data field rides tsForPush",
    "ts: String(tsForPush)," in w,
)
check(
    "the old Date.now() fabrication is gone",
    "Number.isFinite(createdAtMs) ? createdAtMs : Date.now()" not in w,
)
check(
    "v1.23.71 marker documents the lane-agreement rationale",
    "v1.23.71 (audit follow-through): a doc whose createdAt is missing" in w,
)
check(
    "the account_link keep-sent branch is untouched",
    "if (String(signal.type || '') !== 'account_link') {" in w,
)
node_check = subprocess.run(
    ["node", "--check", str(ROOT / "cloudflare-backend/src/worker.js")],
    capture_output=True, text=True,
)
check("worker.js parses (node --check)", node_check.returncode == 0, node_check.stderr[:200])

print("== 3. Rules hygiene (v1.23.70 edit, deploying with this round) ==")
r = src("firestore-rules/firestore.rules")
check(
    "isKid() reads the claim via Map.get",
    "request.auth.token.get('role', '') == 'kid'" in r,
)
check(
    "myDid() reads the claim via Map.get",
    "request.auth.token.get('did', '')" in r,
)

print("== 4. Tests: the two new suites ==")
t = src("app/src/test/java/com/signal/receiver/model/SignalTtlAgreementTest.kt")
check(
    "SignalTtlAgreementTest pins the lane agreement",
    "missingCreatedAtIsExpiredOnEveryClock" in t
    and "fcmGateMathDropsTsZeroForAnyServerSentTime" in t
    and "freshCreatedAtStaysAliveOnBothLanes" in t
    and "genuinelyOldCreatedAtIsExpired" in t,
)
wtest = src("cloudflare-backend/test/push-ts-lane.mjs")
check(
    "push-ts-lane.mjs covers healthy/missing/garbage createdAt",
    "sigA_healthy_created" in wtest
    and "sigB_missing_created" in wtest
    and "sigC_garbage_created" in wtest
    and "never fabricated freshness" in wtest,
)

print("== 5. Version bump ==")
g = src("app/build.gradle.kts")
check("versionCode 189", "versionCode = 189" in g)
check('versionName "1.23.71"', 'versionName = "1.23.71"' in g)

print("== 6. Brace balance on every touched Kotlin file ==")
TOUCHED = [
    "app/src/main/java/com/signal/receiver/storage/MediaKeyStore.kt",
    "app/src/test/java/com/signal/receiver/model/SignalTtlAgreementTest.kt",
]
for f in TOUCHED:
    txt = strip_code(src(f))
    bal = txt.count("{") - txt.count("}")
    pbal = txt.count("(") - txt.count(")")
    check(f"balanced {f.split('/')[-1]}", bal == 0 and pbal == 0, f"braces {bal} parens {pbal}")

print("== 7. Hidden stack untouched (this round changes no service wiring) ==")
status = subprocess.run(
    ["git", "status", "--porcelain"], cwd=ROOT, capture_output=True, text=True
).stdout.splitlines()
changed = {ln[3:].strip() for ln in status if len(ln) >= 3}
FORBIDDEN = {
    "app/src/main/AndroidManifest.xml",
    "app/src/main/java/com/signal/receiver/alarm/AlarmService.kt",
    "app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
    "app/src/main/java/com/signal/receiver/realtime/RealtimeEngine.kt",
    "app/src/main/java/com/signal/receiver/camera/HiddenCameraActivity.kt",
}
check(
    "no service/manifest/receiver file modified",
    not (changed & FORBIDDEN),
    f"unexpected: {sorted(changed & FORBIDDEN)}",
)
EXPECTED = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/storage/MediaKeyStore.kt",
    "app/src/test/java/com/signal/receiver/model/SignalTtlAgreementTest.kt",
    "cloudflare-backend/src/worker.js",
    "cloudflare-backend/test/push-ts-lane.mjs",
    "scripts/verify_v1_23_71.py",
}
check(
    "changed set is exactly the five intended files",
    changed == EXPECTED,
    f"extra/missing: {sorted(changed ^ EXPECTED)}",
)

print("== 8. Standing regression markers ==")
ss = src("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check("blackout still gone from ScreenshotService", "blackout" not in ss.lower())
check(
    "v1.23.64 fast-lane markers intact (BridgeTelemetry still referenced)",
    "BridgeTelemetry" in ss,
)
check(
    "dim/LIGHT control markers intact",
    "dimControlDisplay" in src("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt"),
)
bg = src("app/src/main/java/com/signal/receiver/firebase/SignalBridgeClient.kt")
check(
    "sig-bridge pending poll lane intact",
    "/api/sig-bridge/pending" in bg or "sig-bridge/pending" in bg,
)
check(
    "screenshot bridge budgets intact (v1.23.67)",
    "SCREENSHOT_BRIDGE_OUTER_MS = 30_000L" in bg,
)

print()
print(f"RESULT: {OK} passed, {FAIL} failed")
sys.exit(1 if FAIL else 0)
