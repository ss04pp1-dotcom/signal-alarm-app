#!/usr/bin/env python3
"""v1.23.7 structural verifier — SCREENSHOT COLD-START RACE + KID CONFIG
SLIM-DOWN + GLOBAL RATE-LIMIT KV.

Owner request this release answers (2026-11-04, Banglish):
  "Ei 2ta korle ki hobe ar screenshots nite parsi na kno dekho kono
   problem ase naki" — do the two accepted review items (kid
   accessibility config slim-down; KV rate-limit binding) and find the
   screenshot problem.

What shipped:
  1. SCREENSHOT COLD-START RACE (the actual screenshot bug): every
     accessibility gate failed the signal the moment the service was
     not yet CONNECTED. An FCM push that cold-starts the process races
     the system's accessibility bind, so the first screenshot after
     every EMUI process death read as "screenshot_service_disabled"
     while Settings showed the service ON. ScreenshotService gains
     isEnabledInSettings() + suspend awaitEnabledAndConnected() (8 s
     / 400 ms poll ladder); SignalHandler's three gates (screenshot,
     live_screen, realtime screen/audio/control) now wait out the
     bind, and a service that is ON-but-unbound reports the NEW honest
     reason "screenshot_service_slow" (owner text: retry, not a
     Settings problem). Genuinely-disabled behavior is byte-identical.
  2. KID CONFIG SLIM-DOWN: the auto-grant bot died in v1.23.0; its
     window-content flags (canRetrieveWindowContent, event types,
     flagRetrieveInteractiveWindows, feedback, timeout) finally leave
     the kid config — the OS stops pushing dead events into a no-op
     on every screen change (battery/RAM) and the needless
     "reads screen content" flag disappears. Kid config now matches
     the minimal main config (canTakeScreenshot + canPerformGestures).
  3. GLOBAL RATE-LIMIT KV: the Worker's two-layer limiter ships with
     the RATE_LIMIT_KV binding ACTIVE (placeholder id). deploy-backends
     .yml finds/creates the "signal-alarm-rate-limit" namespace and
     substitutes the real id before `wrangler deploy`; if the token
     cannot manage KV it strips the binding and warns (per-isolate
     limits = pre-v1.23.7 behavior, deploy never blocks).

Run from the repo root: python3 scripts/verify_v1_23_7.py
"""
import re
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


print("== 1. ScreenshotService: cold-start helpers ==")
svc = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check(
    "isEnabledInSettings() reads the enabled-services list",
    "fun isEnabledInSettings(appContext: Context): Boolean" in svc
    and "getEnabledAccessibilityServiceList" in svc
    and "ComponentName(si.packageName, si.name) == expected" in svc,
)
check(
    "suspend awaitEnabledAndConnected() with 8 s / 400 ms ladder",
    "suspend fun awaitEnabledAndConnected(" in svc
    and "CONNECT_WAIT_TIMEOUT_MS = 8_000L" in svc
    and "CONNECT_POLL_MS = 400L" in svc
    and "delay(CONNECT_POLL_MS)" in svc,
)
check(
    "fast paths preserved (instant true when connected, instant false when disabled)",
    "if (instance != null) return true" in svc
    and "if (!isEnabledInSettings(appContext)) return false" in svc,
)
check(
    "runtime capture path untouched (wake ladder, retries, 2x30 s uploads)",
    "MAX_CAPTURE_ATTEMPTS = 3" in svc
    and "CAPTURE_RETRY_DELAY_MS = 800L" in svc
    and "withTimeoutOrNull(30_000L)" in svc
    and "SCREEN_WAKE_SETTLE_MS = 600L" in svc
    and "DIM_WAKE_SETTLE_MS = 1_200L" in svc,
)
check(
    "onAccessibilityEvent stays a no-op (bot stays dead)",
    "override fun onAccessibilityEvent(event: AccessibilityEvent?) {" in svc
    and "no-op (the service exists for capture + screen control)" in svc,
)

print("== 2. SignalHandler: the three gates wait + honest verdict ==")
sh = read("app/src/main/java/com/signal/receiver/handler/SignalHandler.kt")
check(
    "screenshot gate awaits the bind before requestCapture",
    "ScreenshotService.awaitEnabledAndConnected(context)" in sh
    and sh.count("awaitEnabledAndConnected(context)") == 3,
)
check(
    "old one-shot isRunning gates are gone from SignalHandler",
    "ScreenshotService.isRunning" not in sh,
)
check(
    "screenshotGateReason() splits slow vs disabled",
    "private fun screenshotGateReason(context: Context): String" in sh
    and '"screenshot_service_slow"' in sh
    and '"screenshot_service_disabled"' in sh,
)
check(
    "kid-facing permission notification only for the genuinely-disabled verdict",
    sh.count('"Screenshot (Accessibility service)"') == 3
    and sh.count('if (reason == "screenshot_service_disabled") {') == 3,
)
check(
    "API-30 hard gate unchanged on all three branches",
    sh.count('"screenshot_requires_android_11"') == 3,
)

