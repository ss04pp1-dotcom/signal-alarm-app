# Security Rollout Guide (v1.21.0)

## Deployed rules state (v1.22.24 — kid-aware-6 LIVE, RULES_KID_READY flipped)

**Production runs `kid-aware-6` since 2026-10-27 (CI run 40468628161,
`deploy_rules=true`, 54/54 emulator tests green), and `RULES_KID_READY='1'`
is LIVE since 2026-10-27 — every kid phone swaps its shared owner session
for the paired `{role:"kid", did}` token within one presence tick (≤15 min)
of the flip.** Timeline for the record:

- Every CI rules deploy before 2026-10-24 failed with
  `firebaserules.googleapis.com ... 403 The caller does not have
  permission` — the `SERVICE_ACCOUNT` GitHub secret lacked the Firebase
  Rules API permission. Production was manually console-pasted around
  v1.21.5 (`kid-aware-3`) until then.
- 2026-10-24: the owner granted **`Firebase Rules Admin`**
  (`roles/firebaserules.admin`) to the service account, and CI run #39
  (workflow_dispatch, `deploy_rules=true`) deployed the repo rules:
  `✔ released rules ... Deploy complete!` — **kid-aware-5 is LIVE**
  (rt_sessions device binding, kid rt_sessions delete, B1
  `diff()`-based devices identity freeze).
- That same run was marked FAILED by a workflow bug (the deploy step
  grepped for the word "error" anywhere in the log — firebase-tools'
  own informational line "checking ... for compilation errors..."
  matched). The deploy itself HAD succeeded; v1.22.10 fixes the check
  (`set -o pipefail` + a precise `Error:|HTTP Error` grep), so future
  deploys report honestly.
- 2026-10-27 (v1.22.24, audit Phase 2): CI run 40468628161
  (`deploy_rules=true`, rules-tests 54/54 first) deployed **kid-aware-6**:
  kid signals LIST is now QUERY-SCOPED (`targetDeviceId == myDid()` for the
  listener/catch-up, `did == myDid()` for the chunk sweep — unfiltered or
  foreign-filter kid queries are PERMISSION_DENIED) and `chunkForKid()`
  pins chunk doc ids to `{liveStreamId}__c{seq}` with `liveStreamId`
  constrained to `[A-Za-z0-9_-]{1,64}` (no id-collision sabotage).
- 2026-10-27: **`RULES_KID_READY='1'` flipped** (wrangler.toml + this doc,
  one commit) — the documented order was kept: rules first, worker flag
  second. Post-flip: owner phones are untouched (`isOwner`); kid phones
  swap on their next tick and keep full function under the kid branches
  (own device doc, own-targeted commands, did-stamped chunks,
  targetDid-bound rt_sessions, `/api/turn` + `/api/key` kid acceptance);
  a pre-v1.22.24 kid app only loses the OLD chunk-sweep query (leftover
  chunk docs linger, TTL-swept by the Worker cron — cosmetic, never
  delivery). New and re-installed phones keep linking through the Worker
  pairing channel exactly as before (owner session first, auto-swap on
  the next tick).
- Verify what is live any time: workflow "Rollout Status" (devices'
  `pairedAt` swap stamps + the unauthenticated `/api/pair/token` probe:
  503 = gate OFF, 401 = gate ON) or Firebase console → Firestore → Rules —
  the CI deploy stamps a `DEPLOYED_RULES_VERSION` footer with the version,
  source commit and timestamp. Future rules changes: push the
  `firestore-rules/` change, then run "Deploy Backends" with
  `deploy_rules=true` — CI runs the 54-test emulator suite first and
  refuses to deploy a failing or unversioned file.
- App-version requirement: every phone should run v1.22.9+ (the rules'
  `senderUid`/`targetDid` expectations match that app generation);
  v1.22.24+ recommended on kid phones (the did-filtered chunk sweep).

---

