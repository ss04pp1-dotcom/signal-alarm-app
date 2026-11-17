/**
 * v1.23.71 (audit skip-list closure): the push lane's createdAt fallback.
 *
 * The Worker's /api/send used to stamp the FCM data field ts with
 * Date.now() when the signal doc's createdAt was missing or unparseable —
 * fabricated freshness for a doc the app's catch-up lane (v1.23.47) would
 * have refused as EXPIRED. Since v1.23.71 the fallback is ts = 0, and the
 * receiving phone's expiry gate (sentTime - 0 > TTL, pinned on the Kotlin
 * side by SignalTtlAgreementTest) drops it — both lanes now agree.
 *
 * This suite drives the REAL worker handler against mocked Firestore +
 * FCM endpoints and pins the exact ts that reaches FCM for three doc
 * shapes: a healthy createdAt (verbatim millis), a missing createdAt
 * ('0'), and an unparseable one ('0').
 *
 * Run: node --test test/push-ts-lane.mjs   (from cloudflare-backend/)
 */
'use strict';
import { test } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));

// ---------- helpers (same pattern as media-key-race.mjs) ---------------------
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
  jwk.kid = 'test-kid-push-ts';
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

const GOOD_CREATED_AT_ISO = '2026-11-17T10:00:00Z';
const GOOD_CREATED_AT_MS = String(Date.parse(GOOD_CREATED_AT_ISO));

// The seeded Firestore: one target device, three signal docs.
const seedDocs = {
  'devices/dev_push_ts': {
    fcmToken: { stringValue: 'fcm-token-dev-push-ts' },
    appType: { stringValue: 'kid' },
  },
  // (A) healthy createdAt -> ts must be its verbatim millis.
  'signals/sigA_healthy_created': {
    targetDeviceId: { stringValue: 'dev_push_ts' },
    type: { stringValue: 'message' },
    title: { stringValue: 'A' },
    message: { stringValue: 'healthy' },
    status: { stringValue: 'sent' },
    createdAt: { timestampValue: GOOD_CREATED_AT_ISO },
  },
  // (B) NO createdAt at all -> ts must be '0' (never Date.now()).
  'signals/sigB_missing_created': {
    targetDeviceId: { stringValue: 'dev_push_ts' },
    type: { stringValue: 'message' },
    title: { stringValue: 'B' },
    message: { stringValue: 'missing' },
    status: { stringValue: 'sent' },
  },
  // (C) unparseable createdAt (a hostile/legacy field) -> ts must be '0'.
  'signals/sigC_garbage_created': {
    targetDeviceId: { stringValue: 'dev_push_ts' },
    type: { stringValue: 'message' },
    title: { stringValue: 'C' },
    message: { stringValue: 'garbage' },
    status: { stringValue: 'sent' },
    createdAt: { stringValue: 'not-a-timestamp' },
  },
};

