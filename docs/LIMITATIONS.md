# Known limitations (docs/LIMITATIONS.md)

<!-- Round 2 fix (build#5): referenced by app/build.gradle.kts (the v1.22.35
     target-37 block), AlarmAudioManager.kt, CallRecService.kt and the
     adb_silent_grant scripts but missing from the tree — restored,
     consolidated from those in-repo sources. Source comments win on
     disagreement. -->

## Alarm audio (AlarmAudioManager)

- The alarm stream is forced to MAX on every alarm and restored to the
  pre-alarm level on stop (v1.23.55, the owner's rule) — the ONE sound the
  app ever forces loud; every other app sound is capped below max.
- On vendor ROMs that silently kill background services, playback may stop.
  Battery-optimization exemption + DND access reduce but do not eliminate it.
- "Force stop" from system settings kills the service; alarms cannot fire
  until the app is opened at least once again.
- If the device is powered off, no alarm can fire.

## Automatic call recorder (CallRecService)

- A long-running recording needs a foreground service on every Android
  version, and on Android 8–12 the system ALWAYS displays its notification.
  The kid build never holds POST_NOTIFICATIONS (shade dark on 13+); on the
  Android 10 kid phone the entry is a single quiet low-importance line
  carrying the DECOY app name — the same exposure ambient-audio capture has
  always had; it never names calls or recording.
- Most ROMs restrict third-party call audio: the recorder samples
  maxAmplitude for the whole call and flags digital silence in the meta
  (the owner sees an honest "empty" badge), rotating the audio source for
  the next call (and mid-call after 8 s, v1.23.11) until one carries audio.

## Target-37 / Android 17 (both flavors, v1.22.35)

- Android 17 delays OTP-bearing standard SMS by 3 h for target-37 apps —
  the kid READ_SMS monitor sees those messages 3 h late; non-OTP SMS is
  unchanged.
- LAN-direct WebRTC (both phones on one Wi-Fi) needs the
  ACCESS_LOCAL_NETWORK runtime grant (optional chain step) — without it
  realtime still connects, just via the slower STUN/TURN relay.

## Kid-flavor setup (hand steps that can never be automated)

- Android 13+: exactly TWO hand steps — ⋮ "Allow restricted settings"
  (sideload unblock) and the accessibility seed toggle. Everything else is
  bot-taken or pre-granted (see docs/SILENT_PERMISSIONS.md for the ADB
  zero-prompt path).
- EMUI (Huawei/Honor): autostart is the one toggle no ADB command can
  flip — Settings → Battery → App launch → the decoy app → manage
  manually, all three toggles on.

## Sideload + App Check

- `ENFORCE_APP_CHECK` must stay OFF (`""`) while the app is distributed as
  sideloaded GitHub-release APKs — Play Integrity only attests
  Play-distributed apps. See docs/SECURITY.md.
