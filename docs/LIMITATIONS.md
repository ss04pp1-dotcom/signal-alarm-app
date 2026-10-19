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
within FCM's TTL (capped at 24h by the Cloud Function). After TTL expires,
the message is dropped.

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

The Cloud Function sets TTL to 24h. If you need stronger guarantees, use a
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
The app de-duplicates within a 5-minute window (see `ProcessedSignalsStore`).
If the same `signalId` arrives twice within 5 minutes, only the first is
processed. If it arrives after 5 minutes, it will fire a second time —
this is by design, because the dedupe window is intentionally short to
bound memory.

## 13. Cloud Function failures

If the Cloud Function fails (e.g. FCM returns an unregistered token error),
the signal's status in Firestore will be set to `failed`. The receiver
won't know it failed — the signal never arrived. The user should check
`firebase functions:log` for diagnosis.

## 14. Local history is capped

The local `SignalHistoryStore` keeps at most 200 entries to bound the file
size. Older entries are evicted as new ones arrive. There is no remote
guarantee of long-term history — use the Firestore console for that.

## 15. No encryption of the local history

The local history file is plain JSON on internal storage. On a non-rooted
device this is sandboxed, but if you're worried about physical access,
enable file-based encryption (default on modern Android). The app does not
add an additional encryption layer.

## 16. Security model — honest boundaries (v1.17.4 audit)

**What is protected, and from whom.** Media payloads (audio / photos /
screenshots / live chunks / reports) are AES-GCM encrypted in transit and
at rest in Firestore (`PayloadCrypto`), and the owner's app deletes the
cloud copy as soon as it has saved its local copy. The threat this DOES
defend against: a breach of the Firestore database (backup leak, mis-scoped
rules, a compromised project) — the attacker gets ciphertext only.

**What is NOT protected.** The AES key is derived from a constant compiled
into the app. Anyone who decompiles the APK can extract it and decrypt any
payload they ALSO obtained (see above — they cannot use it to reach into
Firestore by itself). This is a documented trade-off: both phones in a
deployment authenticate ANONYMOUSLY, so there is no per-user secret the two
sides could share that an attacker with the APK would not also have. A real
fix needs either (a) an owner passphrase entered on both phones, or
(b) a server-held key behind real accounts — both are architectural
changes, not patches. Do not treat captured media as safe against the
holder of the kid APK itself.

**Firestore rules are auth-only by design.** `request.auth.uid != null`
gates every collection. Within ONE deployment's Firebase project, every
signed-in client (i.e., every phone with either APK of that deployment)
can read/write the project's documents — that is literally how the app
works (owner phone reads what kid phone writes). An attacker needs the
project's `google-services.json` (embedded in the APK) to sign in. Hardening
options, in increasing order of effort:
  1. **Firebase App Check** (Play Integrity provider) — blocks clients that
     are not the genuine app binary; sideloaded APKs need debug attestation.
  2. Per-deployment shared secret required on every write (rules check a
     field against a console-locked config doc).
  3. Real accounts (email/password on the owner phone) + `ownerUid`-scoped
     rules — the proper fix, requires the pairing/migration work.

**TURN credential fetch retries.** On a network that blocks the Cloudflare
credential endpoint, a cold session start can spend up to ~13.6 s in the
3-attempt fetch before falling back (cached/owner-shared credentials make
this a once-per-10-hours worst case). This is deliberate: relay capability
is what makes same-WiFi / symmetric-NAT sessions work at all.

## 17. Chinese-ROM battery managers (MIUI / ColorOS / OriginOS)

The permission chain asks for the standard Android battery-optimization
exemption, but MIUI's "Auto-start" and per-app "No restrictions" battery
savers are vendor-proprietary settings the app cannot flip programmatically
(vendor intents change every MIUI version and get silently ignored). On
those phones the owner must set them once by hand; after that the
foreground services + heartbeat worker keep the process alive.