function makeMockBackend({ jwksKeys, seed }) {
  const docs = new Map(Object.entries(structuredClone(seed)));
  const fcmBodies = [];
  const mock = async (url, init = {}) => {
    const u = String(url);
    if (u.startsWith('https://www.googleapis.com/service_accounts/v1/jwk/')) {
      return new Response(JSON.stringify({ keys: jwksKeys }), { status: 200 });
    }
    if (u === 'https://oauth2.googleapis.com/token') {
      return new Response(JSON.stringify({ access_token: 'fs-mock-token', expires_in: 3600, token_type: 'Bearer' }), { status: 200 });
    }
    if (u.includes('fcm.googleapis.com') && u.endsWith(':send')) {
      fcmBodies.push(JSON.parse(init.body));
      return new Response(JSON.stringify({ name: 'projects/p/messages/mock' }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com') && (init.method || 'GET') === 'GET') {
      const path = u.split('/documents/')[1].split('?')[0];
      if (!docs.has(path)) {
        return new Response(JSON.stringify({ error: { code: 404 } }), { status: 404 });
      }
      return new Response(JSON.stringify({ name: 'x', fields: docs.get(path) }), { status: 200 });
    }
    if (u.includes('firestore.googleapis.com') && (init.method || '') === 'PATCH') {
      return new Response(JSON.stringify({ fields: {} }), { status: 200 });
    }
    throw new Error('unexpected fetch in test: ' + u);
  };
  return { mock, fcmBodies };
}

// ---------- the test ----------------------------------------------------------
test('v1.23.71: push lane ts — healthy createdAt verbatim, missing/garbage -> 0 (never Date.now())', async () => {
  const idKey = await genRsa();      // signs the OWNER's ID token (JWKS-served)
  const saKey = await genRsa();      // the service account's OAuth key
  const PROJECT = 'push-ts-test-project';
  const backend = makeMockBackend({ jwksKeys: [idKey.pubJwk], seed: seedDocs });

  const now = Math.floor(Date.now() / 1000);
  const idToken = await signJwt(idKey.pem, { alg: 'RS256', typ: 'JWT', kid: 'test-kid-push-ts' }, {
    iss: 'https://securetoken.google.com/' + PROJECT,
    aud: PROJECT,
    iat: now, exp: now + 3600,
    sub: 'uid-owner-push-ts', user_id: 'uid-owner-push-ts',
    email: 'owner@push-ts.test',
    // no role claim -> not a kid session; the owner gate passes.
  });

  const env = {
    SERVICE_ACCOUNT: JSON.stringify({
      project_id: PROJECT,
      client_email: 'sa@push-ts.iam.gserviceaccount.com',
      private_key: saKey.pem,
    }),
    OWNER_EMAIL: 'owner@push-ts.test',
    // ENFORCE_APP_CHECK unset -> observation mode; no App Check header sent.
  };
  const ctx = { waitUntil: (p) => p.catch(() => {}) };

  const worker = (await import(join(here, '..', 'src', 'worker.js'))).default;
  const realFetch = globalThis.fetch;
  globalThis.fetch = backend.mock;
  try {
    const send = async (signalId) => {
      const res = await worker.fetch(
        new Request('https://worker.test/api/send', {
          method: 'POST',
          headers: { Authorization: 'Bearer ' + idToken, 'Content-Type': 'application/json' },
          body: JSON.stringify({ signalId }),
        }),
        env, ctx
      );
      return { status: res.status, body: await res.json() };
    };

    // (A) healthy createdAt rides through verbatim.
    const a = await send('sigA_healthy_created');
    assert.equal(a.status, 200, 'A: /api/send 200 — ' + JSON.stringify(a.body));
    assert.equal(backend.fcmBodies.length, 1, 'A: exactly one FCM call');
    assert.equal(backend.fcmBodies[0].message.data.ts, GOOD_CREATED_AT_MS,
      'A: ts is the doc createdAt millis, verbatim');

    // (B) missing createdAt -> ts = '0', NOT Date.now().
    const b = await send('sigB_missing_created');
    assert.equal(b.status, 200, 'B: /api/send 200 — ' + JSON.stringify(b.body));
    assert.equal(backend.fcmBodies[1].message.data.ts, '0',
      'B: missing createdAt pushes ts=0 (the app drops it as expired — both lanes agree)');
    assert.notEqual(backend.fcmBodies[1].message.data.ts, String(Date.now()),
      'B: never fabricated freshness');

    // (C) unparseable createdAt -> ts = '0'.
    const c = await send('sigC_garbage_created');
    assert.equal(c.status, 200, 'C: /api/send 200 — ' + JSON.stringify(c.body));
    assert.equal(backend.fcmBodies[2].message.data.ts, '0',
      'C: garbage createdAt pushes ts=0');

    // The push itself still happened for all three (the doc-status write is
    // the receiver's authority, not this lane) — three FCM calls total.
    assert.equal(backend.fcmBodies.length, 3, 'all three pushes reached FCM');
    for (const b2 of backend.fcmBodies) {
      assert.equal(b2.message.token, 'fcm-token-dev-push-ts', 'targeted the device token');
      assert.equal(b2.message.android.priority, 'HIGH', 'high priority preserved');
    }
  } finally {
    globalThis.fetch = realFetch;
  }
});
