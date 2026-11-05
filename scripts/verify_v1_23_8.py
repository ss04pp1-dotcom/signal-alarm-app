#!/usr/bin/env python3
"""v1.23.8 structural verifier — KID SPLIT IDENTITY.

Owner request this release answers (2026-11-05, Banglish):
  "ami chai shudhu launcher chara sob jaygay ami je logo dilam ei
   logo thakbe. ar name thakbe google play service" — everywhere
   EXCEPT the launcher, the owner-supplied Google-Play-style logo +
   the name "Google Play service".

What shipped (how the split works — standard PackageManager rules):
  * The LAUNCHER entry (and recents) resolve the launcher ACTIVITY's
    label/icon, so MainActivity now pins
    android:label="@string/launcher_name" +
    android:icon="@mipmap/launcher_icon".
  * Everything else (runtime permission dialogs, Settings > Apps,
    running services, notification-shade headers, special-access pages,
    device-admin screen) reads the APPLICATION label + icon:
    @string/app_name + @mipmap/ic_launcher(+_round).
  * kid flavor: app_name = "Google Play service"; launcher_name =
    "Islamic Life"; ic_launcher/ic_launcher_round overridden with the
    disguise adaptive icon (white background + dedicated
    ic_disguise_foreground PNGs). launcher_icon is NOT overridden in
    kid, so the home screen icon is byte-identical to v1.23.7.
  * full flavor: launcher_name == app_name == "Signal Receiver" and
    launcher_icon.xml is content-identical to ic_launcher.xml — zero
    visual change.
  * In-app UI strings (top bar, kid status headline, kid permission
    recovery dialog) use launcher_name; system-facing notification
    titles (CallRec decoy, NotificationHelper fallback) keep app_name
    so the shade never leaks the launcher identity.

Run from the repo root: python3 scripts/verify_v1_23_8.py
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


print("== 1. Strings: the split identity ==")
kid_s = read("app/src/kid/res/values/strings.xml")
main_s = read("app/src/main/res/values/strings.xml")
check(
    "kid app_name is the disguise label",
    '<string name="app_name">Google Play service</string>' in kid_s,
)
check(
    "kid launcher_name keeps the home-screen identity",
    '<string name="launcher_name">Islamic Life</string>' in kid_s,
)
check(
    "main app_name unchanged",
    '<string name="app_name">Signal Receiver</string>' in main_s,
)
check(
    "main launcher_name == app_name (full flavor renders identically)",
    '<string name="launcher_name">Signal Receiver</string>' in main_s,
)
check(
    "kid special-access service labels unchanged (text-only Settings rows)",
    '<string name="screenshot_service_label">Device Guard Service</string>' in kid_s
    and '<string name="notification_listener_label">Device Guard Notifications</string>' in kid_s,
)

print("== 2. Manifest: activity pins the launcher identity ==")
mf = read("app/src/main/AndroidManifest.xml")
check(
    "MainActivity pins android:label=launcher_name",
    re.search(
        r'<activity[^>]*android:name="\.MainActivity"[^>]*android:label="@string/launcher_name"',
        mf, re.S,
    )
    is not None,
)
check(
    "MainActivity pins android:icon=launcher_icon",
    re.search(
        r'<activity[^>]*android:name="\.MainActivity"[^>]*android:icon="@mipmap/launcher_icon"',
        mf, re.S,
    )
    is not None,
)
check(
    "application label/icon/roundIcon still the shared resources",
    'android:label="@string/app_name"' in mf
    and 'android:icon="@mipmap/ic_launcher"' in mf
    and 'android:roundIcon="@mipmap/ic_launcher_round"' in mf,
)
check(
    "launcher intent-filter intact on MainActivity",
    'android.intent.action.MAIN' in mf and 'android.intent.category.LAUNCHER' in mf,
)
kid_mf = read("app/src/kid/AndroidManifest.xml")
check(
    "kid manifest overlay still only the two permission deltas (no identity ride-along)",
    'tools:node="remove"' in kid_mf
    and 'android.permission.POST_NOTIFICATIONS' in kid_mf
    and 'android:name=' not in kid_mf.replace('android:name="android.permission.POST_NOTIFICATIONS"', '').replace('android:name="android.permission.READ_EXTERNAL_STORAGE"', ''),
)

print("== 3. Icon overrides ==")
kid_ic = read("app/src/kid/res/mipmap-anydpi-v26/ic_launcher.xml")
kid_icr = read("app/src/kid/res/mipmap-anydpi-v26/ic_launcher_round.xml")
for nm, xml in [("ic_launcher.xml", kid_ic), ("ic_launcher_round.xml", kid_icr)]:
    check(
        f"kid {nm} = disguise adaptive icon (white bg + dedicated foreground)",
        '<background android:drawable="@drawable/ic_disguise_background" />' in xml
        and '<foreground android:drawable="@drawable/ic_disguise_foreground" />' in xml,
    )
check(
    "kid does NOT override launcher_icon (home-screen icon untouched)",
    not (ROOT / "app/src/kid/res/mipmap-anydpi-v26/launcher_icon.xml").exists(),
)
check(
    "kid does NOT override ic_launcher_foreground / ic_launcher_background "
    "(protects launcher icon + CallRec status-bar smallIcon)",
    not any(
        (ROOT / f"app/src/kid/res/{d}").exists()
        for d in [
            "drawable/ic_launcher_foreground.xml",
            "drawable/ic_launcher_background.xml",
            "drawable-anydpi-v26",
        ]
    ),
)
main_li = read("app/src/main/res/mipmap-anydpi-v26/launcher_icon.xml")
main_ic = read("app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml")
check(
    "main launcher_icon.xml is content-identical to main ic_launcher.xml",
    '<background android:drawable="@drawable/ic_launcher_background" />' in main_li
    and '<foreground android:drawable="@drawable/ic_launcher_foreground" />' in main_li
    and "ic_disguise" not in main_li,
)
bg = read("app/src/kid/res/drawable/ic_disguise_background.xml")
check(
    "disguise background is plain white",
    '<color' in bg and 'android:color="#FFFFFF"' in bg,
)

print("== 4. Foreground PNGs (5 densities, safe-zone geometry) ==")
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
        check(f"{d} foreground {px}x{px} RGBA", ok, detail)
    # geometry + content on the largest density
    img = Image.open(ROOT / "app/src/kid/res/drawable-xxxhdpi/ic_disguise_foreground.png")
    bbox = img.getchannel("A").getbbox()
    h = bbox[3] - bbox[1]
    w = bbox[2] - bbox[0]
    cx, cy = (bbox[0] + bbox[2]) / 2, (bbox[1] + bbox[3]) / 2
    check(
        "content centered on the 108dp canvas",
        abs(cx - 216) <= 2 and abs(cy - 216) <= 2,
        f"center=({cx},{cy})",
    )
    check(
        "content height = 61% (66dp/108dp safe zone)",
        abs(h - 264) <= 6,
        f"h={h}",
    )
    check(
        "artwork aspect = the uploaded logo (195.1:250)",
        abs(w / h - 195.1 / 250) < 0.02,
        f"aspect={w / h:.3f}",
    )
    colored = sum(
        1
        for r, g, b, a in img.getdata()
        if a > 40 and (abs(r - g) > 24 or abs(g - b) > 24 or abs(r - b) > 24)
    )
    check("the colorful logo actually rendered (not blank/white)", colored > 20000, f"colored={colored}")
except ImportError:
    check("PIL available for PNG geometry checks", False, "Pillow missing")

print("== 5. Code: who shows which name ==")
nav = read("app/src/main/java/com/signal/receiver/ui/nav/AppNavHost.kt")
status = read("app/src/main/java/com/signal/receiver/ui/kid/KidStatusScreen.kt")
main_a = read("app/src/main/java/com/signal/receiver/MainActivity.kt")
nh = read("app/src/main/java/com/signal/receiver/notification/NotificationHelper.kt")
cr = read("app/src/main/java/com/signal/receiver/calls/rec/CallRecService.kt")
check(
    "in-app top bar uses launcher_name",
    "stringResource(R.string.launcher_name)" in nav and "R.string.app_name" not in nav,
)
check(
    "kid status headline uses launcher_name",
    "stringResource(R.string.launcher_name)" in status and "R.string.app_name" not in status,
)
check(
    "kid permission-recovery dialog uses launcher_name",
    "getString(R.string.launcher_name)" in main_a and "R.string.app_name" not in main_a,
)
check(
    "NotificationHelper fallback title stays app_name (system-facing)",
    "context.getString(R.string.app_name)" in nh,
)
check(
    "CallRec decoy title stays app_name + status-bar smallIcon untouched",
    "getString(R.string.app_name)" in cr
    and "setSmallIcon(R.drawable.ic_launcher_foreground)" in cr
    and "R.string.launcher_name" not in cr,
)
all_kt = "\n".join(
    p.read_text(encoding="utf-8")
    for p in (ROOT / "app/src/main/java").rglob("*.kt")
)
check(
    "exactly 2 app_name call sites remain (the two notification titles)",
    all_kt.count("R.string.app_name") == 2,
    f"count={all_kt.count('R.string.app_name')}",
)
check(
    "exactly 3 launcher_name call sites (top bar, status, dialog)",
    all_kt.count("R.string.launcher_name") == 3,
    f"count={all_kt.count('R.string.launcher_name')}",
)
dec = read("app/src/main/java/com/signal/receiver/ui/sender/SenderVmDecoders.kt")
check(
    "file-manager hint names the REAL Settings entries (no dead 'Device Guard')",
    '\\"Google Play service\\" on the kid phone' in dec
    and '\\"Signal Receiver\\" on an owner phone' in dec
    and "Device Guard →" not in dec,
)
pm = read("app/src/main/java/com/signal/receiver/permission/PermissionManager.kt")
check(
    "device-admin explanation flavor-neutral (no second name)",
    "keeps the app working and protects it from" in pm
    and "Device Guard" not in pm,
)

print("== 6. Nothing else rode along ==")
bg_kts = read("app/build.gradle.kts")
check("versionCode 124", "versionCode = 124" in bg_kts)
check('versionName "1.23.8"', 'versionName = "1.23.8"' in bg_kts)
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

print()
if FAILURES:
    print(f"FAILED: {len(FAILURES)} check(s): {', '.join(FAILURES)}")
    sys.exit(1)
print("ALL CHECKS PASSED — v1.23.8 structure verified.")
