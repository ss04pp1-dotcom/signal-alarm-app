// Mock-based test for the v1.23.11 SILENCE WATCHDOG cron job.
// Stubs global fetch with a tiny stateful Firestore REST + FCM v1 mock and
// runs `worker.scheduled` three times:
//   A) a kid device 5 h silent, never alerted  -> 1 owner FCM push + silentAlertAt stamp
//   B) same episode, already alerted           -> NOTHING (one alert per episode)
//   C) silent 30 h, alerted 25 h ago           -> re-nag push (daily while dead)
// Also proves a stale FULL-flavor (owner) device never alerts (it is the
// alert target, not a subject) and a doc with no lastSeen never matches.
import worker from '../src/worker.js';

const SA = {
  project_id: 'mock-project',
  client_email: 'mock@mock-project.iam.gserviceaccount.com',
  private_key: 'MOCK', // replaced below with a real throwaway WebCrypto key
};

const calls = [];
let state = { devices: [] }; // [{id, fields: {wrapped Firestore values}}]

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
  calls.push({ url: u, method: init.method || 'GET', body: init.body || null });
  if (u.startsWith('https://oauth2.googleapis.com/token')) {
    return mkJson({ access_token: 'mock-token', expires_in: 3600 });
  }
  if (u.includes('firestore.googleapis.com') && u.endsWith(':runQuery')) {
    const q = JSON.parse(init.body).structuredQuery;
    const collection = q.from[0].collectionId;
    const field = q.where.fieldFilter.field.fieldPath;
    const op = q.where.fieldFilter.fieldFilter ? null : q.where.fieldFilter.op;
    if (collection === 'signals' || collection === 'rt_sessions') {
      return mkJson([]); // no TTL work in this test
    }
    if (collection === 'devices' && field === 'lastSeen' && op === 'LESS_THAN') {
      const cutoff = Date.parse(q.where.fieldFilter.value.timestampValue);
      const rows = state.devices
        .filter((d) => d.fields.lastSeen)
        .filter((d) => Date.parse(d.fields.lastSeen.timestampValue) < cutoff)
        .map((d) => ({
          document: {
            name:
              'projects/mock-project/databases/(default)/documents/devices/' + d.id,
            fields: d.fields,
          },
        }));
      return mkJson(rows);
    }
    // v1.23.75 (BE-04): the watchdog's FUTURE-CLOCK probe — devices whose
    // device-written lastSeen sits AHEAD of the server clock beyond the
    // 1 h tolerance (broken phone clock, app <= v1.23.74).
    if (collection === 'devices' && field === 'lastSeen' && op === 'GREATER_THAN') {
      const cutoff = Date.parse(q.where.fieldFilter.value.timestampValue);
      const rows = state.devices
        .filter((d) => d.fields.lastSeen)
        .filter((d) => Date.parse(d.fields.lastSeen.timestampValue) > cutoff)
        .map((d) => ({
          document: {
            name:
              'projects/mock-project/databases/(default)/documents/devices/' + d.id,
            fields: d.fields,
          },
        }));
      return mkJson(rows);
    }
    if (collection === 'devices' && field === 'appType' && op === 'EQUAL') {
      const want = q.where.fieldFilter.value.stringValue;
      const rows = state.devices
        .filter((d) => d.fields.appType && d.fields.appType.stringValue === want)
        .map((d) => ({
          document: {
            name:
              'projects/mock-project/databases/(default)/documents/devices/' + d.id,
            fields: d.fields,
          },
        }));
      return mkJson(rows);
    }
    return mkJson({ error: { message: 'unexpected query: ' + field } }, 500);
  }
  if (u.includes('fcm.googleapis.com') && u.endsWith(':send')) {
    return mkJson({ name: 'projects/mock-project/messages/0' });
  }
  if (u.includes('firestore.googleapis.com') && (init.method || '') === 'PATCH') {
    return mkJson({ fields: JSON.parse(init.body).fields });
  }
  return mkJson({ error: { message: 'unexpected fetch: ' + u } }, 500);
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

