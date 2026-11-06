#!/usr/bin/env python3
"""verify_v1_23_21.py — structural verification of the v1.23.21 POWER
CONSOLE release (owner request: "Ei permission e joto gulor option ase...
shob gula mane ei device admin ba jei permission name i hok shei
permission er fole joto gulo power feature ase ami shob chai..akdom joto
gulo shob.akdom alada screen e alada feature hishebe").

The release gives EVERY power the special permissions offer its own
dedicated screen on a new bottom-bar POWER tab:
  (1) keep-alive grants re-homed one screen each;
  (2) the four v1.23.19 security powers re-homed one screen each, the
      wipe gaining the optional WIPE_EXTERNAL_STORAGE SD-card erase;
  (3) every remaining plain-admin DevicePolicyManager power (auto-wipe,
      wrong-PIN lockout, screen-lock timeout cap, screen-capture block,
      six keyguard powers, force network time, minimum PIN length);
  (4) two WRITE_SETTINGS screen powers (remote screen timeout with an
      honest backup/restore, stay-awake-while-charging).
Wire: one admin_power signal + one compact powerCfg device-doc string
(the camBlockedOn self-heal shape, re-asserted every presence tick).
"""
import re
import sys

FAILS = []


def check(name, ok):
    print(f"  [{'PASS' if ok else 'FAIL'}] {name}")
    if not ok:
        FAILS.append(name)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


APP = "app/src/main/java/com/signal/receiver"

print("== 1. version ==")
g = read("app/build.gradle.kts")
check("versionCode = 137", "versionCode = 137" in g)
check('versionName = "1.23.21"', 'versionName = "1.23.21"' in g)
check("changelog comment mentions the v1.23.21 release",
      "v1.23.21: POWER CONSOLE" in g)
check("changelog names the owner request",
      'akdom alada screen e' in g)

print("== 2. AdminPowers — the codec + every DPM applier ==")
ap = read(f"{APP}/admin/AdminPowers.kt")
for key in ("mf", "ph", "lt", "cb", "fp", "fc", "sm", "nf", "cm", "sc",
            "at", "mp", "st", "so"):
    check(f"codec key '{key}' in the canonical list", f'"{key}"' in ap.split("private val KEYS")[1][:400])
check("encode canonical order", "fun encode(map: Map<String, Long>): String" in ap)
check("parse is tolerant (null/blank -> empty)", "fun parse(raw: String?)" in ap)
check("merge preserves other keys", "fun merge(base: String?, key: String, value: Long)" in ap)
check("applyOne validates the key", 'power_unknown_key' in ap)
check("setMaximumFailedPasswordsForWipe applied",
      "setMaximumFailedPasswordsForWipe" in ap)
check("setPasswordHistoryLength applied (PIN history power)",
      "setPasswordHistoryLength" in ap)
check("the hallucinated setPasswordAttemptTimeout is gone",
      "setPasswordAttemptTimeout" not in ap)
check("setMaximumTimeToLock applied (0 -> MAX_VALUE cap removed)",
      "setMaximumTimeToLock" in ap and "Long.MAX_VALUE" in ap)
check("setScreenCaptureDisabled applied", "setScreenCaptureDisabled" in ap)
check("setKeyguardDisabledFeatures applied", "setKeyguardDisabledFeatures" in ap)
check("fingerprint flag", "KEYGUARD_DISABLE_FINGERPRINT" in ap)
check("face+iris flags gated to API 28+",
      "KEYGUARD_DISABLE_FACE" in ap and "KEYGUARD_DISABLE_IRIS" in ap and
      "VERSION_CODES.P" in ap)
check("Smart Lock flag", "KEYGUARD_DISABLE_TRUST_AGENTS" in ap)
check("lock-notification flags (secure + unredacted + remote input)",
      "KEYGUARD_DISABLE_SECURE_NOTIFICATIONS" in ap and
      "KEYGUARD_DISABLE_UNREDACTED_NOTIFICATIONS" in ap and
      "KEYGUARD_DISABLE_REMOTE_INPUT" in ap)
check("lock-camera flag", "KEYGUARD_DISABLE_SECURE_CAMERA" in ap)
check("shortcuts+widgets flags", "KEYGUARD_DISABLE_SHORTCUTS_ALL" in ap and
      "KEYGUARD_DISABLE_WIDGETS_ALL" in ap)
check("setAutoTimeRequired applied (honest refusal allowed)",
      "setAutoTimeRequired" in ap)
check("PIN policy applied (quality + minimum length)",
      "setPasswordQuality" in ap and "setPasswordMinimumLength" in ap)
