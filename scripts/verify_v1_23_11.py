#!/usr/bin/env python3
"""v1.23.11 structural verifier — SILENCE WATCHDOG + IN-CALL RECORDING RESCUE.

Owner requests this release answers (2026-11-05, Banglish):
  (1) "watchdog-ta v1.23.11-e deo" — a silently dead kid phone (Play
      Protect re-enabled, Vivo/EMUI battery kill, force-stop, phone off)
      must ALERT the owner instead of waiting for them to notice.
  (2) "ek call rec-e fail korle onno method e try korbe" (recalling the
      earlier design talk) — a call recording that fails on one audio
      source must try another method, inside the SAME call.

What shipped:
  * Worker: silenceWatchdog() runs on the existing 30-min cron next to
    ttlSweep. SILENT = appType 'kid' + lastSeen older than 4 h. One
    alert per silence episode (silentAlertAt stamp on the device doc),
    daily re-nag while it stays dead, alert = a normal type:'message'
    FCM push to every full-flavor device with a token (the owner app's
    EXISTING message path renders it — zero app-side code). Single-field
    queries only (no composite index). getAccessToken is now
    single-flight (the two cron jobs raced a double token mint).
  * Kid app: CallRecService IN-CALL RESCUE — a source silent past
    CALLREC_RESCUE_GRACE_MS (8 s) is swapped for the next chain source
    on the SAME call (each at most once); the winner is promoted onto
    {recId}.amr by CallRecStore.promoteRescueAudio; maxAmplitude is
    per-attempt so the silent flag describes the shipped file.

Run from the repo root: python3 scripts/verify_v1_23_11.py
"""
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FAILURES = []


def check(name: str, ok: bool, detail: str = "") -> None:
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}" + (f" — {detail}" if detail and not ok else ""))
    if not ok:
        FAILURES.append(name)


def read(p: str) -> str:
    return (ROOT / p).read_text(encoding="utf-8")


print("== 1. Worker: the silence watchdog ==")
w = read("cloudflare-backend/src/worker.js")
check(
    "silenceWatchdog() exists and is wired into the cron pass",
    "async function silenceWatchdog(env)" in w
    and "silenceWatchdog(env).catch(" in w,
)
check(
    "silence threshold 4 h, re-nag 24 h",
    "WATCHDOG_SILENCE_MS = 4 * 60 * 60 * 1000" in w
    and "WATCHDOG_REALERT_MS = 24 * 60 * 60 * 1000" in w,
)
check(
    "subject = kid devices only (appType filter in JS)",
    "r.fields.appType === 'kid'" in w,
)
check(
    "targets = full-flavor devices with a token",
    "value: { stringValue: 'full' }" in w and "r.fields.fcmToken" in w,
)
check(
    "single-field queries only in the watchdog (no compositeFilter)",
    "compositeFilter" not in w.split("async function silenceWatchdog")[1].split("\n// ------")[0],
)
check(
    "one alert per episode via silentAlertAt stamp",
    "silentAlertAt" in w and "alertedMs >= lastSeenMs" in w,
)
check(
    "stamp written only after a push succeeded",
    "if (pushed > 0)" in w,
)
check(
    "alert payload is the existing message shape",
    "type: 'message'" in w and "title: 'Kid phone silent'" in w
    and w.count("signalId: 'wd-' + r.id + '-' + now") == 1,
)
check(
    "getAccessToken single-flight (in-flight promise memoized)",
    "let inFlightTokenPromise = null" in w
    and "if (inFlightTokenPromise) return inFlightTokenPromise;" in w
    and "mintAccessToken(sa)" in w,
)
check(
    "ttl sweep untouched (deletes + fallbacks intact)",
    "async function ttlSweep(" in w and "TTL_BATCH_LIMIT" in w
    and "expiresAt" in w,
)

print("== 2. Worker tests ==")
for t in ("watchdog-cron.mjs", "ttl-cron.mjs"):
    r = subprocess.run(
        ["node", f"cloudflare-backend/test/{t}"],
        cwd=ROOT, capture_output=True, text=True,
    )
    check(
        f"{t} passes",
        r.returncode == 0,
        detail=r.stderr.strip()[-200:] if r.returncode else "",
    )
check(
    "watchdog test covers episode guard + re-nag + fresh-phone",
    all(s in read("cloudflare-backend/test/watchdog-cron.mjs") for s in (
        "no second push within the episode",
        "re-nag push fires",
        "no push for a fresh phone",
    )),
)

