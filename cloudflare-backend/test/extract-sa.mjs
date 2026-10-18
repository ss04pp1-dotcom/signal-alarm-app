/**
 * Standalone: print the Firebase service-account JSON (single line) as it
 * is embedded in vercel-backend/api/send.js.
 *
 * Used ONLY by the GitHub Actions deploy workflow as a fallback when the
 * SERVICE_ACCOUNT repository secret is not set — the private repo already
 * carries this key inside send.js, so the user can skip pasting the JSON
 * as a separate secret if they prefer.
 *
 * Run from cloudflare-backend/:  node test/extract-sa.mjs
 * Exit 1 with a clear message when the key cannot be found (e.g. after a
 * future cleanup removes it from send.js — then set the SERVICE_ACCOUNT
 * GitHub secret instead).
 */
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
const sendJs = readFileSync(join(here, '..', '..', 'vercel-backend', 'api', 'send.js'), 'utf8');
const m = sendJs.match(/const serviceAccount = (\{[\s\S]*?\n\});/);
if (!m) {
  console.error('extract-sa: serviceAccount object not found in vercel-backend/api/send.js');
  console.error('  -> set the SERVICE_ACCOUNT GitHub repository secret instead.');
  process.exit(1);
}
const sa = JSON.parse(m[1]);
if (!sa.project_id || !sa.client_email || !String(sa.private_key).includes('PRIVATE KEY')) {
  console.error('extract-sa: extracted service account is incomplete');
  process.exit(1);
}
process.stdout.write(JSON.stringify(sa));
