# Dependency refresh plan (audit M-72 — tracked, deferred)

v1.23.33 note: the audit's M-72 (2-generation-old AndroidX/Firebase layer)
is deliberately **deferred to its own session** — a two-year BOM jump
cannot be verified without a local Android SDK, and a blind push would
gamble the release train the phones update from. This file is the plan.

## Current (verified green, v1.23.33)

| Dependency       | Version      | Note                              |
|------------------|--------------|-----------------------------------|
| AGP              | 9.4.0        | current stable (API 37 floor)     |
| Kotlin           | 2.4.21       |                                   |
| composeBom       | 2024.09.03   | **2 generations old (M-72)**      |
| camerax          | 1.3.1        | **2 generations old (M-72)**      |
| workManager      | 2.9.1        | old (M-72)                        |
| accompanist-permissions | 0.34.0 | **deprecated upstream (M-72)**   |
| firebaseBom      | 33.3.0       | old (M-72)                        |
| coreKtx / lifecycle / activityCompose / navigationCompose / datastore | 2024-era | ride the same refresh |

## The refresh order (one PR per step, CI green between each)

1. **workManager 2.9.1 -> 2.10.x** — smallest API surface (we use
   `OneTimeWorkRequestBuilder` + `setExpedited`); check the expedited-job
   quota behavior note in PendingAudioWorker.
2. **composeBom 2024.09.03 -> latest** — expect Material3 deprecation
   cleanups (`ButtonDefaults` colors, `ModalBottomSheet` signature drift).
   Compile both flavors + screenshot the 4 main screens before merging.
3. **camerax 1.3.1 -> 1.5.x** — CameraService/HiddenCameraActivity use the
   Provider binding + ImageAnalysis; verify photo peek + live video on a
   real kid phone (emulator proves nothing for camera HAL).
4. **accompanist-permissions -> activity-result API** — code change, not a
   bump: `rememberPermissionState` -> `rememberLauncherForActivityResult(
   RequestPermission())` in the permission flows (NativePermissionChain,
   Onboarding, Settings). Delete the dep after.
5. **firebaseBom 33.3.0 -> latest** — watch Firestore metadata changes
   (SnapshotMetadata API) and FCM priority fields.

## Rule

Never land two steps in one push — a red build must identify its step
unambiguously.