This release closes the four architectural gaps agreed for the app. All four
ship together, in **observation mode** — nothing is enforced anywhere until
the operator flips the flags in the order below.

| # | Fix | Mechanism |
|---|-----|-----------|
| 1 | Kid phones no longer need the shared owner-account session | Worker `/api/pair/token` mints a custom token `{ role:"kid", did }` (same uid); Firestore rules bound kid sessions to their own docs |
| 2 | Media keys no longer derive from the account password, and are PER-DEVICE | Worker `/api/key` get-or-creates a 32-byte AES-256 key per device in `config/media_key_{did}` (server-only); new blob format `enc3:<keyId>:<iv‖ct>`; the owner phone holds every device's key, a kid phone only its own |
| 3 | Fake/repackaged clients can be locked out | Firebase App Check (Play Integrity, silent); `X-Firebase-AppCheck` verified on every new Worker route when present, required after the `ENFORCE_APP_CHECK` flip |
| 4 | The legacy enc1/enc2 keys become removable | Writes switched to enc3; `node scripts/count-legacy-payloads.mjs <sa.json>` tells you when zero legacy blobs remain — then the marked `FIX 4 removal block`s get deleted from `PayloadCrypto.kt` |

**The order below is the whole trick.** Skipping ahead (especially the rules
deploy or `RULES_KID_READY`) is the one way to silently lock phones out of
their own database.

---

## Step 1 — Ship (no enforcement anywhere)

1. **Worker** deploys automatically on push (`deploy-backends` workflow) —
   it ships `/api/pair/token` and `/api/key` with both `wrangler.toml` vars
   empty:
   - `RULES_KID_READY=""` → `/api/pair/token` answers 503 (`deferred`) and
     the app keeps behaving exactly like v1.20.4.
   - `ENFORCE_APP_CHECK=""` → App Check headers are verified only when
     present.
2. **App v1.21.0** on BOTH phones (full APK on the owner phone, kid APK on
   every kid phone). Update happens over-the-top of v1.20.4; no manual
   steps anywhere:
   - kid phone: signs in as today (pairing channel), then tries
     `/api/pair/token` on every presence tick — it defers (503) until you
     flip the flag in step 3. Zero UX change.
   - both phones: fetch their enc3 media key from `/api/key` on first
     launch with network; cache it Keystore-wrapped on disk; offline first
     launches keep writing enc2/enc1 exactly like v1.20.4.

## Step 2 — Old media: dual-path decode (nothing to re-upload)

The owner's app decodes ALL wire generations, newest first — `enc3` → `enc2`
→ `enc1` → plain base64 — so every stored blob from v1.5.2 onwards keeps
opening after the update. Old blobs are NOT rewritten: the existing
consume-and-wipe flow (payload fields deleted once the owner's phone saved
the media locally; 24 h signal TTL; live-chunk docs deleted as consumed)
drains them naturally. The verify-then-delete discipline already applies
everywhere a blob is re-written: the new enc3 copy is only trusted after a
successful round-trip, and the old field is never dropped before that.