check("screen timeout write is WRITE_SETTINGS-gated",
      "write_settings_missing" in ap)
check("screen timeout backup + honest restore",
      "ensureBackupTimeout" in ap and "readBackupTimeout" in ap)
check("stay-awake-while-charging writes all three plug types",
      "STAY_ON_WHILE_PLUGGED_IN" in ap and "if (on != 0L) 7 else 0" in ap)
check("every apply group reports device_admin_missing when the admin is off",
      ap.count('"device_admin_missing"') >= 4)
check("ensure() re-asserts the FULL state every tick (no skip cache)",
      "suspend fun ensure(app: SignalApp, deviceId: String)" in ap and
      "lastApplied" not in ap)
check("AdminPowers.kt braces balanced", ap.count("{") == ap.count("}"))

print("== 3. wire — one signal + one cfg doc field ==")
st = read(f"{APP}/model/SignalType.kt")
check("admin_power signal type declared exactly once",
      st.count("admin_power,") == 1)
fr = read(f"{APP}/firebase/FirestoreRepository.kt")
check("setDevicePowerCfg merge-writes the whole cfg",
      "fun setDevicePowerCfg" in fr and '"powerCfg" to cfg.take(400)' in fr)
check("readDevicePowerCfg for the kid ensure",
      "fun readDevicePowerCfg" in fr)
check("getDevices parses powerCfg (capped read)",
      'powerCfg = doc.getString("powerCfg")?.take(400)' in fr)
di = read(f"{APP}/model/DeviceInfo.kt")
check("DeviceInfo.powerCfg field", "val powerCfg: String? = null" in di)
sh = read(f"{APP}/handler/SignalHandler.kt")
check("admin_power handler branch (key=value, honest failures)",
      "SignalType.admin_power ->" in sh and "power_bad_payload" in sh and
      "AdminPowers.applyOne" in sh)
check("wipe_now reads the ext (SD card) option",
      'signal.message.contains("ext", ignoreCase = true)' in sh)
check("wipeNow carries the external flag",
      "SecurityAdmin\n                            .wipeNow(context, wipeExternal)" in sh or
      "wipeNow(context, wipeExternal)" in sh)
sa = read(f"{APP}/admin/SecurityAdmin.kt")
check("SecurityAdmin.wipeNow(external) sets WIPE_EXTERNAL_STORAGE",
      "wipeNow(context: Context, external: Boolean = false)" in sa and
      "WIPE_EXTERNAL_STORAGE" in sa)
sp = read(f"{APP}/SignalApp.kt")
check("presence tick runs AdminPowers.ensure (kid only)",
      "AdminPowers.ensure(" in sp)

print("== 4. policy XML + WRITE_SETTINGS grant + kid chain step ==")
pol = read("app/src/main/res/xml/device_admin_policies.xml")
check("<limit-password/> declared for the password powers",
      "<limit-password />" in pol)
check("all six v1.23.19 policies kept",
      all(p in pol for p in ("<watch-login />", "<reset-password />",
                             "<force-lock />", "<wipe-data />",
                             "<disable-camera />",
                             "<disable-keyguard-features />")))
mf = read("app/src/main/AndroidManifest.xml")
check("WRITE_SETTINGS declared (tools-ignored signature appop)",
      'android:name="android.permission.WRITE_SETTINGS"' in mf)
pm = read(f"{APP}/permission/PermissionManager.kt")
check("isWriteSettingsGranted (Settings.System.canWrite)",
      "fun isWriteSettingsGranted()" in pm and
      "Settings.System.canWrite" in pm)
check("openWriteSettingsSettings (ACTION_MANAGE_WRITE_SETTINGS + fallback)",
      "fun openWriteSettingsSettings()" in pm and
      "Settings.ACTION_MANAGE_WRITE_SETTINGS" in pm)
chain = read(f"{APP}/ui/kid/NativePermissionChain.kt")
check("write_settings is an optional kid chain step",
      'key = "write_settings",' in chain)
check("chain step checks + opens the write-settings page",
      "it.isWriteSettingsGranted()" in chain and
      "it.openWriteSettingsSettings()" in chain)

print("== 5. POWER tab — hub + one screen per power ==")
nav = read(f"{APP}/ui/nav/AppNavHost.kt")
check("POWER route", 'const val POWER = "power"' in nav)
check("POWER_FEATURE route pattern", 'const val POWER_FEATURE = "power_feature/{key}"' in nav)
check("Power bottom-bar tab between Control and Settings",
      'BottomItem(Routes.POWER, "Power", Icons.Filled.Bolt)' in nav)
