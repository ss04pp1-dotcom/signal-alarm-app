# Signal Alarm (signal-alarm-app)

Parent-monitoring app for a pair of phones: the **owner/parent** phone sends
commands (alarm, photos, screenshots, live audio/video, location, calls & SMS
reports, remote lock/control); the **protected/kid** phone executes them.

TWO flavors of ONE app (same `applicationId` `com.self.signalalarm`, same
Firebase project, built from this single source tree):

| Flavor | Installs as | Role |
|---|---|---|
| `full` | "Signal Alarm" | owner-side app: receiver + in-app Sender UI, History, Settings |
| `kid`  | "Google Play service" (launcher: "Islamic Life") | child-side build disguised as an Islamic prayer app; runs onboarding, then stays passive |

Backend: Cloudflare Worker (push + TURN + pairing + TTL cron) + Firestore +
FCM + WebRTC live audio, with a Vercel function as the backup push lane.

## Layout

- `app/` — the Android app (Kotlin + Jetpack Compose; `full` and `kid`
  product flavors; `app/build.gradle.kts` carries the full version history
  in its changelog header).
- `cloudflare-backend/` — the Worker ([its README](cloudflare-backend/README.md)
  covers deploying/operating it).
- `vercel-backend/` — the backup push function.
- `firestore-rules/` — locked Firestore rules + emulator test suite.
- `scripts/` — release verification/CI-watch helpers (one set per shipped
  version, by convention) and the ADB silent-permission helpers.
- `docs/` — [SECURITY.md](docs/SECURITY.md) (model, rollout order, secrets),
  [LIMITATIONS.md](docs/LIMITATIONS.md), [SILENT_PERMISSIONS.md](docs/SILENT_PERMISSIONS.md).

## Building

```bash
./gradlew testFullDebugUnitTest testKidDebugUnitTest   # unit tests
./gradlew assembleFullRelease assembleKidRelease       # release APKs
```

Release signing material is NEVER committed: CI decodes
`RELEASE_KEYSTORE_B64` + the `RELEASE_*` secrets into
`app/signing/release.keystore`. A local release build without them FAILS
loudly (pass `-PallowDebugSignedRelease` only for a local-only test build —
never distribute its output; a signature mismatch bricks update-installs).

## CI (`.github/workflows/`)

- `build.yml` — signed release APKs (both flavors) on push to main; runs
  the unit tests, verifies APK contents + signatures, attaches the APKs to
  the version's GitHub Release and prunes old release assets (newest 3
  kept). The GitHub Release is the only delivery channel.
- `deploy-backends.yml` — Worker/Vercel/rules deploys (rules deploy is
  MANUAL ONLY — see docs/SECURITY.md for the order).
- `rollout-status.yml` — operator's read-only rollout pane of glass.
- `worker-tail.yml` — live `wrangler tail` on the production Worker.

All actions are SHA-pinned; every job carries an explicit `timeout-minutes`;
tokens are least-privilege (`contents: read` everywhere except build.yml's
release upload).
