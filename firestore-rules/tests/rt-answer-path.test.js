/**
 * REALTIME ANSWER-PATH PROOF (v1.23.24 investigation) — reproduce the EXACT
 * Firestore sequence a realtime session performs, against the CURRENT rules,
 * to prove or clear the "kid never applied the owner's answer" failure:
 *
 *   1. owner  create  rt_sessions/{sid} {kind,status:pending,targetDid,createdAt}
 *   2. kid    get     the doc (wake-time staleness read)                 -> allow
 *   3. kid    update  offerSdp + kidDiag("turn: available...")           -> allow
 *   4. kid    update  kidCandidates arrayUnion(...) [the flush loop]     -> allow
 *   5. kid    update  kidIce                                            -> allow
 *   6. owner  update  ownerIce                                          -> allow
 *   7. owner  update  answerSdp  (publishAnswer — THE SUSPECT)          -> allow
 *   8. owner  update  ownerCandidates arrayUnion(...)                    -> allow
 *   9. kid    get     the doc WITH answerSdp present                     -> allow
 *  10. kid    onSnapshot live listener over the whole sequence           -> allow
 *  11. kid    update  kidCandidates arrayUnion AFTER answerSdp exists    -> allow
 *      (the flush loop keeps writing while the answer sits on the doc —
 *       the frozen-field diff must not trip on the PRESENT answerSdp)
 *  12. kid    update  status:"failed" (answer watchdog)                  -> allow
 *  13. owner  update  status:"failed" (owner connect deadline)           -> allow
 *  14. kid    endSession status:"stop" + stopReason                      -> allow
 *  15. owner  delete  the doc (session cleanup)                          -> allow
 */
const fs = require('fs');
const {
  initializeTestEnvironment,
  assertSucceeds,
  assertFails,
} = require('@firebase/rules-unit-testing');

const PROJECT_ID = 'rules-test';
const OWNER_EMAIL = 'rules-test-owner@example.com';
const KID_DID = 'dev_kid1';

let testEnv;

beforeAll(async () => {
  const rules = fs.readFileSync(__dirname + '/rules.test.rules', 'utf8');
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: { rules },
  });
});

beforeEach(async () => {
  await testEnv.clearFirestore();
});

afterAll(async () => {
  await testEnv.cleanup();
});

function ownerDb() {
  return testEnv.authenticatedContext('uid-owner', { email: OWNER_EMAIL }).firestore();
}
function kidDb() {
  return testEnv
    .authenticatedContext('uid-kid', { role: 'kid', did: KID_DID })
    .firestore();
}
function foreignKidDb() {
  return testEnv
    .authenticatedContext('uid-kid2', { role: 'kid', did: 'dev_OTHER' })
    .firestore();
}

