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

## 1. Generate a release keystore

If you don't already have one:

```bash
keytool -genkeypair \
  -keystore signal-receiver.keystore \
  -alias signal-receiver \
  -keyalg RSA -keysize 2048 \
  -validity 10000 \
  -storepass REPLACE_ME \
  -keypass REPLACE_ME \
  -dname "CN=Signal Receiver, OU=Personal, O=Personal, L=City, ST=State, C=US"
```

Store this file somewhere safe. If you lose it you cannot push an update
that is recognized as the same app by the device.

## 2. Wire the keystore into Gradle

For security, we don't commit the keystore password. Use a separate
`keystore.properties` file in your project root (NOT committed to git):

```properties
# keystore.properties (do NOT commit this file!)
storeFile=/absolute/path/to/signal-receiver.keystore
storePassword=REPLACE_ME
keyAlias=signal-receiver
keyPassword=REPLACE_ME
```

Then uncomment the release signingConfig block in `app/build.gradle.kts`:

```kotlin
android {
    // ...
    signingConfigs {
        create("release") {
            val keystoreProps = java.util.Properties().apply {
                load(java.io.FileInputStream(rootProject.file("keystore.properties")))
            }
            storeFile = file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            // v1.22.7: minify off — matches the shipped config (see the
            // note at the top of this file). Flip both to true only after
            // a minified build has been verified on a real phone.
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
}
```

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
