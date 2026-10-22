#!/usr/bin/env node
/**
 * scripts/count-legacy-payloads.js — v1.21.0 security fix 4 gate.
 * ---------------------------------------------------------------------------
 * Counts how much pre-v1.21.0 ciphertext is still sitting in the /signals
 * collection (any field of the five payload slots, on full docs AND hybrid
 * live-chunk docs). When this reports ZERO across the project:
 *
 *   -> the legacy enc1 static key + the enc2 derived-key path can be
 *      DELETED from PayloadCrypto.kt (the three blocks marked
 *      "FIX 4 removal block"), and new phones can drop the enc2/enc1 write
 *      fallbacks. Until then they MUST stay: every stored v1.5.2..v1.20.4
 *      blob would become permanently unreadable for the owner.
 *
 * Usage (needs a service-account key — the same one the Worker holds):
 *   node scripts/count-legacy-payloads.js /path/to/service-account.json
 *
 * Zero npm dependencies: talks to Firestore through the REST API with a
 * minted OAuth token, exactly like the Worker does.
 */
'use strict';

const fs = require('fs');
const crypto = require('crypto');

const saPath = process.argv[2];
if (!saPath) {
  console.error('Usage: node scripts/count-legacy-payloads.js <service-account.json>');
  process.exit(2);
}
const sa = JSON.parse(fs.readFileSync(saPath, 'utf8'));
const PID = sa.project_id;

const FIELDS = [
  'audioBase64', 'frontImageBase64', 'backImageBase64',
  'screenshotBase64', 'data',
];

function b64UrlEncode(bytes) {
  let bin = '';
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return Buffer.from(bin, 'binary').toString('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

async function getAccessToken() {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: 'RS256', typ: 'JWT' };
  const claims = {
    iss: sa.client_email,
    scope: 'https://www.googleapis.com/auth/datastore',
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
  // Node's createSign accepts the raw PEM too; build it for clarity.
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
        if ('stringValue' in v) fields[k] = v.stringValue;
        else if ('booleanValue' in v) fields[k] = v.booleanValue;
        else if ('integerValue' in v) fields[k] = Number(v.integerValue);
        else if ('doubleValue' in v) fields[k] = Number(v.doubleValue);
        else if ('timestampValue' in v) fields[k] = v.timestampValue;
      }
      out.push({ id: row.document.name.split('/').pop(), fields });
    }
  }
  return out;
}

(async () => {
  const token = await getAccessToken();
  const rows = await runQuery(token, { from: [{ collectionId: 'signals' }], limit: 5000 });
  let enc3 = 0, enc2 = 0, enc1 = 0, plain = 0;
  const samples = [];
  for (const r of rows) {
    for (const f of FIELDS) {
      const v = r.fields[f];
      if (typeof v !== 'string' || v === '') continue;
      if (v.startsWith('enc3:')) enc3++;
      else if (v.startsWith('enc2:')) { enc2++; if (samples.length < 5) samples.push(r.id + '.' + f + ' (enc2)'); }
      else if (v.startsWith('enc1:')) { enc1++; if (samples.length < 5) samples.push(r.id + '.' + f + ' (enc1)'); }
      else { plain++; if (samples.length < 5) samples.push(r.id + '.' + f + ' (plain)'); }
    }
  }
  console.log('=== legacy media payload census (fix 4 gate) ===');
  console.log('docs scanned            :', rows.length);
  console.log('  enc3 (v1.21.0 server) :', enc3);
  console.log('  enc2 (v1.18-v1.20)    :', enc2);
  console.log('  enc1 (v1.5-v1.17)     :', enc1);
  console.log('  plain base64 (ancient):', plain);
  if (samples.length) console.log('samples:', samples.join(', '));
  const legacy = enc1 + enc2 + plain;
  console.log(legacy === 0
    ? 'ZERO legacy payloads — safe to remove the enc1/enc2 key paths from PayloadCrypto.kt.'
    : 'NOT ready: keep the legacy decode paths until this is ZERO (' + legacy + ' remaining).');
  process.exit(0);
})().catch((e) => { console.error(e && e.message ? e.message : e); process.exit(1); });
