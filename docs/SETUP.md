# Setup — First-Time Install

This guide walks you through cloning the project, opening it in Android
Studio, and running it on a physical device.

> **Why a physical device?** Emulators cannot accurately reproduce lock
> screen, Doze mode, alarm stream behavior, or manufacturer background
> restrictions. Test on a real device for any meaningful verification.

## 1. Prerequisites

| Tool | Version | Notes |
|------|---------|-------|
| Android Studio | Narwhal 2025.1.1 or newer | AGP 9.4 + Kotlin 2.4 + Compose plugin |
| JDK | 17 (bundled with Studio) | sourceCompatibility = 17 |
| Android SDK | Platform 37 | install via SDK Manager (v1.23.33 audit M-70: was listed as 34 — the project compiles against 37) |
| Gradle | 9.8.2 (auto-downloaded by wrapper) | do NOT use system Gradle |
| A physical Android device | Android 8.0+ (API 26+) | with USB debugging on |

Verify the device has USB debugging enabled (Settings → Developer Options).

## 2. Clone & Open

```bash
# (You already have the project as a zip / directory.)
# Open the directory in Android Studio:
#   File → Open → select SignalReceiver/
```

When Android Studio asks to sync Gradle, accept. The first sync will
download the Gradle 9.8.2 distribution and all dependencies — this takes
a few minutes.

If you see `Google-services plugin failed: missing file`, you skipped step 5
of [FIREBASE_SETUP.md](FIREBASE_SETUP.md). Drop `google-services.json` into
`app/` first.

## 3. Place your `google-services.json`

```bash
# After downloading from Firebase console:
cp ~/Downloads/google-services.json app/google-services.json
```

The repo carries the project's own `app/google-services.json` (committed
for the two-phone workflow — v1.23.33 audit M-70: the old text claimed a
`.template` file that does not exist). To use YOUR OWN Firebase project,
replace `app/google-services.json` with the one downloaded from the
Firebase console.

## 4. Build the debug APK and install

```bash
cd SignalReceiver

# On macOS/Linux:
./gradlew :app:assembleDebug

# Install on the connected device:
./gradlew :app:installDebug
```

Or, in Android Studio:
1. Connect your device via USB.
2. Select the `app` configuration in the toolbar.
3. Choose your device in the device dropdown.
4. Click ▶ Run.

## 5. Grant permissions on first launch

When the app starts, you'll see the Home screen. Tap **Setup** (or it will
auto-prompt if onboarding hasn't been done yet) and follow each step:

| Step | What opens | What you do |
|------|------------|-------------|
| 1. Notifications | System dialog | Tap **Allow** |
| 2. Full-Screen Intent | Settings → Display over other apps (Android 14+) | Toggle the app ON |
| 3. DND Access | Settings → Do Not Disturb access | Toggle the app ON |
| 4. Battery Optimization | Battery opt-out dialog | Tap **Allow** |
| 5. Manufacturer Background | ROM-specific settings (Xiaomi, Huawei, …) | Enable autostart for the app |

Steps 1–4 are critical. Step 5 only appears on certain ROMs.

After granting, return to the Home screen. All permission chips should show
green **Granted**.

## 6. Test the alarm locally

On the Home screen, tap **TEST ALARM**. You should hear:
- A loud sound on the alarm stream
- Vibration
- A full-screen overlay with a giant STOP ALARM button
- A foreground notification with a STOP action

Tap **STOP ALARM** to silence it.

If you don't hear sound:
- Check the device's alarm volume (Settings → Sound → Alarms).
- The app ships a real bundled fallback tone (`app/src/main/res/raw/alarm_fallback.wav`,
  a 2 s looping emergency beep). To customize it, replace that file with any
  short loud clip of the same name + a MediaPlayer-supported extension
  (`.wav`/`.ogg`/`.mp3`) and rebuild.

## 7. Next steps

- Read [FIREBASE_SETUP.md](FIREBASE_SETUP.md) to wire up the cloud side.
- Read [BUILD_RELEASE.md](BUILD_RELEASE.md) to ship a signed release APK.
- Read [LIMITATIONS.md](LIMITATIONS.md) so you know what to expect in the
  field.
