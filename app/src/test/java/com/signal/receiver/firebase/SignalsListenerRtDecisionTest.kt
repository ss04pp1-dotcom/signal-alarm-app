package com.signal.receiver.firebase

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.25.02 (the "phone jege nai" round): pins the rt_ catch-up verdict
 * semantics extracted from SignalsListener.dispatchFromCatchUp —
 * including the NEW honest-terminal rule: a wake whose session is
 * PROVEN over (Found+terminal, or the doc deleted at session end) is
 * marked delivered instead of being silently dropped (the old silent
 * skip left those rows 'pushed' forever in the D1 inbox — re-served by
 * every poll, never resolved in the owner's history; 2026-11-28 field
 * evidence: 21 of the day's rt_/alarm/stop rows sat at 'pushed' for
 * hours while the phone was provably dispatching).
 */
class SignalsListenerRtDecisionTest {

    private val WINDOW = 105_000L // RT_CHECK_TIMEOUT 45 s + one poll gap 60 s

    @Test
    fun `found with failed session is skip and mark`() {
        assertEquals(
            RtCatchUpDecision.SKIP_AND_MARK,
            rtCatchUpDecision(found = true, sessionStatus = "failed", ageMs = 500L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `found with stop session is skip and mark`() {
        assertEquals(
            RtCatchUpDecision.SKIP_AND_MARK,
            rtCatchUpDecision(found = true, sessionStatus = "stop", ageMs = 500L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `found with live session still dispatches`() {
        assertEquals(
            RtCatchUpDecision.DISPATCH,
            rtCatchUpDecision(found = true, sessionStatus = "connecting", ageMs = 30_000L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `found with null status still dispatches`() {
        // A half-written doc (Found(null)) — the owner may still be waiting.
        assertEquals(
            RtCatchUpDecision.DISPATCH,
            rtCatchUpDecision(found = true, sessionStatus = null, ageMs = 30_000L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `missing session doc is skip and mark — the honest terminal`() {
        // The session ran and its doc was deleted at its end: a FACT that
        // the wake is over. v1.25.02: mark delivered, never re-serve.
        assertEquals(
            RtCatchUpDecision.SKIP_AND_MARK,
            rtCatchUpDecision(found = false, sessionStatus = null, ageMs = 500L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `unknown young wake dispatches optimistically`() {
        // v1.23.70: the bridge-served reconcile runs exactly when this
        // read answers Unknown (stalled channel) — a young wake gets its
        // chance regardless.
        assertEquals(
            RtCatchUpDecision.DISPATCH,
            rtCatchUpDecision(found = null, sessionStatus = null, ageMs = 60_000L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `unknown old wake stays a silent skip`() {
        // Never proven dead — a terminal would be a guess.
        assertEquals(
            RtCatchUpDecision.SKIP_SILENT,
            rtCatchUpDecision(found = null, sessionStatus = null, ageMs = 106_000L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `read-throw young wake dispatches optimistically`() {
        // found == null also covers the read itself throwing.
        assertEquals(
            RtCatchUpDecision.DISPATCH,
            rtCatchUpDecision(found = null, sessionStatus = null, ageMs = 5_000L, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `boundary age exactly at window still dispatches`() {
        assertEquals(
            RtCatchUpDecision.DISPATCH,
            rtCatchUpDecision(found = null, sessionStatus = null, ageMs = WINDOW, youngOptimisticMs = WINDOW),
        )
    }

    @Test
    fun `boundary age one past window skips silently`() {
        assertEquals(
            RtCatchUpDecision.SKIP_SILENT,
            rtCatchUpDecision(found = null, sessionStatus = null, ageMs = WINDOW + 1, youngOptimisticMs = WINDOW),
        )
    }
}
