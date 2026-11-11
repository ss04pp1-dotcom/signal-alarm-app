# Firebase Setup

This document covers everything you need to do in the Firebase Console to
make the app actually receive remote signals. (Push delivery itself runs on
the Cloudflare Worker + Vercel backends — see `cloudflare-backend/README.md`;
there is no Firebase Cloud Function in this project.)

The 30-second version: create a project, add an Android app, drop the
`google-services.json` into `app/`, deploy the Firestore rules. The detailed
version follows.

## 1. Create the Firebase project

1. Go to <https://console.firebase.google.com/>.
2. Click **Add Project**.
3. Name it (e.g. `signal-receiver`). Disable Google Analytics if you don't
   want telemetry; the app works without it.

## 2. Add the Android app

1. In the project overview, click the Android icon to add an app.
2. Set the package name to `com.self.signalalarm` exactly (that is the
   `applicationId` in `app/build.gradle.kts` — the source namespace is
   `com.signal.receiver`, but Firebase registers the APPLICATION id).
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

> **This project COMMITS `app/google-services.json`.** (v1.23.47, audit
> F-42 — the old note said the opposite.) The Firebase web API key inside
> is not a secret: it ships inside every APK by design, and the repo's
> policy is that the file is committed so a fresh clone builds. The one
> action that matters: in the console, open the key's restrictions and
> make sure **Android app** restriction is enabled with both SHA-1
> fingerprints (debug + release) — an unrestricted key can be replayed
> against other Google APIs on the project's behalf.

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
```

> **⚠️ NEVER run `firebase deploy --only firestore:rules` by hand on this
> repo** (v1.23.47, audit F-42). `firestore-rules/firestore.rules` contains
> the `__OWNER_EMAIL__` PLACEHOLDER — the deploy-backends workflow is the
> only thing that substitutes it (from the `OWNER_EMAIL` secret), verifies
> the deployed rules still grant access afterwards, and stamps
> `DEPLOYED_RULES_VERSION`. A raw deploy with the placeholder left in makes
> `isOwner()` match nobody and **locks the entire fleet out of Firestore**.
> If the workflow's service account cannot deploy (403), paste the
> substituted rules in the Firestore console's Rules editor instead — the
> historical workaround — but never push the placeholder.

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

## 6. Deploy the push backends (not a Cloud Function)

There is no `functions/` directory and no Firebase Cloud Function in this
project (no Blaze plan needed — v1.23.47, audit F-42; the old section
described a `functions/src/index.js` that has not existed for many
versions). Push delivery runs on:

- the **Cloudflare Worker** (`cloudflare-backend/`) — the primary. Deploy:
  `npx wrangler secret put SERVICE_ACCOUNT && npx wrangler deploy`, with
  `OWNER_EMAIL` bound as a secret. See `cloudflare-backend/README.md`.
- the **Vercel function** (`vercel-backend/api/send.js`) — the backup,
  deployed from the repo's `deploy-backends` workflow. Set
  `FIREBASE_SERVICE_ACCOUNT` + `OWNER_EMAIL` in the Vercel dashboard; the
  workflow's smoke probes `/api/health` to catch a broken service account
  at deploy time.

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
