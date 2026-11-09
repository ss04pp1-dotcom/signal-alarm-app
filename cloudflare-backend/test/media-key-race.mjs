/**
 * v1.23.33 (audit M-65): media-key race test against the REAL worker code.
 *
 * The old "race" coverage in mint-smoke.mjs verified a node:crypto + Map
 * REPLICA of the get-or-create logic — if worker.js's real implementation
 * ever drifted (dropped the currentDocument{exists:false} precondition,
 * forgot the loser's re-read, returned its own key on 409), that suite
 * still passed green. This file imports the ACTUAL worker handler and
 * drives the full /api/key chain:
 *
 *   Bearer JWT verify (JWKS served from our keypair) -> owner/kid gate ->
 *   OAuth mint (mocked token endpoint) -> App Check (observation mode) ->
 *   rate limit (in-memory) -> getOrCreateMediaKey (mocked Firestore with
 *   REAL commit-exists:false semantics: exactly ONE 200, the loser gets
 *   409 ALREADY_EXISTS and must re-read the winner's key).
 *
 * Two concurrent requests for the SAME fresh did must converge on ONE key.
 * Run: node --test test/media-key-race.mjs   (from cloudflare-backend/)
 */
'use strict';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));

// ---------- helpers -----------------------------------------------------------
const enc = new TextEncoder();
const b64Url = (bytes) => {
  const b = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  let bin = '';
  for (let i = 0; i < b.length; i++) bin += String.fromCharCode(b[i]);
  return Buffer.from(bin, 'binary').toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
};

async function genRsa() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const jwk = publicKey.export({ format: 'jwk' });
  jwk.kid = 'test-kid-m65';
  jwk.alg = 'RS256';
  jwk.use = 'sig';
  return { pubJwk: jwk, pem: privateKey.export({ type: 'pkcs8', format: 'pem' }).toString() };
}

async function signJwt(privPem, header, payload) {
  const unsigned = b64Url(enc.encode(JSON.stringify(header))) + '.' + b64Url(enc.encode(JSON.stringify(payload)));
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  return unsigned + '.' + b64Url(signer.sign(privPem));
}

