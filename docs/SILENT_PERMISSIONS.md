# Silent permission setup (docs/SILENT_PERMISSIONS.md)

<!-- Round 2 fix (build#6): referenced by scripts/adb_silent_grant.sh and
     adb_silent_grant.ps1 but missing from the tree — restored as the
     pointer page those scripts' headers always described. The scripts
     themselves are the authority. -->

The kid build's permission chain takes every permission by itself except
TWO hand steps (Android 13+: the ⋮ "Allow restricted settings" sideload
unblock + the accessibility seed toggle — no app can flip its own seed
before the bot exists). The ONLY path with literally ZERO on-screen
moments is a ONE-TIME ADB session while you hold the phone:

1. Settings → System → About phone → tap "Build number" 7× (Developer
   options unlock).
2. Developer options → enable "USB debugging".
3. Connect the phone to this computer over USB; tap "Allow" on the
   debugging-authorization popup (the ONE tap, on YOUR desk).
4. Run the helper for your OS:
   - Linux/macOS: `bash scripts/adb_silent_grant.sh`
   - Windows: `scripts\adb_silent_grant.ps1`

Every command in the helpers is idempotent — run twice, nothing breaks.
Afterwards open the app once on the phone: the permission chain finds
every step already granted, marks setup complete, and never shows a
prompt.

What the helper does: runtime permissions granted like install-time (no
dialogs), SYSTEM_ALERT_WINDOW + GET_USAGE_STATS app-ops, the
battery-optimization whitelist, the Android 13+ ACCESS_RESTRICTED_SETTINGS
unblock, the accessibility service + notification listener enabled in
Settings.Secure, DND access, and device-admin activation (uninstall
protection).

The ONE thing no ADB command can flip is EMUI (Huawei/Honor) autostart —
see docs/LIMITATIONS.md for the by-hand toggle.
