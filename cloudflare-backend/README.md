# Cloudflare Worker push backend

Drop-in replacement for `vercel-backend/api/send.js` — same request, same
responses, same signal-status semantics. No app update needed: after
deploying, paste the Worker URL into the OWNER app's
**Settings → Backend URL** field and every signal push goes through
Cloudflare instead of Vercel.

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

1. **Cloudflare account** — sign up at https://dash.cloudflare.com (free).
2. **Deploy** (from this folder, Node 18+):

   ```bash
   npx wrangler login          # opens browser, authorizes wrangler
   npx wrangler secret put SERVICE_ACCOUNT
   #   -> paste the ENTIRE service-account JSON (same file used by
   #      vercel-backend/api/send.js — Firebase console → Project settings →
   #      Service accounts → "Generate new private key"), then Enter
   npx wrangler deploy
   ```

3. **Copy the printed URL**, e.g.
   `https://signal-alarm-push.<your-subdomain>.workers.dev`
4. **Owner app** → Settings → Backend URL →
   `https://signal-alarm-push.<your-subdomain>.workers.dev/api/send`
   (any path works — the Worker is path-agnostic — but keeping `/api/send`
   matches the app's display logic).
5. **Test** (any machine):

   ```bash
   # should print {"error":"Signal not found"} — proves the Worker is alive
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

- `SERVICE_ACCOUNT` is a Wrangler **secret** — it is NOT stored in this
  repo (unlike the Vercel copy, which embeds the key in `send.js`; that
  file predates this cleanup — treat the key as sensitive, rotate it if
  the repo ever goes public).
- The key grants Firestore read/write + FCM send for the whole Firebase
  project. Repo is **private** — keep it that way while keys are inside.
- The Worker does not log the FCM token or message bodies.
- Endpoint is unauthenticated (same as the Vercel one): it only accepts a
  `signalId` of an existing signal doc and can only push to the device
  that signal already targets. Rate-limit consideration: free Workers
  tier handles 100k req/day; if abuse ever matters, add a shared-secret
  header check (`env.SHARED_SECRET`) in `worker.js`.
