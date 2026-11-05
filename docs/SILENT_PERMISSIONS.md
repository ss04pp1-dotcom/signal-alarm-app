# Silent permission setup (v1.23.1 — "bot removed, chain on every entry")

Owner requests: v1.22.35 *"akdom letest sdk te update koro"* (build for
the newest Android, no-PC install) and v1.23.0 *"automatic allow korar
oi system bad diye deu"* (the auto-grant BOT is GONE). The rule that
remains is the standing v1.22.34 one: hand-give ONLY what the app
cannot take by itself (*"ja nijei neuya jabe na shudhu sei gulo hate
dibo"*). This page is the honest map of what each layer can and cannot
do (Android's security model draws the lines; we work exactly along
them).

---

## Layer 1 — latest target + the chained auto-setup (v1.23.0: NO bot)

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
- **`local_network` step (optional)** — Android 17 locks LAN
  sockets behind the `ACCESS_LOCAL_NETWORK` runtime permission for
  target-37 apps. Without it realtime still works — just through the
  STUN/TURN relay instead of Wi-Fi-direct.

**v1.23.0 — what changed**: the accessibility service no longer presses
ANY prompt by itself. The bot files (`AutoGrantBot` / `AutoGrantPolicy`)
are deleted; the ScreenshotService keeps only its capture + screen-
control duties. The native permission chain SURVIVES as the RUN
AUTOMATIC SETUP button on the kid Setup screen (plus the hidden 7-tap):
it asks every missing permission in order with ZERO navigation between
steps — runtime popups appear one after another (the holder taps Allow
on each), and wherever Android only allows a Settings page
(accessibility, battery, device admin, overlay, notification access,
usage, all files) the chain opens the exact page; flip the toggle,
press BACK, and the next ask fires the moment the Setup screen is on
top again. A refusal parks the chain quietly for the session; the
button always re-arms it.

**v1.23.1 — where it runs now** (owner request: "permission home SCREEN
e dhokar shathey shathey automatic ashte thakbe, akdom shob… kono vabei
app e dhukle setup screen ashbe na"): the kid app NEVER auto-opens the
Setup screen on entry — it always opens on the decoy Home, and the
chain fires BY ITSELF over that Home screen on every entry while a
critical permission is still missing.

**v1.23.2 — popups on Home, walks on the Setup screen** (owner field
report 2026-11-01: "popup na eshe Settings e niye jachhe" + "lal gol
dewa button remove kore dew, shobuj gol dewa button i oi rokom kaj
korbe"): over the HOME screen the chain now fires POPUPS AND SYSTEM
DIALOGS ONLY — the runtime permission dialogs, then the
battery-exemption and device-admin dialogs, one after another. It NEVER
opens a Settings page from Home (the v1.23.1 order asked the
accessibility seed FIRST, so entering the app yanked the holder into
Settings before a single popup — the exact field report this fixes):
the moment the next missing step is a Settings walk the chain parks
quietly. The Settings walks run on the Setup screen, opened ONLY by the
red SHIELD FAB on the Home screen (bottom-right; the big amber RUN
AUTOMATIC SETUP button is removed — the shield inherited its job), and
the shield disappears for good once every permission is granted
("khuje pauya jabe na").

**v1.23.3 — the OK/Pending rows flip the instant a grant lands** (owner
field report 2026-11-01: "permission dile shathey shathey ok hoy na,
pending thake — pore grant chap dile ok hoy"): the Setup screen's
status rows are fed by `HomeViewModel.refresh()`, which used to run its
network housekeeping BEFORE writing the permission state — the FCM
token check can sit on a 10 s fetch and the Firestore presence ping is
a network write (seconds online, an unbounded hang offline), so a
just-granted permission kept showing **Pending** until some later
refresh happened to complete after the network, which looked exactly
like "press Grant again or it doesn't register". The state write now
comes FIRST — every permission check it reads is a fast local call
(`checkSelfPermission` / `Settings.Secure` / system managers), so the
row flips within milliseconds of the Allow tap — and the network calls
follow after, bounded by a 15 s timeout so a flaky network can never
stack up hung refresh coroutines. No ask order, chain step, dialog or
walk changed — this is purely the UI's reaction time.

What the chain asks at runtime (v1.23.0 also adds `READ_PHONE_STATE`
to the calls & SMS group for the call recorder's telephony watcher):

- `ACCESS_FINE/COARSE_LOCATION` (then the "Allow all the time" option or
  the app-details walk for background),
- `CAMERA`, `RECORD_AUDIO`,
- `READ_SMS`, `READ_CALL_LOG`, `READ_PHONE_STATE`,
- `ACCESS_LOCAL_NETWORK` (Android 16+; optional step),
- `READ_EXTERNAL_STORAGE` (Android 10-12 path; 13+ falls to the
  All-files walk),
- battery exemption + device admin dialogs (Allow / Activate),
- overlay / notification access / usage access / full-screen intent
  Settings walks,
- EMUI autostart visit + DND (optional, best-effort).

**Updating the existing Android 10 kid phone is safe**: grants survive
a targetSdk bump, `onboardingDone` persists in app data — everything
already granted self-skips, so an update never re-asks what holds.

## Layer 2 — the EVERY-ENTRY chain (v1.23.1: fires over the Home screen)

The old one-shot install gate (`perm_chain_armed`) is REMOVED. While a
critical permission is still missing, the chain self-fires on EVERY
entry into the kid home screen — each app open pops the missing asks
over the decoy Home (exactly like the owner's screenshot of the mic
dialog over the app). A single refusal (Deny, or a Settings page left
without granting) parks the chain for the rest of the process, so
nobody is nagged in a loop; the next app open after a process restart
fires it again. **Re-arming on demand** (owner only): the big RUN
AUTOMATIC SETUP button on the Home screen — it opens the Setup screen
AND restarts the asks (clearing any session halt) — or the hidden 7
quick taps on the decoy title ("Islamic Life" home tab, within ~3.5 s):
no ripple, no toast; the chain silently re-runs whatever is still
missing.

What the parent actually does during a run (v1.23.0: no bot —
the parent taps Allow on each popup the chain fires; the "automatic"
part is the chaining itself, zero navigation between steps):

| Android | Hand steps |
|---|---|
| 10–12 (e.g. EMUI CLK-LX2) | ① flip the accessibility seed toggle (~10 s) ② tap Allow on each popup / toggle each Settings page the chain opens |
| 13–17 (incl. 16/17) | ① ⋮ **Allow restricted settings** (App Info → ⋮ → confirm PIN) ② flip the accessibility seed toggle + its consent Allow ③ tap Allow on each popup / toggle each Settings page |

The ① step exists because Android 13+ blocks "restricted" permissions
(Accessibility, Notification access, Device admin) for sideloaded apps
until that one-time ⋮ unlock — and **no app can take that tap itself**:
it can ask for the holder's PIN, and nothing exists before the
accessibility seed. The chain opens App Info and advances when the
parent returns (`manualAdvance` — no API can read the lock state);
onboarding card 0.25 documents the exact path, including the "trigger
the notice first" fallback some ROMs need. On Android < 13 the step
self-skips.

Total parent time on a new Android 14–17 phone: **~5–8 minutes**, all
of it tapping Allow / flipping toggles the chain walks you through,
zero PC.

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
  (v1.23.9: "Google Play service" on every system surface, including the
  Accessibility and Notification access rows; "Islamic Life" only in the
  launcher/recents), and EMUI autostart for
  background survival. A Settings **App Lock** (EMUI supports it) closes
  the last easy door.
- FLAG_SECURE screens always capture as black — by OS design.