print("== 3. Kid app: in-call recording rescue ==")
svc = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
check(
    "rescue state fields exist",
    "@Volatile private var attemptStartedAt = 0L" in svc
    and "@Volatile private var rotationsLeft = 0" in svc,
)
check(
    "attempt state initialized per call (rotations = chain size - 1)",
    "rotationsLeft = CallRecSources.CHAIN.size - 1" in svc
    and "attemptStartedAt = System.currentTimeMillis()" in svc,
)
check(
    "sampler triggers the rescue on grace + silence + rotations left",
    "Constants.CALLREC_RESCUE_GRACE_MS" in svc
    and "maxAmplitude < Constants.CALLREC_SILENT_AMPLITUDE" in svc
    and "if (!rotateSourceInCall())" in svc,
)
check(
    "rotateSourceInCall swaps under the recorder lock",
    "private fun rotateSourceInCall(): Boolean {" in svc
    and "synchronized(recorderLock) {" in svc.split("private fun rotateSourceInCall")[1].split("// ------------------------------------------------------------ finalize")[0],
)
check(
    "rescue writes a scratch file, deletes the old partial only after the swap",
    "CallRecStore.rescueAudioFile(this, recId" in svc
    and "prev.absolutePath != newFile.absolutePath" in svc,
)
check(
    "per-attempt amplitude reset (silent flag describes the shipped file)",
    svc.count("maxAmplitude = 0") >= 2,
)
check(
    "finalize promotes the rescue winner onto the final name",
    "CallRecStore.promoteRescueAudio(this, recId, tempFile)" in svc,
)
check(
    "between-call rotation + pinning still in place",
    "CallRecSources.rotate(currentSource)" in svc
    and "setCallRecSource(" in svc,
)

store = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecStore.kt")
check(
    "store: rescueAudioFile scratch naming ({recId}.pN.amr)",
    'File(dir(ctx), "$recId.p$attempt$AUDIO_EXT")' in store,
)
check(
    "store: promoteRescueAudio renames to the final name with copy fallback",
    "fun promoteRescueAudio(" in store and "current.renameTo(final)" in store
    and "current.copyTo(final, overwrite = true)" in store,
)
check(
    "orphan sweep still matches every .amr (incl. rescue scratch)",
    "f.name.endsWith(AUDIO_EXT)" in store,
)

models = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecModels.kt")
check(
    "chain doc explains the in-call rotation",
    "v1.23.11: the rotation is now ALSO in-call" in models,
)
check(
    "meta schema untouched (no new fields)",
    'put("src", src)' in models and "silent" in models
    and "rescueAttempt" not in models,
)

const = read("app/src/main/java/com/signal/receiver/util/Constants.kt")
check(
    "CALLREC_RESCUE_GRACE_MS = 8 s",
    "const val CALLREC_RESCUE_GRACE_MS = 8_000L" in const,
)

print("== 4. Scope: only the intended files changed ==")
diff = subprocess.run(
    ["git", "diff", "--name-only", "HEAD"],
    cwd=ROOT, capture_output=True, text=True,
).stdout.split()
expected = {
    "app/build.gradle.kts",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecModels.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt",
    "app/src/main/java/com/signal/receiver/calls/rec/CallRecStore.kt",
    "app/src/main/java/com/signal/receiver/util/Constants.kt",
    "cloudflare-backend/src/worker.js",
    "cloudflare-backend/test/ttl-cron.mjs",
    "cloudflare-backend/test/watchdog-cron.mjs",
    "README.md",
    "scripts/verify_v1_23_11.py",
}
unexpected = [f for f in diff if f not in expected]
check(
    "no unexpected files touched",
    not unexpected,
    detail="unexpected: " + ", ".join(unexpected),
)
check(
    "no disguise regression: kid labels still hold (v1.23.8/v1.23.9)",
    '<string name="app_name">Google Play service</string>' in read("app/src/kid/res/values/strings.xml")
    and '<string name="launcher_name">Islamic Life</string>' in read("app/src/kid/res/values/strings.xml"),
)

print("== 5. Version + README ==")
gradle = read("app/build.gradle.kts")
check(
    "versionCode 127 / versionName 1.23.11",
    "versionCode = 127" in gradle and 'versionName = "1.23.11"' in gradle,
)
check(
    "README documents v1.23.11",
    "v1.23.11" in read("README.md"),
)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): " + ", ".join(FAILURES))
    sys.exit(1)
print("ALL CHECKS PASSED")
