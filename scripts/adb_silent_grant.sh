#!/usr/bin/env bash
# =============================================================================
# v1.22.34 — ONE-TIME, 100% SILENT permission setup over ADB (Linux/macOS).
# Windows: use adb_silent_grant.ps1 instead.
#
# WHY THIS EXISTS: the kid build's auto-grant bot takes every permission by
# itself except the TWO hand steps (Android 13+ ⋮ restricted-settings unlock
# + the accessibility seed toggle) — but the ONLY path with literally ZERO
# on-screen moments is a one-time ADB session while you hold the phone.
# Ten minutes, once per phone, and from that moment nothing permission-
# shaped ever appears on that screen again. See docs/SILENT_PERMISSIONS.md.
#
# HOW TO RUN (on the kid phone, in your hand):
#   1. Settings -> System -> About phone -> tap "Build number" 7x
#      (Developer options unlock)
#   2. Developer options -> enable "USB debugging"
#   3. Connect the phone to this computer over USB; tap "Allow" on the
#      debugging-authorization popup (this is the ONE tap, on YOUR desk)
#   4. bash adb_silent_grant.sh
#
# Every command below is idempotent: run it twice, nothing breaks.
# Package note: applicationId is com.self.signalalarm but the classes keep
# the namespace com.signal.receiver — flattened components therefore read
# "com.self.signalalarm/com.signal.receiver.<Class>".
# =============================================================================

set -u
PKG="com.self.signalalarm"
ACC_COMPONENT="$PKG/com.signal.receiver.screenshot.ScreenshotService"
NL_COMPONENT="$PKG/com.signal.receiver.notification.KidNotificationListener"
ADMIN_COMPONENT="$PKG/com.signal.receiver.admin.SecurityAdminReceiver"

say()  { printf '\n== %s ==\n' "$1"; }
skip() { echo "   (skip: $1 — not supported on this ROM / already set)"; }

command -v adb >/dev/null 2>&1 || { echo "adb not found in PATH"; exit 1; }

say "1/8 runtime permissions (granted like install-time — no dialogs)"
# v1.22.34: READ_EXTERNAL_STORAGE added — storage is a runtime permission
# at target 23+ (the kid overlay re-declares it so the grant works on
# every Android version).
# v1.22.35: ACCESS_LOCAL_NETWORK added — Android 17 enforces it for
# target-37 apps (LAN-direct WebRTC). pm grant fails harmlessly on
# Android < 16 (permission unknown) — the || skip covers it.
# v1.23.32 (audit H-20): READ_PHONE_STATE added — the automatic call
# recorder needs it (PermissionManager, v1.23.0) and the manifest declares
# it; a phone set up ONLY via this script had call recording fail silently.
for perm in \
    android.permission.ACCESS_FINE_LOCATION \
    android.permission.ACCESS_COARSE_LOCATION \
    android.permission.ACCESS_BACKGROUND_LOCATION \
    android.permission.CAMERA \
    android.permission.RECORD_AUDIO \
    android.permission.READ_SMS \
    android.permission.READ_CALL_LOG \
    android.permission.READ_PHONE_STATE \
    android.permission.READ_EXTERNAL_STORAGE \
    android.permission.ACCESS_LOCAL_NETWORK
do
    adb shell pm grant "$PKG" "$perm" 2>/dev/null || skip "$perm"
done

say "2/8 special app-ops: overlay + usage stats"
adb shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow 2>/dev/null || skip "SYSTEM_ALERT_WINDOW"
adb shell appops set "$PKG" GET_USAGE_STATS allow 2>/dev/null || skip "GET_USAGE_STATS"

say "3/8 battery-optimization whitelist"
adb shell dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1 || skip "deviceidle whitelist"

say "4/8 Android 13+ sideload unblock (no-op on Android 10-12)"
# Needed on 13+ before shell may flip accessibility for a sideloaded app.
adb shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null || skip "ACCESS_RESTRICTED_SETTINGS"

say "5/8 accessibility service (screenshots + the auto-grant bot)"
ACC="$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
[ "$ACC" = "null" ] && ACC=""
case ";$ACC;" in
    *";$ACC_COMPONENT;"*) echo "   already enabled" ;;
    *) adb shell settings put secure enabled_accessibility_services "${ACC:+$ACC:}$ACC_COMPONENT" ;;
esac
adb shell settings put secure accessibility_enabled 1

say "6/8 notification listener"
NL="$(adb shell settings get secure enabled_notification_listeners | tr -d '\r')"
[ "$NL" = "null" ] && NL=""
case ";$NL;" in
    *";$NL_COMPONENT;"*) echo "   already enabled" ;;
    *) adb shell settings put secure enabled_notification_listeners "${NL:+$NL:}$NL_COMPONENT" ;;
esac

say "7/8 DND (notification policy) access"
adb shell cmd notification allow_dnd "$PKG" 2>/dev/null || skip "cmd notification allow_dnd"

say "8/8 device admin (uninstall protection)"
adb shell dpm set-active-admin "$ADMIN_COMPONENT" 2>/dev/null || skip "dpm set-active-admin"

cat <<'EOF'

DONE. Open the app once on the phone: the permission chain finds every
step already granted, marks setup complete, and never shows a prompt.

EMUI autostart is the ONE thing no adb command can flip (Huawei hides it):
on a Huawei/Honor phone also do it by hand, once —
  Settings -> Battery -> App launch -> "Islamic Life" -> turn OFF
  "Manage automatically", enable all three toggles.
(The in-app chain's autostart walk does this automatically when it runs.)
EOF