A new device key is only ever created through the Worker's atomic
commit-with-precondition, so two racing phones can never end up on different
keys (the loser reads the winner's key back) — the one unrecoverable
failure mode (kid encrypts under a key the owner never sees) is designed
out.

## Step 3 — Tighten (only after EVERY phone shows v1.21.0+)

Check first: Firebase console → Firestore → devices — every kid phone's
`appVersion` starts with `1.21.0`. Then, in this order:

1. **Deploy the kid-aware rules** — GitHub → Actions → "Deploy Backends" →
   Run workflow with `deploy_rules=true`. (The workflow substitutes the
   `OWNER_EMAIL` secret into `__OWNER_EMAIL__`.) Safe for every phone:
   unpaired/unupdated kid phones still hold the shared owner session, which
   the rules keep accepting (`isOwner`).
2. **Flip `RULES_KID_READY`**: edit `cloudflare-backend/wrangler.toml`
   (`RULES_KID_READY = "1"`), push — the workflow auto-deploys the Worker.
   Within one presence tick (≤15 min) every kid phone swaps its session for
   the paired `{ role:"kid", did }` token. From then on:
   - a kid session can write/read/delete only its OWN device doc, its OWN
     commands/results, and its OWN live chunks (did-stamped + parent-signal
     get()); it can never touch another device's docs or the device list;
   - its media payloads are `enc3` under its OWN device key — it cannot
     decrypt any other device's blobs even though kid sessions may LIST the
     signals collection (that list permission is what keeps the fallback
     listener + catch-up delivery paths working on Chinese ROMs; payload
     secrecy across devices is enforced by the per-device keys, not by
     list denial);
   - `/api/turn` accepts the paired kid session (no email claim after the
     swap — without that branch realtime would silently lose its relay).
3. **App Check — DO NOT enforce (sideloaded distribution)**. The app ships
   the Play Integrity provider and sends `X-Firebase-AppCheck` when it can,
   but Play Integrity only issues verifiable tokens for apps distributed
   **through Google Play** — this app is sideloaded (GitHub releases), so
   its attestation requests fail and the header stays empty. That is fine:
   the Worker runs in observation mode (`ENFORCE_APP_CHECK = ""`), which
   means the missing header is simply not required. **Never flip
   `ENFORCE_APP_CHECK = "1"`** while the app is sideloaded — it would 403
   every phone at `/api/pair/token` + `/api/key` (pairing and key material)
   and break the whole fleet. The same goes for Firestore App Check
   enforcement in the console. If real App Check is ever wanted, the paths
   are: publish the app to Play (then register with the rotated cert
   SHA-256 `9C:D0:F9:F5:0B:B0:05:11:CF:A1:41:10:13:EF:6D:30:C7:4A:46:F1:45:8D:99:D5:94:11:18:86:8F:4B:D6:20`),
   or switch the provider to reCAPTCHA Enterprise (needs a GCP billing
   account this project does not have). Until then the actual security
   boundary remains what it is today: the locked owner-account Firestore
   rules, the RSA-encrypted pairing channel, and the service-account-bound
   Worker routes.
4. ~~**Flip `ENFORCE_APP_CHECK`**~~ — see step 3: keep it `""` (observation
   mode) while the app is sideloaded.
5. Optional last hardening: Firebase console → App Check → Firestore →
   Enforce — same answer as step 3: do NOT while sideloaded.

## Step 4 — Remove the legacy keys (weeks later)

Run the census (needs a service-account key with Firestore read — the same
`SERVICE_ACCOUNT` JSON the Worker holds):

```bash
node scripts/count-legacy-payloads.mjs /path/to/service-account.json
```

When it reports **ZERO** enc1/enc2/plain payloads:

- delete the three blocks marked `FIX 4 removal block` in
  `PayloadCrypto.kt` (`legacyKey()`, `decodeV2`, `decodeV1` — plus the
  `enc2`/`enc1` write fallbacks in `encryptToPayload` and `setDerivedKey`),
- drop `deriveKeyFromPassword` from the account sign-in path,
- keep `decodePlain` only as long as pre-v1.5.2 blobs can exist.

Until it reports zero, the legacy paths MUST stay — removing them earlier
makes the owner's own old recordings/photos permanently unreadable.

---

## What changed under the hood (developer notes)

- `PayloadCrypto`: `enc3:<deviceId>#<hex8>:<iv‖ct>` under the device's own
  server key; primary key = this phone's (enc3 writes), map = every device
  (owner decode). decode order enc3 → enc2 → enc1 → plain.
- `MediaKeyStore`: own key (`/api/key?did=<deviceId>`), owner bulk
  (`?did=all`), Keystore-wrapped disk cache, per-tick retry.
- `PairingGate`: `/api/pair/token` + `signInWithCustomToken`; 503/5xx/offline
  = quiet defer, v1.20.4 behavior meanwhile; re-installs re-link through the
  existing pairing channel, then re-pair on the next tick.
- `writeLiveChunk`: stamps `did` (writer's deviceId) — the rules' kid branch
  requires did == the did claim AND the parent signal doc to target the
  writer; the delete branch lets a kid sweep its OWN leftovers only.
- Worker: `/api/pair/token` (custom-token mint, `RULES_KID_READY` gate,
  appType=="kid" only, same uid), `/api/key` (per-device, atomic create,
  kid scope forced to its own did), `/api/turn` kid acceptance,
  `verifyIdToken` surfaces role/did, `appCheckOk` helper.
- v1.21.2 (pre-flip audit fix, worker-only): `/api/turn` verifies with
  `requireEmail:false` — the v1.21.0 kid branch was unreachable behind the
  email-claim requirement (a kid ID token without an email claim was 403'd
  before `kidOk` could run; realtime would have lost the TURN relay after
  the swap). `/api/send` now also hard-rejects `role:"kid"` tokens, which
  can otherwise pass the owner-email check when the custom-token session
  inherits the shared account's email claim. No APK change — deploy is the
  normal Worker push.
- Rules: `isKid()/myDid()` branches; `config/*` denied to all clients;
  signals list stays open to kid sessions (delivery-path compatibility),
  payload secrecy via per-device keys; rt_sessions kid access is bound to
  the session's `targetDid` with owner-owned fields frozen since v1.22.3
  (audit H1 — NOTE: this binding is in the repo rules only until the
  rules deploy gap above is closed).

## Threat-model summary (after full rollout)

| Scenario | Before v1.21.0 | After step 4 |
|---|---|---|
| Kid phone stolen / session extracted | Holds the shared OWNER account — full read/write on every device | Kid-scoped: writes its own results only; cannot read/delete other devices' docs; realtime TURN works; owner wipes remotely as usual |
| Kid phone decompiled + key extracted | One shared key (password-derived) decrypts EVERY device's media | Only its OWN device's key — other kids' blobs stay ciphertext |
| Firestore database dumped | Readable after deriving the key from the (possibly weak) account password | Keys live in `config/media_key_{did}`, unreachable by rules; every device a different key |
| Scripted client against the Worker | Accepted (only needed a valid ID token) | Needs a genuine APK (App Check) — a minted ID token alone no longer gets TURN credentials or key material once `ENFORCE_APP_CHECK=1` |
| APK decompiled | Static enc1 key inside the binary | No keys in the APK at all after the fix-4 removal |

Documented residuals (accepted): kid sessions can LIST signals (metadata of
other devices' commands is visible — not their media; payload secrecy is the
per-device enc3 keys); App Check is a high wall, not a mathematical one
(rooted devices can attempt hooking — the per-device keys still bound the
damage). The rt_sessions shared-writability residual was CLOSED by the
v1.22.3 audit H1 binding — in the repo rules; see "Deployed rules state"
at the top for the production gap and how to close it.

## google-services.json is committed on purpose (v1.23.12 note)

`app/google-services.json` is tracked in git (force-added when CI first
needed it) and the old `.gitignore` rule contradicting that is removed.
This is intentional and safe **as long as one console setting is verified**:
the file contains the Firebase Android API key (`AIza…`), which Google
treats as a PUBLIC client identifier — it is embedded in every distributed
APK by design, so committing it adds zero exposure.

**Action for the operator (one-time):** in the Firebase console →
Project settings → Cloud messaging (or Google Cloud console → Credentials),
confirm that API key is restricted to *Android apps* of this project's
package name + the release signing SHA-1 (the rotation history is in
BUILD_RELEASE.md). A package+SHA-1-restricted Android key cannot be abused
from another app or from scripts. If it is unrestricted, restrict it — that
is the actual protection, not gitignore.
