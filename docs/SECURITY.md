# Security model & rollout order (docs/SECURITY.md)

<!-- Round 2 fix (build#4): this file is referenced by firestore.rules, the
     Worker (src/worker.js), wrangler.toml, deploy-backends.yml, SignalApp.kt
     and RealtimeSignaling.kt but had gone missing from the tree — every one
     of those pointers dangled. Restored as a consolidation of what those
     in-repo sources already document; no new policy is invented here. If
     this file and a source file ever disagree, the SOURCE file wins. -->

## The model

ONE shared owner account (email + password) is signed in on BOTH phones
(`OWNER_EMAIL` in the Worker/Vercel env — the Worker fails closed without it).
Firestore rules authorize that account, PLUS (since v1.21.0) PAIRED KID
SESSIONS: a kid (sold-device) phone that completed pairing swapped its session
for a custom token carrying `{ role: "kid", did: <deviceId> }` (minted by the
Worker's `/api/pair/token`). A kid session is bounded to its OWN device /
signal / chunk docs; everyone else — anonymous, any other email, signed-out —
is denied every read and write. See `firestore-rules/firestore.rules`.

## The rollout order (the one way to break it)

Deploying the LOCKED rules is a production security change and is MANUAL
ONLY (`Deploy Backends` workflow, `deploy_rules=true`). The order:

0. Deploy the Worker FIRST — it ships `/api/pair/token`, gated OFF by the
   `RULES_KID_READY` wrangler var (pairing defers with 503 until flipped).
1. Update BOTH phones to v1.21.0+. (The Worker's `/api/pair/token` stays
   gated so no phone swaps its session yet.)
2. Run the `Deploy Backends` workflow with `deploy_rules=true`
   (`OWNER_EMAIL` secret must match the shared account's email). The rules
   tests (Firestore emulator) gate this deploy.
3. Set `RULES_KID_READY='1'` in wrangler.toml and push — kid phones pair
   within one presence tick (<= 15 min). Old unpaired kid phones keep
   working: the shared owner session stays accepted (`isOwner`).
4. Only after EVERY phone runs v1.21.0+: `ENFORCE_APP_CHECK='1'`.

Deploying the rules before the phones can sign in locks them out of their
own database until they complete setup — which is why it can never ride a
push trigger. Realtime sessions add the same ordering constraint: the owner
phone must run the targetDid-aware version BEFORE the tightened rules go
live (old owner docs carry no `targetDid` and the new rules deny kid access
to them).

`RULES_KID_READY` was flipped `'1'` on 2026-10-27 in exactly this order
(kid-aware rules deployed first, CI run 40468628161, 54/54 emulator tests
green).

## App Check

- The app attests silently via Play Integrity on release builds (debug
  builds use the debug factory); tokens ride every Worker call
  (`X-Firebase-AppCheck`). No user action ever.
- The Worker runs App Check in OBSERVATION mode while
  `ENFORCE_APP_CHECK=""` (a bad/absent token only logs).
- ⚠ DO NOT flip `ENFORCE_APP_CHECK='1'` while the app is sideloaded
  (GitHub releases): Play Integrity only attests Play-distributed apps, so
  sideloaded phones produce no valid token and the flag would 403 every
  phone at pairing + key fetch. It only becomes meaningful if the app ever
  ships via Google Play. Same rule for the Vercel function's
  `ENFORCE_APP_CHECK` env var.

## Secrets inventory (GitHub → Settings → Secrets → Actions)

| Secret | Used by |
|---|---|
| `RELEASE_KEYSTORE_B64` + `RELEASE_STORE_PASSWORD` / `RELEASE_KEY_ALIAS` / `RELEASE_KEY_PASSWORD` | build.yml (signed release APKs) |
| `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID` | deploy-backends.yml, worker-tail.yml |
| `SERVICE_ACCOUNT` | deploy-backends.yml, rollout-status.yml |
| `OWNER_EMAIL` | deploy-backends.yml (required — Worker fails closed without it) |
| `TURN_KEY_ID`, `CF_TURN_TOKEN` | deploy-backends.yml (scoped Calls:Edit token; the account-wide token is never bound into the Worker runtime) |
| `VERCEL_TOKEN`, `VERCEL_ORG_ID`, `VERCEL_PROJECT_ID` | deploy-backends.yml (Vercel job; skipped with a warning while unset) |

Signing material never lives in git: the keystore was removed in v1.18.0,
the key itself rotated in v1.22.4 (the old key had leaked into git history).
CI materializes `app/signing/release.keystore` from
`RELEASE_KEYSTORE_B64` on every build and refuses to build without it.

## Key-restriction guidance (google-services.json)

`app/google-services.json` IS committed on purpose: it holds the project's
PUBLIC client identifier (embedded in every built APK by design; Google
does not treat it as a secret). Restrict its API key in the Google Cloud
Console (APIs & Services → Credentials) to the Android clients of this
project and the APIs the app actually uses (Firestore, Firebase Installations,
App Check, Cloud Messaging) — an unrestricted key is the only real exposure
that file carries.
