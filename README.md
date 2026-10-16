# Signal Receiver — Production-Ready Android Alarm App

A lightweight but production-ready Android application whose primary purpose
is to receive remote signals (via Firebase Cloud Messaging) and trigger
either a message, an alarm, or both.

The receiver runs in the background, plays alarms through Android's dedicated
alarm audio stream (independent of media volume), shows a full-screen alarm
overlay that beats past the lock screen, and exposes an in-app Sender screen
for testing.

## Two app variants (build flavors)

The same codebase produces TWO APKs with the same package name and the same
Firebase project — pick the right one per device:

| | `full` (default) | `kid` |
|---|---|---|
| Install on | **Your own phone** (the owner / sender) | **Sold / handed-over phones** |
| Receiver features | all | all (silent) |
| Sender / History / Settings tabs | yes | **no** — only a passive status screen |
| Alarm UI | full-screen overlay + lock-screen takeover | **notification bar only**, with a STOP action |
| Message-only signal | notification | completely silent |
| App label | Signal Receiver | Device Guard |
| APK artifact | `signal-alarm-full-apk` | `signal-alarm-kid-apk` |

The kid build is the "sold device" flavor: after one-time setup (permission
grants) the app stays passive. The holder can't trigger, stop, or configure
anything from it — they only ever see a notification with a STOP button when
the owner rings the alarm. Photos, screenshots, audio and location commands
run without disturbing the holder's use of the phone. Both builds register
into the same `devices` Firestore collection (with an `appType` field so the
sender's device dropdown can mark sold devices as `[protected]`).

## Screen-off camera capture

Remote snapshots are taken inside a camera-type **foreground service**
(`CameraService`) with a partial wake lock and a privately-owned, always
resumed CameraX lifecycle — so photos are captured with the display off
exactly as with the display on. On devices whose camera HAL (or Android 14's
while-in-use rules) still refuses a fully-dark display, a 1-pixel
near-black activity (`DimWakeActivity`) briefly wakes the display at minimum
brightness and the capture retries. This fallback is rare and nearly
invisible (most panels show no more than a faint glow for a few seconds).

## Device identity, presence & connection check (v1.4.0)

Three reliability fixes that keep the device list honest:

- **No more duplicate IDs after reinstall.** The device id is now derived
  from `Settings.Secure.ANDROID_ID` (stable across uninstall/reinstall on
  Android 8+), and every build — CI included — is signed with the committed
  `app/signing/pinned.keystore`, so a new APK installs *over* the previous
  one instead of forcing an uninstall first. Reinstalling re-registers the
  SAME Firestore `devices/{deviceId}` doc.
- **Honest online status.** A `HeartbeatWorker` (WorkManager, every ~15 min,
  invisible) refreshes each device's `lastSeen`; every FCM delivery and every
  app open refresh it too. The sender's device picker shows "Active now" /
  "Seen X ago" instead of a hardcoded 5-minute "Offline" that lied whenever
  the target phone simply hadn't opened the app. Devices unseen for 7+ days
  (almost certainly uninstalled) are hidden from the picker and can be
  removed via the gear button → *Manage Devices*. Removal is self-healing:
  if the app is still installed on that phone, its heartbeat re-creates the
  entry within ~15 minutes.
- **CHECK CONNECTION button.** The Sender tab shows a Connection card that
  probes the three links a signal needs — real internet (HTTP 204), Firebase
  (Firestore read), and the Vercel push server — and says exactly which one
  is broken before you send.

## Quick navigation

| Topic | File |
|-------|------|
| Initial setup (clone, open in Android Studio, run) | [docs/SETUP.md](docs/SETUP.md) |
| Firebase project + Cloud Function + security rules | [docs/FIREBASE_SETUP.md](docs/FIREBASE_SETUP.md) |
| Build a signed release APK | [docs/BUILD_RELEASE.md](docs/BUILD_RELEASE.md) |
| What the app CANNOT guarantee and why | [docs/LIMITATIONS.md](docs/LIMITATIONS.md) |
| Architecture overview | inline in the source — `SignalApp.kt`, `AlarmService.kt`, `FcmService.kt` |

## At a glance

- **Language:** Kotlin 2.0
- **UI:** Jetpack Compose + Material 3
- **Min SDK:** 26 (Android 8.0) — required for notification channels + foreground service
- **Target SDK:** 34 (Android 14)
- **Dependencies:** Firebase (FCM, Firestore, Auth, Installations), DataStore,
  kotlinx.serialization, WorkManager, Accompanist permissions
- **No DI framework** — manual DI through the Application class keeps the
  APK small and the build fast
- **No ads. No analytics. No unnecessary permissions.**

## What the app does

1. Receives high-priority FCM data messages from a Cloud Function.
2. Parses the payload (`signalId`, `type`, `title`, `message`, `sender`, `ts`).
3. Deduplicates by `signalId` (5-minute window) so duplicate FCM delivery
   doesn't trigger the alarm twice.
4. Routes by `type`:
   - `message` → notification (+ optional full-screen message activity)
   - `alarm` → foreground AlarmService + AlarmActivity overlay
   - `both` → foreground AlarmService + AlarmActivity overlay with the message
   - `snapshot` → stealth front + back camera photos (compressed) uploaded to the signal doc
   - `screenshot` → captures the device SCREEN via the one-time accessibility service (Android 11+)
   - `record_audio` → 10s ambient audio clip uploaded to the signal doc
   - `location_start` / `location_stop` → live GPS tracking (3s interval) on/off
5. The AlarmService uses `STREAM_ALARM` + `USAGE_ALARM` audio attributes so the
   alarm routes through the alarm audio path (independent of media volume).
6. The AlarmActivity overlay shows on top of the lock screen with a giant
   STOP button.
7. STOP is callable from:
   - The activity's STOP ALARM button
   - The foreground notification's STOP action
   - Any future broadcast that uses the `ACTION_STOP_ALARM` intent action

## What the app does NOT do

- It cannot bypass Silent Mode, Do Not Disturb (without policy access),
  force-stop, power-off, or manufacturer battery restrictions. See
  [docs/LIMITATIONS.md](docs/LIMITATIONS.md).
- It does not run a foreground service indefinitely when no alarm is firing
  (that would be wasteful and would draw battery). The service is started
  only when an alarm signal arrives.
- It does not guarantee FCM delivery. FCM is a best-effort push channel under
  the rules of Android Doze + the carrier network.

## Repository layout

```
SignalReceiver/
├── app/                      ← the Android app
│   ├── build.gradle.kts
│   ├── google-services.json.template   ← rename to google-services.json after download
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/signal/receiver/
│       │   ├── SignalApp.kt           ← Application + manual DI container
│       │   ├── MainActivity.kt        ← Compose host
│       │   ├── ui/                    ← Home, Alarm, Sender, Settings, History, Onboarding, theme, nav
│       │   ├── alarm/                 ← AlarmService, AlarmEngine, AlarmAudioManager, VibrationManager
│       │   ├── firebase/              ← FcmService, FirestoreRepository, FcmTokenRegistrar, FirebaseAuthGate
│       │   ├── notification/          ← NotificationChannels, NotificationHelper
│       │   ├── permission/            ← PermissionManager
│       │   ├── storage/               ← SettingsStore, SignalHistoryStore, ProcessedSignalsStore
│       │   ├── receiver/              ← BootReceiver, AlarmActionReceiver, TestAlarmReceiver
│       │   ├── handler/               ← SignalHandler (central dispatch)
│       │   ├── model/                 ← Signal, SignalType, DeviceInfo
│       │   └── util/                  ← Constants, Extensions
│       └── res/
├── firestore-rules/          ← firestore.rules + storage.rules + indexes.json
├── functions/                ← Cloud Functions (Node 20, Admin SDK)
│   ├── package.json
│   └── src/index.js          ← onSignalCreated trigger
├── docs/
│   ├── SETUP.md
│   ├── FIREBASE_SETUP.md
│   ├── BUILD_RELEASE.md
│   └── LIMITATIONS.md
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/libs.versions.toml
├── gradle/wrapper/gradle-wrapper.properties
└── firebase.json
```

## First-time user checklist

1. Read [docs/SETUP.md](docs/SETUP.md) to clone and open the project.
2. Follow [docs/FIREBASE_SETUP.md](docs/FIREBASE_SETUP.md) to:
   - Create the Firebase project
   - Drop your real `google-services.json` into `app/`
   - Deploy the security rules
   - Deploy the Cloud Function
3. Build and install the app on your receiver device.
4. Run the onboarding flow (tappable from the Home screen) and grant each
   permission. **Everything is one-time** — once granted, nothing asks again:
   - Camera, Microphone, Notifications → one runtime dialog each.
   - Location → choose "Allow all the time".
   - Display over other apps, Battery optimization exemption → one Settings toggle each.
   - **Screenshot → enable "Signal Screenshot" in Accessibility settings once.**
     It survives reboots and needs Android 11+; the app never re-prompts for it.
5. Use the Home screen's **TEST ALARM** button to verify the alarm works
   end-to-end without involving Firebase.
6. Open the **Sender** tab and send a real signal to your own device.
7. Verify the alarm fires.

## Remote commands (Sender tab)

| Button | What happens on the receiver |
|--------|------------------------------|
| SEND SIGNAL | message / alarm / both |
| STOP REMOTE ALARM | stops a running alarm |
| TAKE STEALTH SNAPSHOT | front + back photos, auto-compressed to fit Firestore |
| CAPTURE SCREENSHOT | grabs the current screen via the accessibility service |
| RECORD AMBIENT AUDIO | 10s microphone clip |
| START / STOP TRACKING | live GPS position updates on the map |

If a command fails on the receiver (permission revoked, accessibility service
off, Android < 11 for screenshots), the sender shows a failed status instead of
waiting forever, and the receiver posts a heads-up notification explaining what
to re-enable.

## License

This project is provided as-is. You are free to use, modify, and distribute
it for your own use. No warranty is expressed or implied.