describe('realtime session signaling sequence (the live answer path)', () => {
  test('full owner-answer sequence is allowed and readable by the kid', async () => {
    const sid = 'rt-test-session-1';
    const owner = ownerDb();
    const kid = kidDb();

    // 1. owner creates the session doc (rtSetupOk -> createSession)
    await assertSucceeds(
      owner.collection('rt_sessions').doc(sid).set({
        kind: 'camera',
        status: 'pending',
        targetDid: KID_DID,
        createdAt: new Date(),
      })
    );

    // 2. kid wake-time staleness read
    await assertSucceeds(kid.collection('rt_sessions').doc(sid).get());

    // 3. kid publishes offer + first diag line
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({
        offerSdp: 'v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n',
        kidDiag: 'turn: available (relay possible)',
      })
    );

    // 4. kid candidate flush (batched arrayUnion — the A2 loop shape;
    //    the arrayUnion transform is rules-agnostic: the rule sees the same
    //    kidCandidates field either way, so a plain array write is the
    //    equivalent for rules purposes)
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({
        kidCandidates: ['0|0|candidate:1 1 UDP 1 192.168.0.20 50000 typ host'],
      })
    );

    // 5. kid shares its TURN creds (kidIce)
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({
        kidIce: JSON.stringify({ iceServers: [{ urls: 'turn:turn.cloudflare.com:3478' }] }),
      })
    );

    // 6. owner shares its TURN creds (ownerIce)
    await assertSucceeds(
      owner.collection('rt_sessions').doc(sid).update({
        ownerIce: JSON.stringify({ iceServers: [{ urls: 'turn:turn.cloudflare.com:3478' }] }),
      })
    );

    // 7. THE SUSPECT: owner publishes the answer
    await assertSucceeds(
      owner.collection('rt_sessions').doc(sid).update({
        answerSdp: 'v=0\r\no=- 456 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n',
      })
    );

    // 8. owner candidate flush
    await assertSucceeds(
      owner.collection('rt_sessions').doc(sid).update({
        ownerCandidates: ['0|0|candidate:1 1 UDP 1 192.168.0.10 50001 typ host'],
      })
    );

    // 9. kid reads the doc WITH the answer present
    const snap = await assertSucceeds(kid.collection('rt_sessions').doc(sid).get());
    expect(snap.get('answerSdp')).toBeTruthy();
    expect(snap.get('kidDiag')).toBe('turn: available (relay possible)');

    // 10. kid live listener (the session observer) — attach + receives updates
    let listenerSawAnswer = false;
    const done = new Promise((resolve) => {
      const unsub = kid.collection('rt_sessions').doc(sid)
        .onSnapshot((s) => {
          if (s.get('answerSdp')) listenerSawAnswer = true;
          if (s.get('ownerCandidates') && s.get('answerSdp')) {
            unsub();
            resolve();
          }
        }, () => {
          // listener error would be the smoking gun
          unsub();
          resolve();
        });
    });
    await owner.collection('rt_sessions').doc(sid).update({
      ownerIce: JSON.stringify({ iceServers: [{ urls: 'turn:turn.cloudflare.com:3478' }] }),
    });
    await Promise.race([done, new Promise((r) => setTimeout(r, 5000))]);
    expect(listenerSawAnswer).toBe(true);

    // 11. kid keeps flushing candidates WHILE the answer sits on the doc
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({
        kidCandidates: [
          '0|0|candidate:1 1 UDP 1 192.168.0.20 50000 typ host',
          '0|0|candidate:2 1 UDP 2 104.28.7.7 50002 typ relay',
        ],
      })
    );

    // 12. kid answer watchdog writes failed
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({ status: 'failed' })
    );

    // 13. owner-side failed write (connect deadline) also allowed
    await assertSucceeds(
      owner.collection('rt_sessions').doc(sid).update({ status: 'failed' })
    );

    // 14. kid endSession stop + stopReason
    await assertSucceeds(
      kid.collection('rt_sessions').doc(sid).update({
        status: 'stop',
        stopReason: 'no answer from owner (current engine)',
      })
    );

    // 15. owner deletes the doc (session cleanup)
    await assertSucceeds(owner.collection('rt_sessions').doc(sid).delete());
  });

  test('foreign kid stays locked out of this session doc', async () => {
    const sid = 'rt-test-session-2';
    const owner = ownerDb();
    await owner.collection('rt_sessions').doc(sid).set({
      kind: 'check',
      status: 'pending',
      targetDid: KID_DID,
      createdAt: new Date(),
    });
    const foreign = foreignKidDb();
    await assertFails(foreign.collection('rt_sessions').doc(sid).get());
    await assertFails(
      foreign.collection('rt_sessions').doc(sid).update({ kidDiag: 'x' })
    );
    // the REAL kid still works
    await assertSucceeds(kidDb().collection('rt_sessions').doc(sid).get());
  });

  // v1.23.52 (realtime audit RT-3, kid-aware-9): every kid-writable
  // signaling field is bounded. A compromised kid session used to be able
  // to grow its own session doc toward the 1 MiB cap per update
  // (monitoring-evasion storage bomb). Honest shapes must keep passing
  // (the app's own caps sit below every bound).
  describe('kid signaling-field bounds (RT-3, kid-aware-9)', () => {
    async function freshSession(sid) {
      const owner = ownerDb();
      await owner.collection('rt_sessions').doc(sid).set({
        kind: 'check',
        status: 'pending',
        targetDid: KID_DID,
        createdAt: new Date(),
      });
      return kidDb();
    }

    test('oversized kidDiag is denied, the honest 1800-char cap passes', async () => {
      const kid = await freshSession('rt-rt3-diag');
      await assertFails(
        kid.collection('rt_sessions').doc('rt-rt3-diag').update({
          kidDiag: 'x'.repeat(2001),
        })
      );
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-diag').update({
          kidDiag: 'x'.repeat(1800),
        })
      );
    });

    test('oversized stopReason is denied, the honest 500-char cap passes', async () => {
      const kid = await freshSession('rt-rt3-stop');
      await assertFails(
        kid.collection('rt_sessions').doc('rt-rt3-stop').update({
          status: 'stop',
          stopReason: 'y'.repeat(601),
        })
      );
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-stop').update({
          status: 'stop',
          stopReason: 'y'.repeat(500),
        })
      );
    });

    test('oversized offerSdp is denied, a realistic full offer passes', async () => {
      const kid = await freshSession('rt-rt3-sdp');
      await assertFails(
        kid.collection('rt_sessions').doc('rt-rt3-sdp').update({
          offerSdp: 'v=0\r\n' + 'z'.repeat(24001),
        })
      );
      // a realistic multi-codec offer with ICE candidates (~12 KB)
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-sdp').update({
          offerSdp: 'v=0\r\n' + 'a=we-want-bigger-offers\r\n'.repeat(700),
        })
      );
    });

    test('oversized kidIce is denied, credential JSON passes', async () => {
      const kid = await freshSession('rt-rt3-ice');
      await assertFails(
        kid.collection('rt_sessions').doc('rt-rt3-ice').update({
          kidIce: 'w'.repeat(4001),
        })
      );
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-ice').update({
          kidIce: JSON.stringify({
            iceServers: [{ urls: 'turn:turn.cloudflare.com:3478' }],
          }),
        })
      );
    });

    test('an oversized kidCandidates ARRAY is denied, a real trickle passes', async () => {
      const kid = await freshSession('rt-rt3-cand');
      await assertFails(
        kid.collection('rt_sessions').doc('rt-rt3-cand').update({
          kidCandidates: new Array(129).fill('candidate:1 1 UDP 1 192.168.0.20 50000 typ host'),
        })
      );
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-cand').update({
          kidCandidates: new Array(50).fill('candidate:1 1 UDP 1 192.168.0.20 50000 typ host'),
        })
      );
    });

    test('a plain status heartbeat on a doc with no signaling fields still passes', async () => {
      const kid = await freshSession('rt-rt3-heart');
      await assertSucceeds(
        kid.collection('rt_sessions').doc('rt-rt3-heart').update({
          status: 'delivered',
        })
      );
    });
  });
});
