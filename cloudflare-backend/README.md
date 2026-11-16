# Cloudflare Worker push backend

Drop-in replacement for `vercel-backend/api/send.js` — same request, same
responses, same signal-status semantics. The backend URLs are FIXED in the
app since v1.10.5 (Constants.kt — no Settings field anywhere): the app
fires BOTH backends per signal, the Worker primary and Vercel as backup.
This README covers deploying/operating the Worker itself.

## Why a second backend?

| | Vercel (current default) | Cloudflare Worker (this) |
|---|---|---|
| Reachable from BD ISPs | ❌ `*.vercel.app` is DNS-blocked by several Bangladeshi ISPs (and in KR / MY) — the owner's trigger POST silently fails there | ✅ `*.workers.dev` currently not blocked in BD |
| Cold start | 1–3 s on the Hobby plan (first request after idle) | ~0 ms (V8 isolates) |
| Free tier | 100 GB-h serverless | 100,000 requests/day (this app uses a few dozen) |
| `firebase-admin` SDK | ✅ full support | ❌ not supported on Workers — this Worker uses the Firestore + FCM **REST APIs** with a WebCrypto-minted service-account OAuth token instead (zero npm dependencies) |
| Shared-domain block risk | Already materialized in BD/KR/MY | Exists in principle (`workers.dev` is also abused by phishers and blocked in a few countries) — if it ever happens, options: custom domain on the Worker, or the Firebase Cloud Function below |

**The only option immune to every ISP block** is the Firebase Cloud
Function already sitting in `functions/src/index.js` (`onSignalCreated` —
it triggers on the Firestore write itself, so the owner's phone never
makes an HTTP call at all). Deploy it with:

```
firebase deploy --only functions
```

Requires the Firebase Blaze plan (card on file; free tier still covers
this app's usage — 2M invocations/month). Deploying it does NOT conflict
with either HTTP backend: the app dedupes double pushes on the receiving
phone (mutex-protected, v1.10.1).

## Deploy the Worker (free, no card, ~5 minutes)

### Option A — GitHub Actions auto-deploy (recommended)

The repository already contains the workflow (`.github/workflows/deploy-worker.yml`):
every push that changes `cloudflare-backend/**` redeploys the Worker
automatically, and it can also be run manually from the Actions tab.

**One-time setup — add 2 GitHub secrets** (repo → Settings → Secrets and
variables → Actions → New repository secret):

| Secret | Where to get it |
|---|---|
| `CLOUDFLARE_API_TOKEN` | Cloudflare dashboard → My Profile (top right) → **API Tokens** → Create Token → use the **"Edit Cloudflare Workers" template** → Continue → Create Token → copy |
| `CLOUDFLARE_ACCOUNT_ID` | Cloudflare dashboard → **Workers & Pages** → right sidebar **Account ID** (32 hex characters) |

The `SERVICE_ACCOUNT` secret is REQUIRED — the deploy workflow
**hard-fails without it** (since 2026-10-19 the old key that used to be
embedded in `vercel-backend/api/send.js` was removed from the repo and
disabled at Google after GitHub secret scanning flagged it). Add it as a
GitHub secret containing the whole JSON (Firebase console → Project
settings → Service accounts → Generate new private key), together with
`OWNER_EMAIL` (the shared owner account's email). The workflow also
auto-creates and binds the TURN key pair and smoke-tests the deployed
URL — the probe accepts `401` (unauthenticated) or `404` (authenticated
but unknown signal), either proving the Worker is alive.

### Option B — manual deploy (from this folder, Node 18+)

1. **Cloudflare account** — sign up at https://dash.cloudflare.com (free).
2. **Deploy**:

   ```bash
   npx wrangler login          # opens browser, authorizes wrangler
   npx wrangler secret put SERVICE_ACCOUNT
   #   -> paste the ENTIRE service-account JSON (same file used by
   #      vercel-backend/api/send.js — Firebase console → Project settings →
   #      Service accounts → "Generate new private key"), then Enter
   npx wrangler deploy
   ```

### After either option

1. The deployed URL (Actions log or wrangler output), e.g.
   `https://signal-alarm-push.<your-subdomain>.workers.dev`, is used by
   the app as the fixed primary push endpoint (`…/api/send` — any path
   works, the Worker is path-agnostic). Since v1.10.4 BOTH this Worker and
   the default Vercel backend fire per signal; nothing is pasted anywhere.
2. **Test** (any machine):

   ```bash
   # should print 401 {"error":"unauthorized: missing_token"} — the
   # endpoint is fully authenticated (v1.18.0+), so this only proves the
   # Worker is alive; the CI probe accepts 401 or 404 for the same reason.
   curl -X POST https://signal-alarm-push.<your-subdomain>.workers.dev/api/send \
        -H "Content-Type: application/json" -d '{"signalId":"probe-test"}'
   ```

Then send a real signal from the owner app and confirm the status turns
"delivered" within seconds.

## Local development

```bash
npm install
echo '{"type":"service_account","project_id":"signalalarm", ...}' > .dev.vars   # service-account JSON (git-ignored)
npx wrangler dev   # http://127.0.0.1:8787
```

## Security notes

- `SERVICE_ACCOUNT` + `OWNER_EMAIL` are Wrangler/GitHub **secrets** —
  neither is stored in this repo (the Vercel copy's embedded key was
  removed 2026-10-19 and the key itself disabled at Google; the dead key
  remains in git history, which is one reason the repo must stay private).
- The key grants Firestore read/write + FCM send for the whole Firebase
  project. Repo is **private** — keep it that way.
- The Worker does not log the FCM token or message bodies.
- Every route is AUTHENTICATED (v1.18.0+): a valid Firebase ID token whose
  email matches `OWNER_EMAIL` (with kid-role sessions rejected since
  v1.21.2/v1.21.4), plus per-identity rate limits and App Check
  (verified when present, required after `ENFORCE_APP_CHECK='1'`).

## R2 media lane (RT-G, 2026-11-16)

`wrangler.toml` ships the `MEDIA_R2` binding (`signal-alarm-media` bucket)
and `deploy-backends.yml` ensures the bucket exists right before
`wrangler deploy`. The lane is deliberately OPTIONAL at deploy time:
when the Cloudflare token cannot list/create the bucket the workflow
strips the binding, deploys anyway, and `/api/media/*` keeps answering
`503 r2_not_configured` (the fail-open doctrine `RATE_LIMIT_KV` got in
v1.23.7). Deploy #76 (6cc6e10) hit exactly that branch — the token lacks
R2 access; the step now prints Cloudflare's own error body on failure so
the next run names the blocker (token permission vs account activation).
