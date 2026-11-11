# Build a Release APK

This guide walks you through generating a signed release APK suitable for
sideloading on your own devices.

> **v1.22.7**: the shipped release build currently has R8 shrinking OFF
> (owner decision — reliability over ~13 MB; see the release buildType
> comment in `app/build.gradle.kts` for the full rationale and the
> re-enable checklist). The ProGuard rules in `app/proguard-rules.pro`
> (WebRTC JNI, reflective workers, kotlinx.serialization serializers,
> Firestore models) stay maintained so flipping minify back on is a
> two-line change once a minified build has been exercised on a real
> phone.

## 1. The signing model (v1.23.47, audit F-42 — this section now matches the
## build script)

The signing material is **NOT in the repo and there is no
`keystore.properties`**. `app/build.gradle.kts` reads exactly this:

- the keystore file at `app/signing/release.keystore` (transient — CI
  decodes it from the `RELEASE_KEYSTORE_B64` secret), and
- the `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_PASSWORD` and
  `RELEASE_KEY_ALIAS` (default `signalalarm`) environment variables.

**CI (`build.yml`) is the canonical release builder**: it decodes the
secrets, builds both flavors, verifies the signatures and attaches the
APKs to the GitHub release. If you are the repo owner you normally never
build a release by hand at all.

**History you must know before generating any new key**: the v1.18.0-era
key was exposed in git history and ROTATED in v1.22.4 (audit C1) — every
phone needed ONE uninstall → reinstall to cross that boundary. Losing the
current key or shipping a differently-signed APK repeats that pain on the
whole fleet, which is why the silent debug-sign fallback is gone (below).

## 2. Building a release locally

Set the environment + place the keystore exactly as CI does, then build:

```bash
export RELEASE_STORE_PASSWORD=...
export RELEASE_KEY_PASSWORD=...
export RELEASE_KEY_ALIAS=signalalarm
cp /path/to/release.keystore app/signing/release.keystore
./gradlew :app:assembleFullRelease :app:assembleKidRelease
```

The APKs land at `app/build/outputs/apk/full/release/` and
`app/build/outputs/apk/kid/release/`.

> **⚠️ v1.23.47 (audit F-44): without the keystore + env vars,
> `assembleRelease` now FAILS instead of silently debug-signing.** A
> debug-signed artifact named like a release bricked update-installs
> (signature mismatch). For a LOCAL-ONLY throwaway build pass
> `-PallowDebugSignedRelease` — and never distribute that APK.

## 3. Add your SHA-1 to Firebase

If you didn't already do this during [FIREBASE_SETUP.md](FIREBASE_SETUP.md):

```bash
./gradlew :app:signingReport
```

Copy the `SHA1` line from the `release` variant. In the Firebase console:
1. Project Settings → Your apps → Android app.
2. Scroll to "SHA certificate fingerprints" → **Add fingerprint**.
3. Paste the SHA-1. Save.
4. Download the (new) `google-services.json` and overwrite the one in
   `app/`.

## 4. Build the APK

```bash
./gradlew :app:assembleRelease
```

The signed APK is at:
```
app/build/outputs/apk/release/app-release.apk
```

## 5. Install on the device

```bash
adb install app/build/outputs/apk/release/app-release.apk
```

Or share the APK to your device and tap it.

> On Android 13+ the device will warn about unknown source. Allow it.

## 6. (Alternative) Build an App Bundle

For Google Play uploads, build an AAB instead:

```bash
./gradlew :app:bundleRelease
```

Output: `app/build/outputs/bundle/release/app-release.aab`.

## 7. Verify the release build

On a clean device install, after the onboarding flow:
1. Trigger a TEST ALARM — should sound and vibrate.
2. Send a real signal from the Sender screen — should fire.
3. Lock the screen — alarm should still wake the device.
4. Force-stop the app from system settings, then send a signal —
   the alarm should NOT fire (force-stop kills the app's permission to
   receive push until the user reopens it). This is the documented Android
   limitation; see [LIMITATIONS.md](LIMITATIONS.md).

## 8. Size budget

> The numbers below date from the original single-flavor, pre-WebRTC app
> and are kept for reference. The real shipped APKs are much larger:
> ~33 MB with minify off (v1.22.7 config), ~21 MB with minify on
> (v1.22.5/v1.22.6) — the difference is mostly the material-icons pack
> and the two-ABI WebRTC native libs (arm64-v8a + armeabi-v7a, shipped
> on purpose so 32-bit budget phones can install).

- Kotlin stdlib + Coroutines + Lifecycle: ~1.5 MB
- Compose runtime + Material 3: ~1.5 MB
- Firebase (FCM + Firestore + Auth): ~1.2 MB
- App code: ~300 KB
- Resources: ~150 KB

If you're significantly over and need the size back, re-enable R8
(`isMinifyEnabled = true` + `isShrinkResources = true`) — but only after
exercising a minified build on a real phone (realtime, alarm, screenshot,
file manager), per the note at the top of this file.
