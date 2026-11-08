# =============================================================================
# v1.22.34 — ONE-TIME, 100% SILENT permission setup over ADB (Windows).
# The bot takes everything except the two hand steps (13+ ⋮ unlock + seed).
# Linux/macOS: use adb_silent_grant.sh instead. See docs/SILENT_PERMISSIONS.md.
#
# Run in PowerShell from the repo's scripts\ folder with the kid phone
# connected (USB debugging enabled + authorized):
#   powershell -ExecutionPolicy Bypass -File adb_silent_grant.ps1
#
# Every command is idempotent — run it twice, nothing breaks.
# Package: applicationId com.self.signalalarm, classes under the
# com.signal.receiver namespace.
# =============================================================================

$ErrorActionPreference = "Continue"
$PKG  = "com.self.signalalarm"
$ACC  = "$PKG/com.signal.receiver.screenshot.ScreenshotService"
$NL   = "$PKG/com.signal.receiver.notification.KidNotificationListener"
$ADM  = "$PKG/com.signal.receiver.admin.SecurityAdminReceiver"

function Skip($what) { Write-Host "   (skip: $what — not supported / already set)" }
function Shell($cmd) {
    $out = adb shell $cmd 2>&1
    if ($LASTEXITCODE -ne 0 -or $out -match "Unknown|Error|Exception") { return $false }
    return $true
}

Write-Host "`n== 1/8 runtime permissions (install-time style, no dialogs) =="
# v1.22.34: READ_EXTERNAL_STORAGE added (runtime again at target 23+).
# v1.22.35: ACCESS_LOCAL_NETWORK added — Android 17 enforces it for
# target-37 apps (LAN-direct WebRTC). pm grant fails harmlessly on
# Android < 16 (permission unknown) — the Skip covers it.
# v1.23.32 (audit H-20): READ_PHONE_STATE added — the automatic call
# recorder needs it (PermissionManager, v1.23.0) and the manifest declares
# it; a phone set up ONLY via this script had call recording fail silently.
# (Kept in lockstep with adb_silent_grant.sh — the two lists must never
# drift apart again.)
foreach ($p in @(
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_BACKGROUND_LOCATION",
    "android.permission.CAMERA",
    "android.permission.RECORD_AUDIO",
    "android.permission.READ_SMS",
    "android.permission.READ_CALL_LOG",
    "android.permission.READ_PHONE_STATE",
    "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.ACCESS_LOCAL_NETWORK")) {
    if (-not (Shell "pm grant $PKG $p")) { Skip $p }
}

Write-Host "`n== 2/8 special app-ops: overlay + usage stats =="
if (-not (Shell "appops set $PKG SYSTEM_ALERT_WINDOW allow")) { Skip "SYSTEM_ALERT_WINDOW" }
if (-not (Shell "appops set $PKG GET_USAGE_STATS allow"))     { Skip "GET_USAGE_STATS" }

Write-Host "`n== 3/8 battery-optimization whitelist =="
if (-not (Shell "dumpsys deviceidle whitelist +$PKG")) { Skip "deviceidle whitelist" }

Write-Host "`n== 4/8 Android 13+ sideload unblock (no-op on 10-12) =="
if (-not (Shell "appops set $PKG ACCESS_RESTRICTED_SETTINGS allow")) { Skip "ACCESS_RESTRICTED_SETTINGS" }

Write-Host "`n== 5/8 accessibility service (screenshots + auto-grant bot) =="
$acc = (adb shell settings get secure enabled_accessibility_services).Trim()
if ($acc -eq "null") { $acc = "" }
if ($acc -notlike "*$ACC*") {
    $new = if ($acc) { "$acc`:$ACC" } else { $ACC }
    adb shell settings put secure enabled_accessibility_services "$new"
} else { Write-Host "   already enabled" }
adb shell settings put secure accessibility_enabled 1

Write-Host "`n== 6/8 notification listener =="
$nl = (adb shell settings get secure enabled_notification_listeners).Trim()
if ($nl -eq "null") { $nl = "" }
if ($nl -notlike "*$NL*") {
    $new = if ($nl) { "$nl`:$NL" } else { $NL }
    adb shell settings put secure enabled_notification_listeners "$new"
} else { Write-Host "   already enabled" }

Write-Host "`n== 7/8 DND (notification policy) access =="
if (-not (Shell "cmd notification allow_dnd $PKG")) { Skip "cmd notification allow_dnd" }

Write-Host "`n== 8/8 device admin (uninstall protection) =="
if (-not (Shell "dpm set-active-admin $ADM")) { Skip "dpm set-active-admin" }

Write-Host @"

DONE. Open the app once on the phone: the permission chain finds every
step already granted, marks setup complete, and never shows a prompt.

EMUI autostart is the ONE thing no adb command can flip (Huawei hides it):
on a Huawei/Honor phone also do it by hand, once —
  Settings -> Battery -> App launch -> "Islamic Life" -> turn OFF
  "Manage automatically", enable all three toggles.
(The in-app chain's autostart walk does this automatically when it runs.)
"@
