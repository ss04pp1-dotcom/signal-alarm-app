# Known Limitations

This document is an honest list of what this app CANNOT guarantee. Android's
security model and the realities of mobile networking mean there is no way
to promise 100% delivery. Below is what to expect, why, and what (if anything)
you can do about it.

## 1. Force-Stop kills the alarm pipeline

**Symptom:** If the user goes to system Settings → Apps → Signal Receiver →
Force Stop, the app stops receiving FCM messages entirely. No alarm will
fire until the user opens the app at least once more.

**Why:** Android explicitly removes force-stopped apps from push delivery
until the user re-opens them. There is no API to detect or recover from this
state from inside the app — by definition, the app isn't running.

**Workaround:** Document this for the user. Do not use "Force Stop" on the
receiver device.

## 2. Power-Off = No Alarm

If the device is powered off, no software on the device can run. Alarms will
queue at FCM and may be delivered when the device boots back up — but only
within FCM's TTL (capped at 24 h by the push backends; the Worker's TTL
cron also deletes signal docs older than 26 h). After TTL expires, the
message is dropped.

## 3. Do Not Disturb (DND)

With notification policy access granted, the alarm channel's `bypassDnd =
true` flag and the `USAGE_ALARM` audio attribute will allow the alarm to
play on devices that respect the alarm stream exemption (most stock Android,
Pixel, etc.).

**However**, vendor ROMs may not respect this. On some Samsung/Huawei/Xiaomi
builds, DND silences even alarms. The app cannot override this from app
code — the user must add the app to the ROM's "exempt from DND" list
manually.

## 4. Silent Mode (ringer)

Silent mode silences `STREAM_RING` and `STREAM_NOTIFICATION`. Alarms use
`STREAM_ALARM` which is NOT affected by silent mode on stock Android. On
vendor ROMs that conflated the streams, alarms may be silent. The app
cannot override this.

## 5. Battery optimization exemption is not a silver bullet

Even with the app exempt from Android's stock "battery optimization",
vendors (Xiaomi, Huawei, Oppo, Vivo, etc.) often ship separate "auto-start"
and "background restriction" toggles. The app attempts to deep-link to the
manufacturer's settings page (see `PermissionManager.openManufacturerBackgroundSettings`),
but:

- The component names change between ROM versions.
- Some ROMs don't expose any settings page at all.
- Some ROMs silently kill foreground services anyway.

There is no programmatic way to detect whether the ROM will kill us. The
best we can do is request what the OS exposes.

## 6. FCM delivery is best-effort

Google's FCM documentation explicitly states:
- High-priority FCM messages wake the app from Doze in *most* but not all
  cases.
- If the device is in a deep Doze sleep window AND the network is metered,
  FCM may be deferred until the next maintenance window.
- If the device is offline for > FCM TTL, the message is dropped.

The push backends set the FCM TTL to 24 h (and the Worker's TTL cron
deletes signal docs after 26 h). If you need stronger guarantees, use a
server-side keep-alive or a real-time protocol (e.g. MQTT over WebSocket,
which would require the app to maintain a foreground service at all times —
the trade-off there is battery cost).

## 7. Full-Screen Intent on Android 14+

On Android 14+, the user must explicitly grant the "Display over other apps
→ Full-screen intent" permission via system settings. The app provides a
deep link to this settings page (see `PermissionManager.openFullScreenIntentSettings`).

If the user has NOT granted this permission, the alarm notification posts
with the alarm channel's high importance — heads-up notification — but the
AlarmActivity overlay will NOT show. The alarm sound still plays.

## 8. Notifications on Android 13+

If the user denies `POST_NOTIFICATIONS`, the foreground service can't post
its notification. On Android 14+, a foreground service of type `mediaPlayback`
that cannot post its notification is killed by the system within seconds.
Therefore, **if the user denies notification permission, the alarm will not
play past a few seconds**. The onboarding flow strongly recommends granting
this permission.

## 9. Alarm stream volume is a per-device setting

If the user has set the alarm stream volume to 0 in system settings, no
sound will play. The app does NOT raise the alarm volume to maximum
silently — that would override the user's explicit choice. The app only
raises it from 0 to ~1/3 of max on the first alarm (so an alarm on a device
the user has never configured still produces some audible output).

For the app to use the alarm stream reliably, the user should verify the
alarm volume in Settings → Sound → Alarms.

## 10. SNOOZE uses `setExactAndAllowWhileIdle`

On API 31+ the app uses `USE_EXACT_ALARM` (granted at install, normal
permission). On API 33+, the `USE_EXACT_ALARM` permission is reserved for
apps whose core function is alarms (clock apps). For non-alarm apps, the
alternative is `SCHEDULE_EXACT_ALARM` which requires the user to grant
special access. The manifest declares both; the OS picks the one that
applies to your app's category.

If neither is granted, the snooze may be deferred under Doze.

## 11. Reboot does not auto-fire pending alarms

If a signal arrives just before the device reboots, and FCM hasn't yet
delivered it, that signal is lost (the FCM TTL may expire while the device
is off).

If an alarm was already firing when the device was rebooted, the alarm
stops (the foreground service is killed by the reboot). The app does NOT
auto-restart the alarm on boot — that would be incorrect behavior in the
case the user had already dismissed it. The user must send another signal
if needed.

The `BootReceiver` only re-publishes the FCM token to Firestore; it does
NOT trigger any alarm.

## 12. Duplicate FCM delivery

FCM occasionally delivers the same message twice (e.g. under retry paths).
The app de-duplicates within a 30-minute window (see `ProcessedSignalsStore`)
AND — since v1.21.4 — every delivery path (FCM, fallback listener, catch-up)
skips signals already in a terminal state (`delivered` / `failed` /
`stopped` / `expired`), so a successfully executed command can no longer
re-fire after the dedupe window expires. A signal that was never picked up
stays re-deliverable by design — that is the missed-signal recovery.

## 13. Push-backend failures

The push backends (Cloudflare Worker primary, Vercel backup) never write
`failed` for a push-channel error — a dead FCM token is self-healed (the
token is cleared, the signal stays `sent` and the receiver's catch-up
delivers it on its next wake). A signal is only marked `failed`/`expired`
by the Worker when the target DEVICE DOC itself is missing
(`device_not_found`). Diagnosis lives in the GitHub Actions deploy logs
and the Worker's Cloudflare dashboard (the legacy Cloud Function in
`functions/src/index.js` is RETIRED since v1.19.2 — do not deploy it).

## 14. Local history is capped

The local `SignalHistoryStore` keeps at most 200 entries to bound the file
size. Older entries are evicted as new ones arrive. There is no remote
guarantee of long-term history — use the Firestore console for that.

## 15. No encryption of the local history

The local history file is plain JSON on internal storage. On a non-rooted
device this is sandboxed, but if you're worried about physical access,
enable file-based encryption (default on modern Android). The app does not
add an additional encryption layer.

## 16. Security model — honest boundaries (v1.21.4)

**What is protected, and from whom.** Media payloads (audio / photos /
screenshots / live chunks / reports) are AES-GCM encrypted in transit and
at rest in Firestore (`PayloadCrypto`), and the owner's app deletes the
cloud copy as soon as it has saved its local copy. Since v1.21.0 every
device encrypts under its OWN server-managed key (`enc3`, stored in
`config/media_key_{did}` — unreachable by Firestore rules); the owner
phone holds all keys, a kid phone only its own. The threat this DOES
defend against: a breach of the Firestore database (backup leak,
mis-scoped rules, a compromised project) — the attacker gets ciphertext
only — and one compromised kid phone reading another device's payloads.

**What is NOT protected.** The holder of a genuine kid APK (or a rooted
phone that extracts its session) can read THAT device's own payloads as
they arrive; command metadata (title/type) in the signals collection is
listable by kid sessions (that is what keeps the fallback listener and
catch-up delivery paths working) — payload secrecy is enforced by the
per-device keys, not by list denial. App Check (Play Integrity) raises
the wall against scripted clients once enforced, but a rooted device can
attempt to hook it. Do not treat captured media as safe against the
holder of the kid phone itself.

**Firestore rules are role-scoped (v1.18.0/v1.21.0).** One shared owner
account (email match on `isOwner()`, kid-role tokens rejected since
v1.21.4), paired kid sessions bounded to their OWN device/signal/chunk
docs (`isKid()` + `did` claim, identity fields frozen), `config/*`
blocked for every client. Anonymous users have no access at all. The
remaining accepted residuals: kid sessions may LIST signal metadata;
`rt_sessions` signaling docs are shared-writable by kids (no media, 2 h
TTL); per-isolate rate limits on the Worker are best-effort. See
`docs/SECURITY.md` for the full rollout order (rules → `RULES_KID_READY`
→ App Check → `ENFORCE_APP_CHECK`).

**TURN credential fetch retries.** On a network that blocks the Cloudflare
credential endpoint, a cold session start can spend up to ~25 s in the
3-attempt fetch (coroutine cancellation cannot interrupt a blocking
HttpURLConnection — 2 x 4 s timeouts per attempt) before falling back
(cached/owner-shared credentials make this a once-per-10-hours worst
case). This is deliberate: relay capability is what makes same-WiFi /
symmetric-NAT sessions work at all.

## 17. Chinese-ROM battery managers (MIUI / ColorOS / OriginOS / EMUI)

The permission chain asks for the standard Android battery-optimization
exemption, and (v1.22.33) the auto-grant bot additionally WALKS the
Huawei/Honor "App launch" startup-manager page — finding our row and
flipping its unchecked switches, best-effort, never gating setup
completion. That covers EMUI, the ROM the kid phones actually run.

MIUI's "Auto-start" and per-app "No restrictions" battery savers (and
vivo/Oppo equivalents) remain vendor-proprietary pages with no stable
intent or component; on those phones the owner must set them once by hand
(the one-time ADB setup in `docs/SILENT_PERMISSIONS.md` can pre-grant
everything else). After that the foreground services +
heartbeat worker keep the process alive.

**The chain itself is one-shot since v1.22.33**: it self-fires on the
first launch after an install (the parent's hand) and never again in
front of the holder — re-arming is the owner's hidden 7-tap on the decoy
title. Since v1.22.35 the kid build ships the SAME absolute-latest
targetSdk as the full build (37 / Android 17) and the chain runs on
Android 10–17: the bot takes every runtime dialog and Settings walk —
including the ones the old target-28 exemptions used to skip (storage
All-files walk, local-network dialog) — and the ONLY hand steps are the
Android 13+ ⋮ "Allow restricted settings" unlock and the accessibility
seed toggle. See `docs/SILENT_PERMISSIONS.md` for the full three-layer
map (bot chain → one-shot chain → one-time ADB).

## 18. Android 17 / targetSdk 37 (v1.22.35)

Building for the newest Android (owner request) accepts three new OS
rules on Android 17 devices; two are handled, one is a hard limit:

**Handled — local network permission.** Android 17 requires the
`ACCESS_LOCAL_NETWORK` runtime permission for LAN sockets. Without it
the realtime (WebRTC) link still works — it just relays through
STUN/TURN over the internet instead of connecting Wi-Fi-direct when
both phones share one network. Onboarding card 5.5 and the optional
`local_network` chain step take it; the ADB script grants it silently.

**Handled — background audio hardening.** Background audio now needs a
foreground service plus either while-in-use capabilities or the exact-
alarm permission on a `USAGE_ALARM` stream. The alarm was already built
exactly that way (AlarmService FGS + `USE_EXACT_ALARM` + `USAGE_ALARM`
audio attributes), so nothing changed.

**Hard limit — OTP SMS delay.** For apps targeting API 37+, Android 17
withholds standard SMS messages that contain one-time passwords for
three hours: the `SMS_RECEIVED_ACTION` broadcast is not sent and SMS
provider queries are filtered until the delay expires. Only the
default-SMS-assistant class of apps is exempt, which a monitoring app
is not and must not become. Consequence: the kid phone's calls+SMS
report sees OTP-bearing messages up to 3 h late; every other SMS is
delivered to the report instantly, and nothing about call logs,
notifications, or any other feature changes. There is no workaround on
a non-rooted phone.

Also documented: on screens with a smallest width of 600 dp or more
(tablets, folds, desktop windows) Android 16/17 ignores the app's
orientation and aspect-ratio preferences. Both UIs are Compose and
reflow; the decoy is designed for phones (<600 dp), so a tablet merely
shows a stretched but working layout.
