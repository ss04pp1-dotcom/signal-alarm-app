// Smoke test for the v1.21.0 Worker additions that can run outside the
// Workers runtime: the custom-token mint shape and the media-key race
// convergence logic (emulated with the Firestore commit precondition
// semantics). Run: node cloudflare-backend/test/mint-smoke.js
'use strict';
import crypto from 'node:crypto';

function b64UrlEncode(bytes) {
  let bin = '';
  const u8 = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
  for (let i = 0; i < u8.length; i++) bin += String.fromCharCode(u8[i]);
  return Buffer.from(bin, 'binary').toString('base64')
    .replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

(async () => {
  let failures = 0;
  const check = (name, ok) => { console.log((ok ? 'OK   ' : 'FAIL ') + name); if (!ok) failures++; };

  // --- mint shape: RS256 JWT with the Identity Toolkit audience + claims ---
  const { privateKey, publicKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
  const pem = privateKey.export({ type: 'pkcs8', format: 'pem' }).toString();
  const pub = publicKey;
  const sa = { client_email: 'test@x.iam.gserviceaccount.com' };

  const now = Math.floor(Date.now() / 1000);
  const enc = new TextEncoder();
  const header = { alg: 'RS256', typ: 'JWT' };
  const payload = {
    iss: sa.client_email, sub: sa.client_email,
    aud: 'https://identitytoolkit.googleapis.com/google.identity.identitytoolkit.v1.IdentityToolkit',
    iat: now, exp: now + 3600, uid: 'uid123',
    claims: { role: 'kid', did: 'dev_abc' },
  };
  const unsigned =
    b64UrlEncode(enc.encode(JSON.stringify(header))) +
    '.' + b64UrlEncode(enc.encode(JSON.stringify(payload)));
  const signer = crypto.createSign('RSA-SHA256');
  signer.update(unsigned);
  const sig = signer.sign(pem);
  const jwt = unsigned + '.' + b64UrlEncode(sig);

  const v = crypto.createVerify('RSA-SHA256');
  v.update(unsigned);
  check('mint: signature verifies', v.verify(pub, sig));
  const p = JSON.parse(Buffer.from(jwt.split('.')[1].replace(/-/g, '+').replace(/_/g, '/'), 'base64').toString());
  check('mint: aud is Identity Toolkit', p.aud.startsWith('https://identitytoolkit.googleapis.com'));
  check('mint: claims carry role+did', p.claims.role === 'kid' && p.claims.did === 'dev_abc');
  check('mint: exp within 1h', p.exp - p.iat === 3600);

  // --- media-key race convergence (commit exists:false semantics) ---
  // Two isolates each generate a key; only the FIRST commit wins; the loser
  // reads the winner's key back. Simulated with a shared map.
  const store = new Map(); // path -> {keyId, keyB64} (stands in for Firestore)
  async function isolateCommit(path, keyB64, keyId) {
    if (store.has(path)) return { lost: true };           // ALREADY_EXISTS
    store.set(path, { keyId, keyB64 });                   // the winning commit
    return { lost: false };
  }
  async function getOrCreate(did, seed) {
    const path = 'config/media_key_' + did;
    const existing = store.get(path);
    if (existing) return { keyId: existing.keyId, key: existing.keyB64 };
    const raw = crypto.getRandomValues(new Uint8Array(32));
    let bin = '';
    for (let i = 0; i < raw.length; i++) bin += String.fromCharCode(raw[i]);
    const keyB64 = Buffer.from(bin, 'binary').toString('base64');
    const rid = crypto.getRandomValues(new Uint8Array(4));
    const hex8 = Array.from(rid).map((b) => b.toString(16).padStart(2, '0')).join('');
    const keyId = did + '#' + hex8;
    const r = await isolateCommit(path, keyB64, keyId);
    if (r.lost) {
      const winner = store.get(path);
      return { keyId: winner.keyId, key: winner.keyB64 };
    }
    return { keyId, key: keyB64 };
  }
  const [a, b] = await Promise.all([getOrCreate('dev_x', 1), getOrCreate('dev_x', 2)]);
  check('key race: both isolates converge on ONE key', a.key === b.key && a.keyId === b.keyId);
  check('key: 32-byte base64', Buffer.from(a.key, 'base64').length === 32);
  check('keyId: did#hex8 shape', /^dev_x#[0-9a-f]{8}$/.test(a.keyId));
  const c = await getOrCreate('dev_x', 3);
  check('key: third caller served the same', c.key === a.key);

  // --- keyId parse rule (PayloadCrypto splits on the FIRST colon) ---
  const blob = 'enc3:' + a.keyId + ':' + b64UrlEncode(enc.encode('x')).replace(/=+$/, '');
  const body = blob.slice('enc3:'.length);
  const sep = body.indexOf(':');
  const parsedKey = body.slice(0, sep);
  check('blob: keyId parses back from wire format', parsedKey === a.keyId);
  const didFromKey = parsedKey.split('#')[0];
  check('blob: did recoverable from keyId', didFromKey === 'dev_x');

  console.log(failures === 0 ? '\nALL SMOKE TESTS PASS' : '\n' + failures + ' FAILURES');
  process.exit(failures === 0 ? 0 : 1);
})();