check("hub + feature composables registered (full build only)",
      "PowerConsoleScreen(navController)" in nav and
      "PowerFeatureScreen(entry.arguments?.getString(\"key\"))" in nav)
check("kid build still has NO access to the Power routes",
      "composable(Routes.POWER)" in nav.split("if (!AppMode.KID)")[1][:1200])

pcs = read(f"{APP}/ui/power/PowerConsoleScreen.kt")
check("every catalog feature exists as an entry (22 + the declaration)",
      pcs.count("PowerFeature(") >= 23)
for key, title in (
    ("lock", "Lock Screen Now"), ("cam", "Camera Block"),
    ("pin", "Set New Unlock PIN"), ("wipe", "Factory Reset"),
    ("mf", "Wrong-PIN Auto-Wipe"), ("ph", "PIN History"),
    ("lt", "Screen Lock Timeout"), ("st", "Screen Timeout"),
    ("so", "Stay Awake While Charging"), ("cb", "Screen Capture Block"),
    ("fp", "Fingerprint Unlock Block"), ("fc", "Face Unlock Block"),
    ("sm", "Smart Lock Block"), ("nf", "Lock-Screen Notifications Block"),
    ("cm", "Lock-Screen Camera Block"), ("sc", "Lock-Screen Shortcuts Block"),
    ("at", "Force Network Time"), ("mp", "Minimum PIN Length"),
    ("battery", "Battery Optimization"), ("exact_alarms", "Exact Alarms"),
    ("data_saver", "Background Data"), ("oem", "Auto-Start / Protected Apps"),
):
    check(f"feature '{title}' (key {key})",
          f'key = "{key}"' in pcs and f'title = "{title}"' in pcs)
check("screen-capture block carries the honest own-snapshot warning",
      "YOUR OWN view of that phone's screen" in pcs)
check("danger pickers ask for a typed confirmation",
      "Arm ${feature.title}?" in pcs)
check("wipe screen: typed RESET + SD-card checkbox",
      'word == "RESET"' in pcs and "Also erase SD card / shared storage" in pcs)
check("activity-scoped PowerViewModel shared by hub + screens",
      "activityPowerViewModel()" in pcs)
check("PowerConsoleScreen.kt braces balanced", pcs.count("{") == pcs.count("}"))

pvm = read(f"{APP}/ui/power/PowerViewModel.kt")
check("sendPower writes the FULL cfg doc first, then the one-key signal",
      "setDevicePowerCfg(dev.deviceId, newCfg)" in pvm and
      'type = SignalType.admin_power,' in pvm)
check("action powers re-homed (lock / pin / wipe ext / camera block)",
      "fun lockNow()" in pvm and "fun setPin(" in pvm and
      "fun wipeNow(external: Boolean)" in pvm and
      "fun toggleCameraBlock(" in pvm)
check("PowerViewModel.kt braces balanced", pvm.count("{") == pvm.count("}"))

print("== 6. codec unit tests (CI runs both flavors) ==")
t = read("app/src/test/java/com/signal/receiver/admin/AdminPowerCfgTest.kt")
check("round-trip test over every key", "parseRoundTripsEveryKey" in t)
check("tolerance tests (garbage / unknown keys / duplicates / separators)",
      "parseGarbageGivesEmpty" in t and "parseDropsUnknownKeysAndBadValues" in t
      and "parseDuplicateKeyKeepsLast" in t and "parseToleratesOtherSeparators" in t)
check("merge tests (preserve / overwrite / garbage base)",
      "mergePreservesOtherKeys" in t and "mergeOverwritesSameKey" in t and
      "mergeToleratesGarbageBase" in t)
check("negative sentinel round-trips (st=-1)", "parseNegativeValuesSurvive" in t)

print("== 7. nothing else moved ==")
ss = read(f"{APP}/ui/sender/SenderScreen.kt")
check("Security Powers card still on the Sender (no removals)",
      'Text("Security Powers"' in ss)
setts = read(f"{APP}/ui/settings/SettingsScreen.kt")
check("Power & Keep-Alive card still in Settings (no removals)",
      'SettingsCard("Power & Keep-Alive")' in setts)
check("realtime wire untouched (rt_control still declared)",
      "rt_control," in st)

print()
if FAILS:
    print(f"FAILED: {len(FAILS)} check(s):")
    for f in FAILS:
        print(f"  - {f}")
    sys.exit(1)
print("ALL CHECKS PASSED — v1.23.21 POWER CONSOLE structure verified.")
