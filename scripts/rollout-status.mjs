#!/usr/bin/env node
/**
 * scripts/rollout-status.mjs — v1.21.1 rollout status, the operator's single
 * pane of glass for the docs/SECURITY.md step-3/step-4 rollout. READ-ONLY
 * against the project (plus one idempotent App Check registration attempt).
 *
 * Usage (needs the service-account key — the same one the Worker holds):
 *   node scripts/rollout-status.mjs /tmp/sa.json
 *
 * Sections:
 *   1. devices        — per phone: appVersion, appType, accountLinked,
 *                       pairedAt (fix-1 session swap DONE), pairAppCheck,
 *                       lastSeen freshness (lockout detector), lastPollAt.
 *   2. rollout_watch  — the Worker's did=all App Check heartbeat (the
 *                       ENFORCE_APP_CHECK pre-flight signal).
 *   3. App Check      — Play Integrity registration state (+ one idempotent
 *                       registration attempt) and whether this service
 *                       account can call verifyAppCheckToken (the Worker's
 *                       appCheckOk needs the same authority).
 *   4. Worker flags   — unauthenticated probes: /api/pair/token 503 (gate
 *                       OFF) vs 401 (RULES_KID_READY flipped), /api/key 401.
 *   5. VERDICT        — which SECURITY.md steps are ready right now.
 *
 * Zero npm dependencies: Firestore/Firebase/AppCheck all via REST with a
 * minted OAuth token, exactly like the Worker does.
 */
'use strict';

import fs from 'fs';
import crypto from 'crypto';

const saPath = process.argv[2];
if (!saPath) {
  console.error('Usage: node scripts/rollout-status.mjs <service-account.json>');
  process.exit(2);
}
const sa = JSON.parse(fs.readFileSync(saPath, 'utf8'));
const PID = sa.project_id;

// The Android app id (same file the Gradle plugin consumes).
const gs = JSON.parse(fs.readFileSync('app/google-services.json', 'utf8'));
const APP_ID = gs.client
  .map((c) => c.client_info)
  .map((c) => c.mobilesdk_app_id)
  .find((id) => typeof id === 'string' && id.length > 0);

// Worker base URL (single hardcoded deployment; keep in sync with
// app/.../util/Constants.kt PAIR_TOKEN_URL).
const WORKER = 'https://signal-alarm-push.salman61902.workers.dev';

function b64UrlEncode(bytes) {
  let bin = '';
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return Buffer.from(bin, 'binary').toString('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function getAccessToken(scope) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'RS256', typ: 'JWT' };
  const claims = {
    iss: sa.client_email,
    scope,
    aud: 'https://oauth2.googleapis.com/token',
    iat: now - 60,
    exp: now + 3600,
  };
  const enc = new TextEncoder();
  const unsigned =
    b64UrlEncode(enc.encode(JSON.stringify(header))) +
    '.' + b64UrlEncode(enc.encode(JSON.stringify(claims)));
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  const pem = sa.private_key
    .replace('-----BEGIN PRIVATE KEY-----', '')
    .replace('-----END PRIVATE KEY-----', '')
    .replace(/\s+/g, '');
  const der = Buffer.from(pem, 'base64');
  const fullPem = '-----BEGIN PRIVATE KEY-----\n' +
    der.toString('base64').replace(/(.{64})/g, '$1\n') +
    '\n-----END PRIVATE KEY-----\n';
  const sig = signer.sign(fullPem);
  const res = await fetch('https://oauth2.googleapis.com/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
      assertion: unsigned + '.' + b64UrlEncode(sig),
    }),
  });
  if (!res.ok) throw new Error('oauth_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  const tok = await res.json();
  if (!tok.access_token) throw new Error('oauth_failed: no access_token');
  return tok.access_token;
}

function flatten(v) {
  if (!v || typeof v !== 'object') return undefined;
  if ('stringValue' in v) return v.stringValue;
  if ('booleanValue' in v) return v.booleanValue;
  if ('integerValue' in v) return Number(v.integerValue);
  if ('doubleValue' in v) return Number(v.doubleValue);
  if ('timestampValue' in v) return v.timestampValue;
  return undefined;
}

async function runQuery(token, structuredQuery) {
  const res = await fetch(
    'https://firestore.googleapis.com/v1/projects/' + encodeURIComponent(PID) +
      '/databases/(default)/documents:runQuery',
    {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
      body: JSON.stringify({ structuredQuery }),
    }
  );
  if (!res.ok) throw new Error('query_failed: ' + res.status + ' ' + (await res.text()).slice(0, 200));
  const rows = await res.json();
  const out = [];
  for (const row of Array.isArray(rows) ? rows : []) {
    if (row && row.document && row.document.name) {
      const fields = {};
      for (const [k, v] of Object.entries(row.document.fields || {})) {
        const f = flatten(v);
        if (f !== undefined) fields[k] = f;
      }
      out.push({ id: row.document.name.split('/').pop(), fields });
    }
  }
  return out;
}

function ageMin(iso) {
  if (!iso) return null;
  const t = Date.parse(iso);
  if (Number.isNaN(t)) return null;
  return Math.round((Date.now() - t) / 60000);
}

