# Silent permission setup (v1.22.35 — "absolute-latest SDK")

Owner request: *"akdom letest sdk te update koro"* — build for the newest
Android there is, keep the no-PC install, and hand-give ONLY the
permissions the app cannot take by itself (the standing v1.22.34 rule:
*"ja nijei neuya jabe na shudhu sei gulo hate dibo"*). This page is the
honest map of what each layer can and cannot do (Android's security
model draws the lines; we work exactly along them).

---

## Layer 1 — latest target + the auto-grant bot (automatic, ~2 hand taps)

The kid flavor ships **`targetSdk = 37`** (`app/build.gradle.kts`) — the
SAME absolute-latest target as the full build (Android 17, stable June
2026; toolchain: AGP 9.4.0 / Gradle 9.8.2 / Kotlin 2.4.21 built-in):

- **37 (not 28)** → no legacy exemptions are left, and none are needed:
  every situation the old target-28 pin dodged is already carried by a
  chain step or an existing mechanism:
  - **FCM activity opens (alarm / hidden camera / DimWake)** ride the
    SYSTEM_ALERT_WINDOW background-activity-launch exemption — the
    chain's `overlay` step grants it (SAW still exempts BAL on current
    Android), and the alarm additionally fires a full-screen-intent
    notification (chain `fullscreen` step) over the lock screen;
  - **storage** is the `storage_files` step — the All-files-access
    (MANAGE_EXTERNAL_STORAGE) Settings walk on Android 11+; the plain
    READ dialog survives only as the Android 10-12 legacy path (on the
    existing Android 10 kid phone `requestLegacyExternalStorage` keeps
    the legacy model, and an UPDATE keeps every already-granted
    permission — nothing re-asks there);
  - **Android 14+ while-in-use camera/mic FGS enforcement** keeps the
    per-service `dataSync` crash-guards that already ship;
  - **exact alarms** hold via the USE_EXACT_ALARM +
    SCHEDULE_EXACT_ALARM pair, as before.
- **NEW `local_network` step (optional)** — Android 17 locks LAN
  sockets behind the `ACCESS_LOCAL_NETWORK` runtime permission for
  target-37 apps; the bot presses that dialog too. Without it realtime
  still works — just through the STUN/TURN relay instead of
  Wi-Fi-direct.

What still fires at runtime (and the v1.22.32-hardened bot — view-ID
matching, `dispatchGesture` tap fallback, 220 ms window poll — presses
every one of them):

- `ACCESS_FINE/COARSE_LOCATION` (then the "Allow all the time" option or
  the app-details walk for background),
- `CAMERA`, `RECORD_AUDIO`,
- `READ_SMS`, `READ_CALL_LOG`,
- `ACCESS_LOCAL_NETWORK` (Android 16+; new v1.22.35 step),
- `READ_EXTERNAL_STORAGE` (Android 10-12 path; 13+ falls to the
  All-files walk),
- battery exemption + device admin dialogs (Allow / Activate),
- overlay / notification access / usage access / full-screen intent
  Settings walks,
- EMUI autostart walk + DND (optional, best-effort).

**Updating the existing Android 10 kid phone is safe**: grants survive
a targetSdk bump, `onboardingDone` and the chain gate persist in
app data — nothing re-asks, nothing re-fires.

## Layer 2 — the ONE-SHOT chain (self-fires once, in the parent's hand)

The chain self-fires exactly once per install
(`SettingsStore.perm_chain_armed`, consumed on start) — the first launch
after install, i.e. while the parent holds the phone. It can never pop
system pages in front of the kid on a later launch. **Re-running later**
(owner only): 7 quick taps on the decoy title ("Islamic Life" home tab,
within ~3.5 s) — no ripple, no toast; the chain silently re-runs
whatever is still missing.

What the parent actually does during that one run:

| Android | Hand steps (nothing else) | Bot takes everything else |
|---|---|---|
| 10–12 (e.g. EMUI CLK-LX2) | flip the accessibility seed toggle (~10 s) | all dialogs + walks |
| 13–17 (incl. 16/17) | ① ⋮ **Allow restricted settings** (App Info → ⋮ → confirm PIN) ② flip the accessibility seed toggle + its consent Allow | all dialogs + walks |

The ① step exists because Android 13+ blocks "restricted" permissions
(Accessibility, Notification access, Device admin) for sideloaded apps
until that one-time ⋮ unlock — and **no app can take that tap itself**:
it can ask for the holder's PIN, and the bot does not exist before its
own accessibility seed. The chain opens App Info and advances when the
parent returns (`manualAdvance` — no API can read the lock state);
onboarding card 0.25 documents the exact path, including the "trigger
the notice first" fallback some ROMs need. On Android < 13 the step
self-skips.

Total parent time on a new Android 14–17 phone: **~5–7 minutes**, two
hand touches, zero PC.

## Layer 3 — one-time ADB (the 100% prompt-free path, optional)

If you want *literally nothing* on the screen — not even the seed
toggle — run **`scripts/adb_silent_grant.sh`** (Linux/macOS) or
**`scripts/adb_silent_grant.ps1`** (Windows) once, over USB, while you
hold the kid phone:

- runtime permissions (local network included), overlay, usage stats,
  battery whitelist, **accessibility**, notification listener, DND
  access, device admin — all granted by shell, zero dialogs;
- the only tap in the whole procedure is the "Allow USB debugging"
  authorization on YOUR desk;
- every command is idempotent; EMUI's autostart page is the one thing no
  adb command reaches (Huawei hides it) — the chain's autostart walk, or
  one manual visit to *Settings → Battery → App launch*, covers it.

This is the honest answer to "onno upay": ADB is the only channel Android
provides for granting sensitive permissions with no on-screen moment at
all. Ten minutes, once per phone.

---

## Hard limits (unchanged, documented)

- **The accessibility seed** cannot be self-granted by any app on any
  Android version (chicken-and-egg by design). Layer 3 is the only path
  that removes even that.
- **The Android 13+ restricted-settings unlock** cannot be self-granted
  either (PIN + it must precede the seed). Hence hand step ①.
- **Android 17 + Advanced Protection Mode** (opt-in, off by default):
  with APM ON, only Play-verified accessibility *tools* may hold
  accessibility — a sideloaded monitoring app is categorically
  ineligible, and APM also blocks sideloading entirely. Kid phones never
  run APM in practice; if one did, nothing below Layer 3 would work.
- **Android 17 OTP-SMS delay (target 37)**: OTP-bearing standard SMS
  becomes readable only 3 h after arrival — no app can lift it without
  becoming the default SMS assistant. See `docs/LIMITATIONS.md` §18.
- A determined holder can still open Settings and turn things off; the
  mitigations are device-admin uninstall protection, the disguised label
  ("Islamic Life" / "Device Guard Service"), and EMUI autostart for
  background survival. A Settings **App Lock** (EMUI supports it) closes
  the last easy door.
- FLAG_SECURE screens always capture as black — by OS design.
