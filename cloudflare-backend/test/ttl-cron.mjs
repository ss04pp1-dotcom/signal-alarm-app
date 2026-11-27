// Mock-based sanity test for the v1.19.2 Worker `scheduled` TTL handler.
// Stubs global fetch with fake Firestore REST responses and runs one cron
// pass; catches undefined-symbol/runtime errors that `node --check` cannot.
// v1.23.11: the cron pass now ALSO probes the silence watchdog (a third
// query: devices.lastSeen). In THIS mock no device is stale, so the
// watchdog stops right after its probe — the TTL expectations below gain
// exactly that one query and nothing else.
// v1.23.75 (BE-04): the watchdog gained its FUTURE-CLOCK probe (devices
// with lastSeen GREATER_THAN now + 1 h — device-clock-written stamps).
// The mock answers [] for it (no future-stamped docs here), so the
// expectation gains exactly that one query: 5 total.
import worker from '../src/worker.js';
import { makeFakeD1 } from './helpers/d1.mjs';

const SA = {
  project_id: 'mock-project',
  client_email: 'mock@mock-project.iam.gserviceaccount.com',
  private_key: 'MOCK', // replaced below with a real throwaway WebCrypto key
};

const calls = [];
const mkJson = (obj, status = 200) =>
  Promise.resolve(
    new Response(JSON.stringify(obj), {
      status,
      headers: { 'Content-Type': 'application/json' },
    })
  );

const realFetch = globalThis.fetch;
globalThis.fetch = async (url, init = {}) => {
  const u = String(url);
  calls.push({ url: u, method: init.method || 'GET' });
  if (u.startsWith('https://oauth2.googleapis.com/token')) {
    return mkJson({ access_token: 'mock-token', expires_in: 3600 });
  }
  if (u.includes('firestore.googleapis.com') && u.endsWith(':runQuery')) {
    const q = JSON.parse(init.body).structuredQuery;
    const collection = q.from[0].collectionId;
    const field = q.where.fieldFilter.field.fieldPath;
    const cutoff = q.where.fieldFilter.value.timestampValue;
    console.error(`  query ${collection} on ${field} < ${cutoff}`);
    // Collection-aware: one expired doc per collection, ONLY on the primary
    // (createdAt) field — the fallback fields must never be reached here.
    if (field === 'createdAt') {
      return mkJson([
        {
          document: {
            name: `projects/mock-project/databases/(default)/documents/${collection}/${collection}-1`,
            fields: {},
          },
        },
      ]);
    }
    // v1.23.61 (DA-6): the devices/lastSeen queries — TWO different
    // cutoffs run per cron pass: the v1.23.11 watchdog's 4 h probe
    // (answers []) and the NEW 30-day zombie sweep. Distinguish by
    // cutoff age; only the zombie sweep gets rows, and they exercise
    // every filter branch: kid+no-token (deleted), kid+token (kept),
    // full-flavor (kept — owner docs are never swept).
    if (field === 'lastSeen' && Date.parse(cutoff) < Date.now() - 5 * 86400000) {
      const mk = (id, appType, fcmToken) => ({
        document: {
          name: `projects/mock-project/databases/(default)/documents/devices/${id}`,
          fields: {
            appType: { stringValue: appType },
            fcmToken: { stringValue: fcmToken },
          },
        },
      });
      return mkJson([
        mk('zombie_kid', 'kid', ''),
        mk('tokened_kid', 'kid', 'still-registered'),
        mk('owner_full', 'full', ''),
      ]);
    }
    return mkJson([]);
  }
  if (u.includes('firestore.googleapis.com') && (init.method || 'GET') === 'DELETE') {
    console.error('  DELETE ' + u.split('/documents/')[1]);
    return new Response(null, { status: 200 });
  }
  return mkJson({ error: { message: 'unexpected fetch: ' + u + ' ' + (init.method || 'GET') } }, 500);
};

// getAccessToken signs a JWT with crypto.subtle — give it a REAL throwaway
// PKCS#8 RSA key so the signing path is exercised end-to-end.
const kp = await crypto.subtle.generateKey(
  {
    name: 'RSASSA-PKCS1-v1_5',
    hash: 'SHA-256',
    modulusLength: 2048,
    publicExponent: new Uint8Array([1, 0, 1]),
  },
  true,
  ['sign', 'verify']
);
const pkcs8 = await crypto.subtle.exportKey('pkcs8', kp.privateKey);
let b64 = '';
const bytes = new Uint8Array(pkcs8);
for (let i = 0; i < bytes.length; i += 1024) {
  b64 += String.fromCharCode(...bytes.subarray(i, i + 1024));
}
const BEGIN = '-----BEGIN PRIVATE KEY-----';
const END = '-----END PRIVATE KEY-----';
SA.private_key = BEGIN + '\n' + btoa(b64).replace(/(.{64})/g, '$1\n') + '\n' + END + '\n';

