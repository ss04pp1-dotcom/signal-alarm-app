# Firebase Setup

This document covers everything you need to do in the Firebase Console and
the Cloud Functions side to make the app actually receive remote signals.

The 30-second version: create a project, add an Android app, drop the
`google-services.json` into `app/`, deploy the Firestore rules, deploy the
Cloud Function. The detailed version follows.

## 1. Create the Firebase project

1. Go to <https://console.firebase.google.com/>.
2. Click **Add Project**.
3. Name it (e.g. `signal-receiver`). Disable Google Analytics if you don't
   want telemetry; the app works without it.

## 2. Add the Android app

1. In the project overview, click the Android icon to add an app.
2. Set the package name to `com.signal.receiver` exactly.
3. (Optional) App nickname: `Signal Receiver`.
4. (Optional but recommended for Auth) SHA-1 debug certificate fingerprint:
   ```bash
   cd SignalReceiver
   ./gradlew :app:signingReport
   ```
   Copy the `SHA1` line from the `debug` variant.
5. Click **Register app**.
6. On the next step, **Download `google-services.json`**.
7. Drop the file at `app/google-services.json` in your repo.

> **Do NOT commit `google-services.json` to a public repo.** It contains
> your project's API key (which is safe in the bundle, but you may want to
> rotate it). The file is in the default `.gitignore` shipped with Android
> Studio.

## 3. Enable Firestore

1. In the console, navigate to **Firestore Database** in the left sidebar.
2. Click **Create database**.
3. Choose **Start in production mode** (we'll deploy rules next).
4. Pick a region near you (e.g. `us-central1` for North America).

## 4. Deploy Firestore security rules

From the repo root:

```bash
# Install the Firebase CLI:
npm install -g firebase-tools

# Log in:
firebase login

# Associate this project with your Firebase project:
firebase use --add
# (pick your project from the list)

# Deploy the rules:
firebase deploy --only firestore:rules,storage:rules
```

The rules live at `firestore-rules/firestore.rules`. The key restrictions
are:
- Anyone can create a `/devices/{deviceId}` document if they're signed in,
  but `ownerUid` must be their own uid (or null, which the cloud function
  then stamps).
- Only the owner of a device can write signals to that device.
- Signal `type` must be one of `message`, `alarm`, `both`.
- Signal `message` is capped at 1000 characters.
- Signal `title` is capped at 120 characters.

## 5. Enable Email/Password (or Anonymous) Auth

The Sender screen needs an authenticated user to write to Firestore.

1. In the console, navigate to **Authentication** → **Sign-in method**.
2. Enable **Email/Password**. (Anonymous is also fine for testing.)
3. Add a user (e.g. your email + a strong password).

The app uses **anonymous** sign-in by default (see
`FirebaseAuthGate.silentSignIn()`). If you want stronger sender identity,
replace that with `signInWithEmailAndPassword`.

## 6. Deploy the Cloud Function

The function lives at `functions/src/index.js`. It triggers on
`/signals/{signalId}` document creation, looks up the target device's FCM
token, and sends a high-priority FCM data message to it.

```bash
cd SignalReceiver/functions

# Install dependencies:
npm install

# (optional) test locally with the emulator:
npm run serve

# Deploy to production:
cd ..
firebase deploy --only functions
```

The function is configured with:
- `region: "us-central1"` (match your Firestore region if different)
- `memory: "256MiB"`
- `timeoutSeconds: 20`

After deploy, in the console go to **Functions**, and you should see
`onSignalCreated` listed. The trigger type is `Firestore document onCreate`.

## 7. (Optional) Enable App Check

For tighter security, enable App Check with Play Integrity. Without App
Check, a malicious user with your `google-services.json` could attempt to
write to Firestore (subject to your security rules). With App Check, the
Firebase SDK refuses to issue tokens to non-app clients.

1. Console → **App Check** → **Register apps for App Check**.
2. Select **Play Integrity** for the Android app.
3. (For testing) Add SafetyNet as a fallback.
4. Enforce App Check on Firestore: Console → **App Check** → **Firestore**
   → **Enforce**.

> ⚠️ **Enforcing App Check on Firestore also enforces it on the Cloud
> Function's reads.** The Admin SDK bypasses App Check automatically, so
> the function continues to work.

## 8. Verify end-to-end

1. Open the app on your device. The Home screen should show "FCM:
   Registered".
2. Open the **Sender** tab. Fill in a title and message and pick
   **Alarm Only** or **Message + Alarm**.
3. Tap **SEND SIGNAL**. The result text should say "Signal sent
   successfully".
4. Within 1–3 seconds (typical FCM latency under good network conditions)
   your receiver should fire the alarm.

If it doesn't fire:
- Check `firebase functions:log` for the function output.
- Check that your FCM token is in Firestore: console → Firestore → data →
  `devices/{your_deviceId}` → `fcmToken` field.
- Check that the device is online (push the **Refresh** on the Home screen
  to re-register the token).
- Check the Android logcat (`adb logcat -s FcmService SignalHandler`) for
  any error.

## 9. Cost considerations

| Operation | Cost (as of 2024) |
|-----------|-------------------|
| Firestore document read | $0.036 per 100K |
| Firestore document write | $0.108 per 100K |
| FCM message send | Free (under the quota) |

Per signal received, this app incurs:
- 1 Firestore document write (signal creation)
- 1 Firestore document read (Cloud Function reads the device)
- 1 Firestore document update (status change)
- 1 FCM send

For a single-user app, this is negligible — well within the free tier.