// ---------- the mocked Firestore (commit-exists:false semantics) -------------
function makeMockBackend({ jwksKeys, projectId, seedDocs = {} }) {
  const docs = new Map(Object.entries(seedDocs)); // path -> raw REST fields
  let commits200 = 0;
  let commits409 = 0;
  const store = { docs, commits200, commits409 };

  const docJson = (fields) => ({
    name: 'x',
    fields: Object.fromEntries(
      Object.entries(fields).map(([k, v]) => [k, typeof v === 'object' && v && 'stringValue' in v ? v : { stringValue: String(v) }])
    ),
  });

  const realFetch = globalThis.fetch;
  const mock = async (url, init) => {
    const u = String(url);
    if (u.startsWith('https://www.googleapis.com/service_accounts/v1/jwk/')) {
      return new Response(JSON.stringify({ keys: jwksKeys }), { status: 200 });
    }
    if (u === 'https://oauth2.googleapis.com/token') {
      return new Response(JSON.stringify({ access_token: 'fs-mock-token', expires_in: 3600, token_type: 'Bearer' }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com') && u.endsWith(':commit')) {
      const body = JSON.parse(init.body);
      const w = body.writes[0];
      const path = w.update.name.split('/documents/')[1];
      if (docs.has(path)) {
        store.commits409++;
        return new Response(JSON.stringify({ error: { code: 409, status: 'ALREADY_EXISTS' } }), { status: 409 });
      }
      docs.set(path, w.update.fields);
      store.commits200++;
      return new Response(JSON.stringify({ commitTime: new Date().toISOString() }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com') && (init && init.method || 'GET') === 'GET') {
      const path = u.split('/documents/')[1];
      if (!docs.has(path)) {
        return new Response(JSON.stringify({ error: { code: 404 } }), { status: 404 });
      }
      return new Response(JSON.stringify(docJson(docs.get(path))), { status: 200 });
    }
    throw new Error('unexpected fetch in test: ' + u);
  };
  return { mock, store, realFetch, projectId };
}

// ---------- the test ----------------------------------------------------------
test('M-65: two concurrent /api/key calls on a FRESH did converge on ONE key (real worker code)', async () => {
  const idKey = await genRsa();      // signs the client ID token; JWK served at the JWKS URL
  const saKey = await genRsa();      // the service account's own key (OAuth mint)
  const PROJECT = 'm65-test-project';
  const backend = makeMockBackend({
    jwksKeys: [idKey.pubJwk],
    projectId: PROJECT,
    // v1.23.33 (audit M-77): /api/key only mints for REAL devices — the
    // kid's device doc must exist.
    seedDocs: {
      'devices/dev_race_m65': {
        deviceName: { stringValue: 'kid phone' },
        appType: { stringValue: 'kid' },
      },
    },
  });

  const now = Math.floor(Date.now() / 1000);
  const idToken = await signJwt(idKey.pem, { alg: 'RS256', typ: 'JWT', kid: 'test-kid-m65' }, {
    iss: 'https://securetoken.google.com/' + PROJECT,
    aud: PROJECT,
    iat: now, exp: now + 3600,
    sub: 'uid-kid-m65', user_id: 'uid-kid-m65',
    email: 'kid@m65.test',
    role: 'kid', did: 'dev_race_m65',
  });

  const env = {
    SERVICE_ACCOUNT: JSON.stringify({
      project_id: PROJECT,
      client_email: 'sa@m65.iam.gserviceaccount.com',
      private_key: saKey.pem,
    }),
    OWNER_EMAIL: 'owner@m65.test',
    // ENFORCE_APP_CHECK unset -> observation mode; no App Check header sent.
  };
  const ctx = { waitUntil: (p) => p.catch(() => {}) };

  const worker = (await import(join(here, '..', 'src', 'worker.js'))).default;
  const realFetch = globalThis.fetch;
  globalThis.fetch = backend.mock;
  try {
    const mkReq = () => new Request(
      'https://worker.test/api/key?did=dev_race_m65',
      { headers: { Authorization: 'Bearer ' + idToken } }
    );
    const [r1, r2] = await Promise.all([
      worker.fetch(mkReq(), env, ctx),
      worker.fetch(mkReq(), env, ctx),
    ]);

    assert.equal(r1.status, 200, 'first response status');
    assert.equal(r2.status, 200, 'second response status');
    const a = await r1.json();
    const b = await r2.json();

    // THE RACE CONTRACT: both callers converge on the winner's key.
    assert.equal(a.keyId, b.keyId, 'both isolates hold the SAME keyId');
    assert.equal(a.key, b.key, 'both isolates hold the SAME key material');
    assert.match(a.keyId, /^dev_race_m65#[0-9a-f]{8}$/, 'keyId is did#hex8');
    assert.equal(Buffer.from(a.key, 'base64').length, 32, 'key is 32 bytes (AES-256)');

    // The race REALLY happened: one winning commit, one ALREADY_EXISTS loser.
    assert.equal(backend.store.commits200, 1, 'exactly one winning commit');
    assert.equal(backend.store.commits409, 1, 'exactly one 409 loser (precondition fired)');
    assert.ok(backend.store.docs.has('config/media_key_dev_race_m65'), 'doc path is config/media_key_<did> (two segments)');

    // A THIRD caller is served the persisted key without any new commit.
    const before = { w: backend.store.commits200, l: backend.store.commits409 };
    const r3 = await worker.fetch(mkReq(), env, ctx);
    const c = await r3.json();
    assert.equal(r3.status, 200, 'third response status');
    assert.equal(c.key, a.key, 'third caller served the SAME key');
    assert.equal(backend.store.commits200, before.w, 'no extra commit on the warm path');
  } finally {
    globalThis.fetch = realFetch;
  }
});
