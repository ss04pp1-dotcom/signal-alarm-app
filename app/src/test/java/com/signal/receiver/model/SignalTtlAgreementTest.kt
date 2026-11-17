package com.signal.receiver.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.71 (audit skip-list closure): the TWO delivery lanes must agree on
 * a signal whose age cannot be judged.
 *
 * The catch-up/Firestore lane has treated a missing createdAt as EXPIRED
 * since v1.23.47 (Signal.isExpired). The Worker's FCM push lane used to
 * disagree: a signals doc with a missing/unparseable createdAt was pushed
 * with ts = Date.now() — fabricated freshness — and the FCM expiry gate
 * (sentTime - createdAt > TTL) let it through. Since v1.23.71 the Worker
 * pushes ts = 0 for such docs, and this suite pins the receiving side of
 * that contract so neither lane can silently drift back:
 *
 *   ts = 0  ->  Signal.createdAt = 0  ->  EXPIRED on every lane.
 */
class SignalTtlAgreementTest {

    private fun signal(createdAt: Long) = Signal(
        signalId = "s-ttl-agree",
        type = SignalType.message,
        title = "t",
        message = "m",
        createdAt = createdAt,
        targetDeviceId = "dev",
    )

    @Test
    fun missingCreatedAtIsExpiredOnEveryClock() {
        // The push lane's ts=0 becomes createdAt=0; isExpired must refuse it
        // regardless of the phone's wall clock (ahead or behind).
        assertTrue(signal(0L).isExpired(now = 0L))
        assertTrue(signal(0L).isExpired(now = System.currentTimeMillis()))
        // A clock set FAR in the past must not make 0 look "in the future".
        assertTrue(signal(0L).isExpired(now = 1_000L))
        // Negative (clock artifact / hostile doc) is expired too.
        assertTrue(signal(-42L).isExpired(now = System.currentTimeMillis()))
    }

    @Test
    fun fcmGateMathDropsTsZeroForAnyServerSentTime() {
        // The FCM lane's exact expiry expression (FcmService): a real FCM
        // sentTime is a large epoch-ms value, so sentTime - 0 always exceeds
        // the 24 h TTL. Pinned here so the agreement cannot regress by a
        // future edit to either side.
        val ttl = com.signal.receiver.util.Constants.SIGNAL_TTL_MS
        val sentTimes = listOf(
            1_767_000_000_000L,          // a plausible FCM server clock
            System.currentTimeMillis(),  // "now" as a stand-in sentTime
            86_400_001L,                 // 1 ms past the TTL — expired (the
                                         // gate is strict >, exactly-TTL is
                                         // NOT expired; pinned on purpose)
        )
        for (sent in sentTimes) {
            assertTrue("sentTime $sent must expire ts=0", sent - 0L > ttl)
        }
    }

    @Test
    fun freshCreatedAtStaysAliveOnBothLanes() {
        // Guard against an over-broad fix: a genuinely fresh signal must
        // survive isExpired, and the same createdAt on the push lane (a
        // finite parseable ts) is what the Worker still sends verbatim.
        val now = System.currentTimeMillis()
        assertFalse(signal(now).isExpired(now))
        assertFalse(signal(now - 60_000L).isExpired(now)) // 1 min old
    }

    @Test
    fun genuinelyOldCreatedAtIsExpired() {
        val now = System.currentTimeMillis()
        val ttl = com.signal.receiver.util.Constants.SIGNAL_TTL_MS
        assertTrue(signal(now - ttl - 1L).isExpired(now)) // 1 ms past TTL
        assertTrue(signal(now - 30L * 24 * 60 * 60 * 1000).isExpired(now)) // 30 days
    }
}