async function main() {
  const token = await getAccessToken('https://www.googleapis.com/auth/cloud-platform');

  // ---- 1. devices ----------------------------------------------------------
  const devices = await runQuery(token, { from: [{ collectionId: 'devices' }], limit: 500 });
  console.log('=== 1. devices (' + devices.length + ') ===');
  console.log('ver   | type | linked | paired (fix-1 swap)          | appCheck on mint | lastSeen | name');
  for (const d of devices) {
    const f = d.fields;
    const pairedTxt = f.pairedAt
      ? 'YES @ ' + f.pairedAt + ' (' + ageMin(f.pairedAt) + 'm ago)'
      : 'no';
    console.log(
      String(f.appVersion || '?').padEnd(5) + ' | ' +
      String(f.appType || '?').padEnd(4) + ' | ' +
      String(f.accountLinked === true ? 'yes' : (f.accountLinked === false ? 'NO' : '?')).padEnd(6) + ' | ' +
      pairedTxt.padEnd(28) + ' | ' +
      String(f.pairAppCheck || '-').padEnd(16) + ' | ' +
      String(f.lastSeen ? (ageMin(f.lastSeen) + 'm') : '?').padEnd(8) + ' | ' +
      String(f.name || f.deviceName || d.id)
    );
  }

  // ---- 1b. per-device pairing diagnostics (v1.22.24) ------------------------
  // WHY: after the RULES_KID_READY flip, "pairedAt stamped: 0" on linked kid
  // phones needs a root cause from the DOC side: which linking model the doc
  // carries (pairing channel vs old direct-account model), whether the mint
  // stamp fields exist at all, and how fresh the pairing-channel poll is.
  console.log('\n=== 1b. pairing diagnostics (per device) ===');
  for (const d of devices) {
    const f = d.fields;
    if (f.appType !== 'kid') continue;
    console.log('--- ' + (f.name || f.deviceName || d.id) + ' (id ' + d.id + ') ---');
    console.log('  pairAnonUid  : ' + (f.pairAnonUid ? 'present (' + String(f.pairAnonUid).slice(0, 10) + '...)' : 'MISSING (pre-channel doc: old direct-account model)'));
    console.log('  ownerUid     : ' + (f.ownerUid ? 'present (' + String(f.ownerUid).slice(0, 10) + '...)' : 'missing'));
    console.log('  pairedAt     : ' + (f.pairedAt || 'never'));
    console.log('  pairAppCheck : ' + (f.pairAppCheck || 'never minted'));
    console.log('  lastPollAt   : ' + (f.lastPollAt ? f.lastPollAt + ' (' + ageMin(f.lastPollAt) + 'm ago)' : 'never'));
    console.log('  rebindAt     : ' + (f.rebindAt ? f.rebindAt + ' (' + ageMin(f.rebindAt) + 'm ago)' : 'never'));
    console.log('  fcmToken     : ' + (f.fcmToken ? 'set (' + String(f.fcmToken).length + ' chars)' : (f.fcmToken === '' ? 'EMPTY STRING' : 'missing')));
    // v1.23.33 (audit L-87): linkedEmail is printed MASKED — pre-H-04 docs
    // carry the FULL account email, and this output lands in CI logs.
    const le = String(f.linkedEmail || '');
    const leMasked = !le
      ? 'missing'
      : (le.includes('@')
          ? le.slice(0, 1) + '•••@' + (le.slice(le.indexOf('@') + 1).includes('.') ? '•••' + le.slice(le.lastIndexOf('.')) : '•••')
          : 'present (unmasked legacy value, len ' + le.length + ')');
    console.log('  linkedEmail  : ' + leMasked);
    console.log('  createdAt    : ' + (f.createdAt || 'missing'));
    console.log('  doc fields   : ' + Object.keys(f).sort().join(', '));
  }

  // ---- 1c. media-key docs (when did /api/key last WORK?) --------------------
  // The owner phone calls /api/key?did=all on every presence tick; a working
  // call (re)writes config/rollout_watch. If rollout_watch is missing while
  // the owner phone ticks, the /api/key owner-email check is failing — and
  // /api/pair/token has the SAME check. The media_key_* docs' updateTimes
  // tell us when /api/key last succeeded.
  console.log('\n=== 1c. config docs (media keys + rollout_watch) ===');
  const cfg = await runQuery(token, { from: [{ collectionId: 'config' }], limit: 500 });
  for (const d of cfg) {
    const f = d.fields;
    const created = f.createdAt || f.keyAllAt || null;
    console.log(
      d.id.padEnd(34) + ' | createdAt: ' +
      String(created ? (created + ' (' + ageMin(created) + 'm ago)') : 'n/a').padEnd(34) +
      ' | fields: ' + Object.keys(f).sort().join(', ')
    );
  }

  // ---- 2. rollout_watch ----------------------------------------------------
  console.log('\n=== 2. rollout_watch (Worker did=all App Check heartbeat) ===');
  const watch = await fetch(
    'https://firestore.googleapis.com/v1/projects/' + encodeURIComponent(PID) +
      '/databases/(default)/documents/config/rollout_watch',
    { headers: { Authorization: 'Bearer ' + token } }
  );
  if (watch.ok) {
    const doc = await watch.json();
    const f = {};
    for (const [k, v] of Object.entries((doc.fields || {}))) {
      const x = flatten(v);
      if (x !== undefined) f[k] = x;
    }
    console.log('keyAllAt     :', f.keyAllAt || '(never)', f.keyAllAt ? '(' + ageMin(f.keyAllAt) + 'm ago)' : '');
    console.log('keyAllAppCheck:', f.keyAllAppCheck || '(never)');
  } else {
    console.log('not written yet (no did=all call recorded so far)');
  }

  // ---- 3. App Check ---------------------------------------------------------
  console.log('\n=== 3. App Check (Play Integrity) ===');
  const piRes = await fetch(
    'https://firebaseappcheck.googleapis.com/v1/projects/' + encodeURIComponent(PID) +
      '/apps/' + encodeURIComponent(APP_ID) + '/playIntegrityConfig',
    { headers: { Authorization: 'Bearer ' + token } }
  );
  if (piRes.ok) {
    const cfg = await piRes.json();
    const registered = !!(cfg && cfg.name && String(cfg.name).includes('playIntegrityConfig'));
    console.log(registered
      ? 'Play Integrity : REGISTERED (' + cfg.name + ')'
      : 'Play Integrity : not registered (empty config)');
  } else {
    console.log('Play Integrity : cannot read via this service account (HTTP ' + piRes.status + ') —');
    console.log('                 registration state is confirmed EMPIRICALLY by rollout_watch');
    console.log('                 (keyAllAppCheck=header-verified) after the console step in');
    console.log('                 docs/SECURITY.md 3.3.');
  }
  // NOTE (v1.21.1): the Worker verifies App Check tokens LOCALLY against the
  // public JWKS (https://firebaseappcheck.googleapis.com/v1/jwks) — the same
  // public Google keys the Admin SDK uses. No IAM role is needed; the old
  // verifyAppCheckToken REST call is gone (this service account got 403 on
  // it, which would have rejected every PRESENT header as unverified).

  // ---- 4. Worker flag probes ------------------------------------------------
  console.log('\n=== 4. Worker flag probes (unauthenticated) ===');
  const pt = await fetch(WORKER + '/api/pair/token', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ deviceId: 'ci-probe' }),
  });
  const ptBody = await pt.text();
  let kidReady = false;
  if (pt.status === 503) {
    console.log('/api/pair/token : 503 ' + ptBody + '  -> RULES_KID_READY is OFF (pairing deferred)');
  } else if (pt.status === 401) {
    console.log('/api/pair/token : 401 (unauth)  -> RULES_KID_READY is ON (gate passed, auth required)');
    kidReady = true;
  } else {
    console.log('/api/pair/token : HTTP ' + pt.status + ' ' + ptBody.slice(0, 120));
  }
  const key = await fetch(WORKER + '/api/key?did=ci-probe');
  console.log('/api/key       : HTTP ' + key.status + ' (expect 401 unauth)');
  const turn = await fetch(WORKER + '/api/turn');
  console.log('/api/turn      : HTTP ' + turn.status + ' (expect 403 no header)');

  // ---- 5. VERDICT -----------------------------------------------------------
  console.log('\n=== 5. VERDICT (docs/SECURITY.md order) ===');
  const on120 = devices.filter((d) => String(d.fields.appVersion || '').startsWith('1.21'));
  const kids = devices.filter((d) => d.fields.appType === 'kid');
  const kidsLinked = kids.filter((d) => d.fields.accountLinked === true);
  const kidsPaired = kids.filter((d) => d.fields.pairedAt);
  const stale = devices.filter((d) => {
    const a = ageMin(d.fields.lastSeen);
    return a !== null && a > 60;
  });
  console.log('phones on v1.21.x : ' + on120.length + '/' + devices.length);
  console.log('kid phones        : ' + kids.length + ' | linked: ' + kidsLinked.length + ' | pairedAt stamped: ' + kidsPaired.length);
  if (stale.length) {
    console.log('WARNING — lastSeen >60m stale on: ' + stale.map((d) => d.id).join(', ') + ' (check that phone)');
  } else {
    console.log('lastSeen freshness: all devices seen within 60m');
  }
  console.log('RULES_KID_READY   : ' + (kidReady ? 'ON' : 'OFF'));
  console.log('');
  console.log('Next step:');
  if (on120.length < devices.length) {
    console.log('  -> update the remaining phone(s) to v1.21.1 first (GitHub release), then re-run this status.');
  } else if (!kidReady) {
    console.log('  -> deploy the kid-aware rules (Deploy Backends workflow, deploy_rules=true), then flip RULES_KID_READY=1.');
  } else {
    console.log('  -> watch devices.pairedAt + rollout_watch; flip ENFORCE_APP_CHECK=1 only while keyAllAppCheck=header-verified.');
  }
}

main().catch((e) => { console.error('rollout-status failed:', e && e.message ? e.message : e); process.exit(1); });