print("== 3. Owner-side text for the new reason ==")
parsers = read("app/src/main/java/com/signal/receiver/ui/sender/SenderVmParsers.kt")
check(
    'screenshotFailureText maps "screenshot_service_slow"',
    '"screenshot_service_slow" ->' in parsers
    and "did not \" +\n            \"start in time" in parsers,
)
check(
    "friendlyLiveFailure maps it too (raw-string fallback covered)",
    parsers.count('"screenshot_service_slow" ->') == 2,
)

print("== 4. Kid accessibility config slim-down ==")
kid = read("app/src/kid/res/xml/screenshot_service_config.xml")
main = read("app/src/main/res/xml/screenshot_service_config.xml")
check(
    "kid config keeps the two working flags",
    'android:canTakeScreenshot="true"' in kid
    and 'android:canPerformGestures="true"' in kid,
)
for gone in [
    "canRetrieveWindowContent",
    "accessibilityEventTypes",
    "accessibilityFlags",
    "accessibilityFeedbackType",
    "notificationTimeout",
]:
    check(f"kid config drops {gone}", gone not in kid)
check(
    "kid config now mirrors the minimal main config element",
    kid.split("</accessibility-service>")[-2].strip()
    == main.split("</accessibility-service>")[-2].strip()
    if "</accessibility-service>" in kid and "</accessibility-service>" in main
    else '<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"\n    android:canTakeScreenshot="true"\n    android:canPerformGestures="true"\n    android:description="@string/screenshot_service_description" />' in kid,
)
check(
    "main config untouched (comment mentions are fine, no android: attr)",
    'android:canTakeScreenshot="true"' in main
    and "android:canRetrieveWindowContent" not in main
    and 'android:canPerformGestures="true"' in main,
)

print("== 5. Second-layer runtime defenses unchanged (by design) ==")
rt = read("app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt")
ls = read("app/src/main/java/com/signal/receiver/live/LiveStreamService.kt")
check(
    "RealtimeService preflight + LiveStreamService preflight/streamScreen keep isRunning",
    "!ScreenshotService.isRunning ->" in rt
    and ls.count("!ScreenshotService.isRunning") == 2,
)

print("== 6. Global rate-limit KV binding ==")
toml = read("cloudflare-backend/wrangler.toml")
check(
    "binding ACTIVE with placeholder id",
    re.search(r'^\[\[kv_namespaces\]\]', toml, re.M) is not None
    and re.search(r'^binding = "RATE_LIMIT_KV"', toml, re.M) is not None
    and 'id = "__RATE_LIMIT_KV_ID__"' in toml
    and "# [[kv_namespaces]]" not in toml,
)
wf = read(".github/workflows/deploy-backends.yml")
check(
    "deploy workflow ensures the namespace before wrangler deploy",
    "- name: Ensure RATE_LIMIT_KV namespace (v1.23.7)" in wf
    and wf.index("Ensure RATE_LIMIT_KV namespace") < wf.index("- name: Deploy Worker"),
)
check(
    "find-or-create via Cloudflare API + real-id substitution",
    "storage/kv/namespaces" in wf
    and '"signal-alarm-rate-limit"' in wf
    and 's|__RATE_LIMIT_KV_ID__|$NS_ID|' in wf,
)
check(
    "fail-open: strip binding + warn when KV cannot be managed (deploy never blocks)",
    "::warning::Could not list/create the rate-limit KV namespace" in wf
    and "sed -i '/^\\[\\[kv_namespaces\\]\\]$/,$d' wrangler.toml" in wf,
)
check(
    "hard guard: a surviving placeholder fails the step",
    "KV placeholder survived the substitution" in wf,
)

print("== 7. Version ==")
bg = read("app/build.gradle.kts")
check("versionCode 123", "versionCode = 123" in bg)
check('versionName "1.23.7"', 'versionName = "1.23.7"' in bg)

print("== 8. Wire compatibility negatives ==")
check(
    "worker.js limiter untouched (two layers, fail-open)",
    "async function kvAllowRequest(env, key, limit, windowMs)" in read("cloudflare-backend/src/worker.js")
    and "if (!kv) return true" in read("cloudflare-backend/src/worker.js"),
)
check(
    "no Firestore rules change rides this release",
    "kid-aware-7" in read("firestore-rules/firestore.rules"),
)

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {', '.join(FAILURES)}")
    sys.exit(1)
print("ALL CHECKS PASSED — v1.23.7 structure verified.")