const H = 3600_000;
const mkEnv = () => ({ SERVICE_ACCOUNT: JSON.stringify(SA) });
const waitUntil = (p) => {
  p.catch((e) => {
    console.error('waitUntil error: ' + (e && e.message));
    process.exit(1);
  });
};
const settle = () => new Promise((r) => setTimeout(r, 100));
const fcmSends = () => calls.filter((c) => c.url.includes('fcm.googleapis.com'));
const patches = () => calls.filter((c) => c.method === 'PATCH' && c.url.includes('/devices/'));

const kidDoc = (id, lastSeenAgoH, silentAlertAtAgoH, extra = {}) => {
  const f = {
    appType: { stringValue: 'kid' },
    lastSeen: { timestampValue: new Date(Date.now() - lastSeenAgoH * H).toISOString() },
    deviceName: { stringValue: 'Huawei CLK-LX2' },
    ownerLabel: { stringValue: 'Kid phone' },
  };
  if (silentAlertAtAgoH != null) {
    f.silentAlertAt = {
      timestampValue: new Date(Date.now() - silentAlertAtAgoH * H).toISOString(),
    };
  }
  return { id, fields: { ...f, ...extra } };
};
// v1.23.75 (BE-04): a kid doc whose lastSeen was written by a DEVICE clock
// set AHEAD (negative ago = in the future).
const futureKidDoc = (id, lastSeenAheadH, silentAlertAtAgoH, extra = {}) =>
  kidDoc(id, -lastSeenAheadH, silentAlertAtAgoH, extra);
const ownerDoc = (id, token, lastSeenAgoH = 0) => ({
  id,
  fields: {
    appType: { stringValue: 'full' },
    fcmToken: { stringValue: token },
    lastSeen: { timestampValue: new Date(Date.now() - lastSeenAgoH * H).toISOString() },
  },
});

let failures = 0;
const expect = (name, ok) => {
  console.error('  [' + (ok ? 'PASS' : 'FAIL') + '] ' + name);
  if (!ok) failures++;
};

