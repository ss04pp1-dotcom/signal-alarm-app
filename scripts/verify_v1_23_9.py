#!/usr/bin/env python3
"""v1.23.9 structural verifier — SERVICE-LABEL ALIGNMENT.

Owner report this release answers (2026-11-05, Banglish):
  "Install korar shomoy Islamic life... ar oikhane google play service
   er bodole device gurde kno? Dekho to valo vabe" — two kid-phone
  screenshots: (1) Settings > Accessibility > Downloaded services showed
  "Device Guard Service" NEXT TO the new Google-Play-style application
  icon; (2) the EMUI update dialog for SignalAlarm-v1.23.8-kid.apk
  already read "Google Play service" (proving the installer is fine —
  the "Islamic Life" the owner saw was yesterday's renamed v1.23.7-kid
  file, whose baked-in application label was still "Islamic Life").

What shipped (display-only, zero behavior change):
  * kid screenshot_service_label: "Device Guard Service"  -> "Google Play service"
  * kid notification_listener_label: "Device Guard Notifications" -> "Google Play service"
  Both special-access rows now carry the SAME label as the application,
  so Accessibility / Notification access / any other service-label
  surface reads as one Google system component under the puzzle icon.
  * main (full flavor) labels UNTOUCHED ("Signal Screenshot" /
    "Signal Notifications") — the owner's own phone is not disguised.
  * Manifest components, configs and grants untouched: an already-enabled
    accessibility service / notification listener survives the update
    with no re-enable and no prompt (labels are display-only).
  * The onboarding text that names the Accessibility row renders
    @string/screenshot_service_label, so it auto-follows the rename.

Run from the repo root: python3 scripts/verify_v1_23_9.py
"""
import re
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


print("== 1. The fix: kid service labels match the disguise ==")
kid_s = read("app/src/kid/res/values/strings.xml")
main_s = read("app/src/main/res/values/strings.xml")
check(
    "kid screenshot_service_label is now the disguise label",
    '<string name="screenshot_service_label">Google Play service</string>' in kid_s,
)
check(
    "kid notification_listener_label is now the disguise label",
    '<string name="notification_listener_label">Google Play service</string>' in kid_s,
)
check(
    "kid app_name unchanged (split identity intact)",
    '<string name="app_name">Google Play service</string>' in kid_s,
)
check(
    "kid launcher_name unchanged (home screen keeps 'Islamic Life')",
    '<string name="launcher_name">Islamic Life</string>' in kid_s,
)
check(
    "kid screenshot_service_description unchanged (neutral wording)",
    "Required for this device\\'s protection features." in kid_s,
)
check(
    "main screenshot_service_label unchanged (full flavor not disguised)",
    '<string name="screenshot_service_label">Signal Screenshot</string>' in main_s,
)
check(
    "main notification_listener_label unchanged",
    '<string name="notification_listener_label">Signal Notifications</string>' in main_s,
)
check(
    "main app_name / launcher_name unchanged",
    '<string name="app_name">Signal Receiver</string>' in main_s
    and '<string name="launcher_name">Signal Receiver</string>' in main_s,
)
check(
    "no 'Device Guard' left anywhere under app/src",
    "Device Guard" not in "\n".join(
        p.read_text(encoding="utf-8", errors="replace")
        for p in (ROOT / "app/src").rglob("*")
        if p.is_file()
    ),
)

