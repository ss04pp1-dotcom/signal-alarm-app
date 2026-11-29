package com.signal.receiver.realtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.25.03 (round-7, the "1.23.99 obdi khubi smooth silo" round): pins
 * the ADAPTIVE SCTP-OPEN watchdog's extension decision. The flat 30 s
 * window (v1.24.00) killed the slow BD-NAT relay sessions 1.23.99 used
 * to wait out and win — these cases pin exactly which deadline
 * expirations earn another slice and which still end honestly.
 */
class RtDcOpenDecisionTest {

    private fun snap(dtls: String?, bytes: Long) =
        RtDcOpenDecision.Snapshot(dtls, bytes)

    // ---- the EXTEND cases (the 1.23.99 outcomes this round restores) ----

    @Test
    fun `dtls connecting extends`() {
        // The handshake is mid-flight and retrying — the classic slow
        // relay that used to connect at 40-60 s.
        assertTrue(
            RtDcOpenDecision.shouldExtend(
                snap("connecting", 1_000L), snap("connecting", 1_000L)
            )
        )
    }

    @Test
    fun `dtls connecting extends even with no previous sample`() {
        // Only one snapshot landed — the DTLS evidence alone is enough.
        assertTrue(
            RtDcOpenDecision.shouldExtend(null, snap("connecting", 0L))
        )
    }

    @Test
    fun `growing pair bytes extends without dtls evidence`() {
        // Builds that expose no transport report: raw liveness — bytes
        // arrived on the selected pair between the two samples.
        assertTrue(
            RtDcOpenDecision.shouldExtend(
                snap(null, 5_000L), snap(null, 5_120L)
            )
        )
    }

    @Test
    fun `growing pair bytes extends even when dtls says new`() {
        // "new" alone would not extend, but packets ARE arriving — the
        // handshake is about to start; the link is alive.
        assertTrue(
            RtDcOpenDecision.shouldExtend(
                snap("new", 5_000L), snap("new", 5_120L)
            )
        )
    }

    @Test
    fun `one byte of growth is enough`() {
        assertTrue(
            RtDcOpenDecision.shouldExtend(
                snap(null, 5_000L), snap(null, 5_001L)
            )
        )
    }

    // ---- the HONEST-FAIL cases (what the watchdog was built for) ----

    @Test
    fun `dtls connected with closed channel does not extend`() {
        // DTLS done but the SCTP stream never appeared — the exact
        // negotiation glitch the v1.24.00 watchdog exists to end.
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap("connected", 8_000L), snap("connected", 8_000L)
            )
        )
    }

    @Test
    fun `frozen bytes with dtls new does not extend`() {
        // The handshake never even started and nothing is arriving.
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap("new", 5_000L), snap("new", 5_000L)
            )
        )
    }

    @Test
    fun `dtls failed does not extend`() {
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap("failed", 5_000L), snap("failed", 5_000L)
            )
        )
    }

    @Test
    fun `dtls closed does not extend`() {
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap("closed", 5_000L), snap("closed", 5_000L)
            )
        )
    }

    @Test
    fun `frozen bytes with no dtls evidence does not extend`() {
        // A half-dead path: our retransmits leave, nothing ever comes
        // back — waiting longer only burns the mic + CPU lock.
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap(null, 5_000L), snap(null, 5_000L)
            )
        )
    }

    @Test
    fun `no previous sample and no dtls evidence does not extend`() {
        // getStats never landed a usable pair — "no evidence" is never a
        // reason to keep holding the session.
        assertFalse(
            RtDcOpenDecision.shouldExtend(null, snap(null, -1L))
        )
    }

    @Test
    fun `first ever counter landing does not extend`() {
        // prev is the -1 "never polled" sentinel: a first-ever reading is
        // new information, not proof the link is moving.
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap(null, -1L), snap(null, 5_000L)
            )
        )
    }

    @Test
    fun `shrinking bytes does not extend`() {
        // Defensive: a counter can only shrink across ENGINES, and the
        // service re-arms fresh snapshots on a rebuild — but if a stale
        // pair ever reached the decision, strict > must refuse it.
        assertFalse(
            RtDcOpenDecision.shouldExtend(
                snap(null, 6_000L), snap(null, 5_000L)
            )
        )
    }
}