// --- A) 5 h silent, never alerted ------------------------------------------
console.error('A) kid 5 h silent, never alerted');
calls.length = 0;
state = {
  devices: [
    kidDoc('kid-1', 5, null),
    ownerDoc('owner-1', 'tok-owner'),
    // A stale FULL device must never become an alert subject (it IS the
    // target class), and a doc without lastSeen must never match at all.
    ownerDoc('owner-stale', 'tok-stale', 9),
    { id: 'no-lastseen', fields: { appType: { stringValue: 'kid' } } },
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
let sends = fcmSends();
let pts = patches();
// BOTH full-flavor devices are alert TARGETS (owner-1 + the stale one) —
// staleness only disqualifies a device as a SUBJECT, never as a target.
expect('one FCM push per owner phone', sends.length === 2);
const toOwner1 = sends.filter((s) => JSON.parse(s.body).message.token === 'tok-owner');
expect('one of the pushes goes to the owner token', toOwner1.length === 1);
if (toOwner1.length === 1) {
  const msg = JSON.parse(toOwner1[0].body).message;
  expect('payload type message', msg.data.type === 'message');
  expect('payload title', msg.data.title === 'Kid phone silent');
  expect('payload names the phone and hours', msg.data.message.includes('Kid phone') && msg.data.message.includes('5 h'));
  expect('signalId is watchdog-unique', msg.data.signalId.startsWith('wd-kid-1-'));
}
expect('silentAlertAt stamped on the kid doc', pts.length === 1 && pts[0].url.includes('devices/kid-1') && JSON.parse(pts[0].body).fields.silentAlertAt != null);

// --- B) same episode, already alerted --------------------------------------
console.error('B) same episode, already alerted 1 h ago');
calls.length = 0;
state = {
  devices: [
    kidDoc('kid-1', 5, 1), // alerted 1 h ago, silence started 5 h ago
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
expect('no second push within the episode', fcmSends().length === 0);
expect('no re-stamp', patches().length === 0);

// --- C) still silent, last alert > 24 h ago -> daily re-nag -----------------
console.error('C) still silent 30 h, alerted 25 h ago');
calls.length = 0;
state = {
  devices: [
    kidDoc('kid-1', 30, 25),
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
sends = fcmSends();
pts = patches();
expect('re-nag push fires', sends.length === 1);
if (sends.length === 1) {
  const msg = JSON.parse(sends[0].body).message;
  expect('re-nag reports the full silence', msg.data.message.includes('30 h'));
}
expect('re-stamped', pts.length === 1 && pts[0].url.includes('devices/kid-1'));

// --- D) fresh kid -> the watchdog never even queries owners -----------------
console.error('D) fresh kid (heartbeat 10 min ago)');
calls.length = 0;
state = {
  devices: [
    kidDoc('kid-1', 10 / 60, null),
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
expect('no push for a fresh phone', fcmSends().length === 0);

// --- E) v1.23.75 (BE-04): future-clock kid -----------------------------------
// A kid whose lastSeen is stamped 2 h AHEAD (device clock wrong, app
// <= v1.23.74): never matches the stale query, but the future-clock
// probe must catch it and push the honest clock alert + stamp.
console.error('E) kid clock 2 h ahead, never alerted');
calls.length = 0;
state = {
  devices: [
    futureKidDoc('kid-fut', 2, null),
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
sends = fcmSends();
pts = patches();
expect('one clock alert per owner phone', sends.length === 1);
if (sends.length === 1) {
  const msg = JSON.parse(sends[0].body).message;
  expect('clock alert title', msg.data.title === 'Kid phone clock wrong');
  expect('clock alert says AHEAD + the gap',
    msg.data.message.includes('AHEAD') && msg.data.message.includes('2 h'));
  expect('clock alert names the phone', msg.data.message.includes('Kid phone'));
  expect('clock alert signalId is watchdog-unique', msg.data.signalId.startsWith('wd-kid-fut-'));
}
expect('silentAlertAt stamped on the future kid doc',
  pts.length === 1 && pts[0].url.includes('devices/kid-fut') &&
    JSON.parse(pts[0].body).fields.silentAlertAt != null);

// --- F) same future kid, alerted 1 h ago -> daily budget suppresses -----------
console.error('F) same future kid, clock-alerted 1 h ago');
calls.length = 0;
state = {
  devices: [
    futureKidDoc('kid-fut', 2, 1), // clock alert sent 1 h ago
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
expect('no second clock alert within the daily budget', fcmSends().length === 0);
expect('no re-stamp', patches().length === 0);

// --- G) a small skew (20 min ahead) is NOT clock-broken -----------------------
// Normal NTP-level skew must stay under the 1 h tolerance — no alert.
console.error('G) kid clock 20 min ahead (normal skew)');
calls.length = 0;
state = {
  devices: [
    futureKidDoc('kid-skew', 20 / 60, null),
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
expect('no alert for a 20-min skew', fcmSends().length === 0);

// --- H) future kid AND stale kid together -> BOTH honest alerts --------------
console.error('H) one clock-broken kid + one 5 h-silent kid');
calls.length = 0;
state = {
  devices: [
    futureKidDoc('kid-fut', 3, null),
    kidDoc('kid-silent', 5, null),
    ownerDoc('owner-1', 'tok-owner'),
  ],
};
await worker.scheduled({ cron: '*/30 * * * *' }, mkEnv(), { waitUntil });
await settle();
sends = fcmSends();
pts = patches();
expect('one silent alert + one clock alert to the owner', sends.length === 2);
const titles = sends.map((s) => JSON.parse(s.body).message.data.title).sort();
expect('both honest titles present',
  JSON.stringify(titles) === JSON.stringify(['Kid phone clock wrong', 'Kid phone silent']));
expect('both docs stamped', pts.length === 2 &&
  pts.some((p) => p.url.includes('devices/kid-fut')) &&
  pts.some((p) => p.url.includes('devices/kid-silent')));

globalThis.fetch = realFetch;
if (failures) {
  console.error('FAIL: ' + failures + ' watchdog assertion(s) failed');
  process.exit(1);
}
console.error('WATCHDOG CRON TEST PASS');