print("== 2. Manifest: labels wired, components untouched ==")
mf = read("app/src/main/AndroidManifest.xml")
check(
    "ScreenshotService still resolves @string/screenshot_service_label",
    re.search(
        r'<service[^>]*android:name="\.screenshot\.ScreenshotService"[^>]*android:label="@string/screenshot_service_label"',
        mf, re.S,
    )
    is not None,
)
check(
    "ScreenshotService still BIND_ACCESSIBILITY_SERVICE + intent-filter",
    re.search(
        r'<service[^>]*android:name="\.screenshot\.ScreenshotService".*?BIND_ACCESSIBILITY_SERVICE.*?android\.accessibilityservice\.AccessibilityService',
        mf, re.S,
    )
    is not None,
)
check(
    "KidNotificationListener still resolves @string/notification_listener_label",
    re.search(
        r'<service[^>]*android:name="\.notification\.KidNotificationListener"[^>]*android:label="@string/notification_listener_label"',
        mf, re.S,
    )
    is not None,
)
check(
    "KidNotificationListener still BIND_NOTIFICATION_LISTENER_SERVICE + intent-filter",
    re.search(
        r'<service[^>]*android:name="\.notification\.KidNotificationListener".*?BIND_NOTIFICATION_LISTENER_SERVICE.*?NotificationListenerService',
        mf, re.S,
    )
    is not None,
)
check(
    "MainActivity still pins the v1.23.8 launcher identity",
    re.search(
        r'<activity[^>]*android:name="\.MainActivity"[^>]*android:label="@string/launcher_name"',
        mf, re.S,
    )
    is not None
    and re.search(
        r'<activity[^>]*android:name="\.MainActivity"[^>]*android:icon="@mipmap/launcher_icon"',
        mf, re.S,
    )
    is not None,
)
check(
    "application label/icon still the shared v1.23.8 resources",
    'android:label="@string/app_name"' in mf
    and 'android:icon="@mipmap/ic_launcher"' in mf
    and 'android:roundIcon="@mipmap/ic_launcher_round"' in mf,
)
kid_mf = read("app/src/kid/AndroidManifest.xml")
check(
    "kid manifest overlay still only the two permission deltas (no ride-along)",
    'tools:node="remove"' in kid_mf
    and 'android.permission.POST_NOTIFICATIONS' in kid_mf
    and 'android:name=' not in kid_mf.replace('android:name="android.permission.POST_NOTIFICATIONS"', '').replace('android:name="android.permission.READ_EXTERNAL_STORAGE"', ''),
)

print("== 3. Icon overrides (v1.23.8 disguise intact) ==")
kid_ic = read("app/src/kid/res/mipmap-anydpi-v26/ic_launcher.xml")
kid_icr = read("app/src/kid/res/mipmap-anydpi-v26/ic_launcher_round.xml")
for nm, xml in [("ic_launcher.xml", kid_ic), ("ic_launcher_round.xml", kid_icr)]:
    check(
        f"kid {nm} still the disguise adaptive icon",
        '<background android:drawable="@drawable/ic_disguise_background" />' in xml
        and '<foreground android:drawable="@drawable/ic_disguise_foreground" />' in xml,
    )
check(
    "kid still does NOT override launcher_icon (home-screen icon untouched)",
    not (ROOT / "app/src/kid/res/mipmap-anydpi-v26/launcher_icon.xml").exists(),
)
try:
    from PIL import Image

    sizes = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
    for d, px in sizes.items():
        p = ROOT / f"app/src/kid/res/drawable-{d}/ic_disguise_foreground.png"
        ok = p.exists()
        detail = "missing"
        if ok:
            img = Image.open(p)
            ok = img.width == px and img.height == px and img.mode == "RGBA"
            detail = f"{img.size} {img.mode}"
        check(f"{d} disguise foreground still {px}x{px} RGBA", ok, detail)
except ImportError:
    check("PIL available for PNG checks", False, "Pillow missing")

print("== 4. Code: every text surface auto-follows ==")
all_kt_files = [p for p in (ROOT / "app/src/main/java").rglob("*.kt")]
all_kt = "\n".join(p.read_text(encoding="utf-8") for p in all_kt_files)
check(
    "onboarding quotes @string/screenshot_service_label (auto-follows the rename)",
    'stringResource(R.string.screenshot_service_label)' in all_kt,
)
check(
    "exactly 1 screenshot_service_label call site (that onboarding card)",
    all_kt.count("R.string.screenshot_service_label") == 1,
    f"count={all_kt.count('R.string.screenshot_service_label')}",
)
check(
    "no Kotlin call site names notification_listener_label (nothing to update)",
    all_kt.count("R.string.notification_listener_label") == 0,
)
check(
    "notification titles still app_name (CallRec + NotificationHelper + the NEW admin warning = 3)",
    all_kt.count("R.string.app_name") == 3,
    f"count={all_kt.count('R.string.app_name')}",
)
check(
    "in-app identity still launcher_name (exactly 3 call sites)",
    all_kt.count("R.string.launcher_name") == 3,
    f"count={all_kt.count('R.string.launcher_name')}",
)
dec = read("app/src/main/java/com/signal/receiver/ui/sender/SenderVmDecoders.kt")
check(
    "file-manager hint still names the real Settings entries",
    '\\"Google Play service\\" on the kid phone' in dec
    and '\\"Signal Receiver\\" on an owner phone' in dec,
)
sar = read("app/src/main/java/com/signal/receiver/admin/SecurityAdminReceiver.kt")
check(
    "device-admin deactivate warning renders app_name (no second identity)",
    'context.getString(R.string.app_name) + " needs this to keep working.' in sar
    and "Device Guard" not in sar,
)
svp = read("app/src/main/java/com/signal/receiver/ui/sender/SenderVmParsers.kt")
check(
    "owner screenshot instruction names the real kid-build row",
    "'Google Play service' on the kid build" in svp
    and "'Signal Screenshot' on the owner " in svp
    and "Device Guard" not in svp,
)
check(
    "link_apply_title matches its channel (no second name)",
    '<string name="link_apply_title">Security services</string>' in main_s,
)