let waitUntilError = null;
// Round 2 fixes (backend#3/backend#4): the D1 half of the SAME cron pass.
// (a) inbox rows mirrored from createdAt-less (hostile/legacy) Firestore
//     docs carry createdAt=0 — the old sweep's `createdAt > 0` guard let
//     them outlive their 26 h retention forever; they must prune now.
// (b) the zombie sweep deletes the Firestore device doc — it must drop
//     the D1 devices MIRROR row too (/api/signal/put reads it FIRST, so
//     the swept zombie's dead fcmToken kept being served forever).
const { d1, tables } = makeFakeD1();
const nowMs = Date.now();
tables.signals.set('d1_old', {
  signalId: 'd1_old', targetDeviceId: 'dev_kid1', type: 'message',
  title: '', message: '', senderName: null, status: 'sent',
  createdAt: nowMs - 30 * 3600 * 1000, updatedAt: nowMs - 30 * 3600 * 1000,
  expiresAt: null,
});
tables.signals.set('d1_zero', {
  signalId: 'd1_zero', targetDeviceId: 'dev_kid1', type: 'message',
  title: '', message: '', senderName: null, status: 'sent',
  createdAt: 0, updatedAt: 0, expiresAt: null,
});
tables.signals.set('d1_fresh', {
  signalId: 'd1_fresh', targetDeviceId: 'dev_kid1', type: 'message',
  title: '', message: '', senderName: null, status: 'sent',
  createdAt: nowMs, updatedAt: nowMs, expiresAt: null,
});
tables.devices.set('zombie_kid', {
  deviceId: 'zombie_kid', fcmToken: '', appType: 'kid',
  deviceName: 'Z', ownerUid: null, updatedAt: 0,
});
tables.devices.set('tokened_kid', {
  deviceId: 'tokened_kid', fcmToken: 'still-registered', appType: 'kid',
  deviceName: 'T', ownerUid: null, updatedAt: 0,
});
await worker.scheduled(
  { cron: '*/30 * * * *' },
  { SERVICE_ACCOUNT: JSON.stringify(SA), SIGNAL_DB: d1 },
  {
    waitUntil: (p) => {
      p.catch((e) => {
        waitUntilError = e;
      });
    },
  }
);

// Let the async sweep settle.
await new Promise((r) => setTimeout(r, 100));
globalThis.fetch = realFetch;

const deletes = calls.filter((c) => c.method === 'DELETE');
const queries = calls.filter((c) => c.url.endsWith(':runQuery'));
const tokens = calls.filter((c) => c.url.includes('oauth2.googleapis.com'));

const report = {
  oauthTokenCalls: tokens.length,
  queries: queries.length,
  deletes: deletes.map((d) => d.url.split('/documents/')[1]),
};

const ok =
  !waitUntilError &&
  tokens.length === 1 &&
  queries.length === 5 &&
  deletes.length === 3 &&
  deletes.some((d) => d.url.includes('/signals/signals-1')) &&
  deletes.some((d) => d.url.includes('/rt_sessions/rt_sessions-1')) &&
  deletes.some((d) => d.url.includes('/devices/zombie_kid')) &&
  !deletes.some((d) => d.url.includes('/devices/tokened_kid')) &&
  !deletes.some((d) => d.url.includes('/devices/owner_full')) &&
  // Round 2 (backend#3): the aged row AND the createdAt=0 row prune; the
  // fresh row survives.
  !tables.signals.has('d1_old') &&
  !tables.signals.has('d1_zero') &&
  tables.signals.has('d1_fresh') &&
  // Round 2 (backend#4): the zombie's D1 mirror row drops with its doc;
  // the still-registered device keeps its mirror row.
  !tables.devices.has('zombie_kid') &&
  tables.devices.has('tokened_kid');

console.error('report: ' + JSON.stringify(report));
console.error(
  'd1 after pass: signals=' + [...tables.signals.keys()].join(',') +
    ' devices=' + [...tables.devices.keys()].join(',')
);
if (waitUntilError) console.error('waitUntil error: ' + (waitUntilError && waitUntilError.message));

if (!ok) {
  console.error(
    'FAIL: expected 1 token call, 5 queries (signals + rt_sessions on ' +
      'createdAt + the v1.23.11 watchdog devices/lastSeen stale probe + ' +
      'the v1.23.75 BE-04 watchdog devices/lastSeen FUTURE-clock probe + ' +
      'the v1.23.61 DA-6 zombie devices/lastSeen sweep), 3 deletes ' +
      '(signals/signals-1 + rt_sessions/rt_sessions-1 + the 30-day ' +
      'kid zombie — but NOT the tokened kid and NOT the full-flavor owner doc)' +
      ', and the D1 half: d1_old + d1_zero pruned (d1_fresh stays), the ' +
      'zombie_kid mirror row dropped (tokened_kid stays)'
  );
  process.exit(1);
}
console.error('SCHEDULED TTL HANDLER TEST PASS');