print("== 5. Nothing else rode along ==")
bg_kts = read("app/build.gradle.kts")
check("versionCode 125", "versionCode = 125" in bg_kts)
check('versionName "1.23.9"', 'versionName = "1.23.9"' in bg_kts)
check("kid versionNameSuffix intact", 'versionNameSuffix = "-kid"' in bg_kts)
svc = read("app/src/main/java/com/signal/receiver/screenshot/ScreenshotService.kt")
check(
    "v1.23.7 cold-start fix intact (awaitEnabledAndConnected ladder)",
    "suspend fun awaitEnabledAndConnected(" in svc
    and "CONNECT_WAIT_TIMEOUT_MS = 8_000L" in svc,
)
kid_cfg = read("app/src/kid/res/xml/screenshot_service_config.xml")
check(
    "kid accessibility config still slim (v1.23.7)",
    'android:canTakeScreenshot="true"' in kid_cfg
    and "android:canRetrieveWindowContent" not in kid_cfg,
)
toml = read("cloudflare-backend/wrangler.toml")
check(
    "rate-limit KV binding still active (v1.23.7)",
    'binding = "RATE_LIMIT_KV"' in toml,
)
check(
    "no Firestore rules change rides this release",
    "kid-aware-7" in read("firestore-rules/firestore.rules"),
)
readme = read("README.md")
check(
    "README documents v1.23.9 (both labels + the full sweep)",
    "## v1.23.9 — SERVICE-LABEL ALIGNMENT" in readme
    and "| Settings > Notification access row | **Google Play service**" in readme
    and "SecurityAdminReceiver" in readme
    and "Link-apply foreground notification title" in readme,
)
doc = read("docs/SILENT_PERMISSIONS.md")
check(
    "SILENT_PERMISSIONS disguise note updated (no dead 'Device Guard Service')",
    "Device Guard Service" not in doc
    and '"Google Play service" on every system surface' in doc,
)
try:
    status = subprocess.run(
        ["git", "status", "--porcelain"], cwd=ROOT, capture_output=True, text=True, check=True
    ).stdout
    changed = {line[3:].strip() for line in status.splitlines() if line.strip()}
    expected = {
        "app/src/kid/res/values/strings.xml",
        "app/src/main/res/values/strings.xml",
        "app/src/main/java/com/signal/receiver/admin/SecurityAdminReceiver.kt",
        "app/src/main/java/com/signal/receiver/ui/sender/SenderVmParsers.kt",
        "app/src/main/java/com/signal/receiver/realtime/RealtimeService.kt",
        "app/src/main/java/com/signal/receiver/firebase/AccountLinker.kt",
        "app/src/main/java/com/signal/receiver/firebase/LinkApplyService.kt",
        "app/build.gradle.kts",
        "README.md",
        "docs/SILENT_PERMISSIONS.md",
        "scripts/verify_v1_23_9.py",
    }
    check(
        "only the expected eleven files changed",
        changed == expected,
        f"unexpected diff: {sorted(changed ^ expected)}",
    )
except Exception as e:  # noqa: BLE001
    check("git status available", False, str(e))

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {', '.join(FAILURES)}")
    sys.exit(1)
print("ALL CHECKS PASSED — v1.23.9 structure verified.")
