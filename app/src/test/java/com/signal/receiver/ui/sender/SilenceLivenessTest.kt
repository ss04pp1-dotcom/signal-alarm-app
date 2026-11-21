package com.signal.receiver.ui.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.93 (the "gol meler por sob bondho" round) — pins the pure
 * boundaries of the TOTAL-SILENCE LIVENESS suffix.
 *
 * The owner's 2026-11-21 field report: after one messy incident the
 * cascade was photo fail -> audio fail -> screenshot fail -> total
 * blackout, cleared only by the reinstall's process restart. The kid's
 * LAST HEARTBEAT goes stale BEFORE the first failing command — that
 * stamp is the difference between "the phone was already dead (battery
 * manager froze it; open the app there / fix its battery settings)" and
 * "a live phone whose capture lane died" (keep the generic verdict).
 *
 * Every boundary is pinned with exact values (the v1.23.71 CI lesson:
 * an unpinned boundary WILL flake).
 */
class SilenceLivenessTest {

    private val NOW = 1_700_000_000_000L // fixed epoch — no wall clock in tests

    private fun minutesAgo(min: Long): Long = NOW - min * 60_000L

    // ------------------------------------------------- fresh / unknown / skew

    @Test fun `null lastSeen yields no suffix`() {
        assertNull(silenceLivenessSuffix(null, NOW))
    }

    @Test fun `zero lastSeen yields no suffix`() {
        assertNull(silenceLivenessSuffix(0L, NOW))
    }

    @Test fun `negative lastSeen yields no suffix`() {
        assertNull(silenceLivenessSuffix(-5L, NOW))
    }

    @Test fun `heartbeat 24 min old is still fresh (one missed beat tolerance)`() {
        assertNull(silenceLivenessSuffix(minutesAgo(24), NOW))
    }

    @Test fun `backwards clock (future lastSeen) yields no suffix`() {
        // lastSeen 10 min IN THE FUTURE (clock skew / NTP snap): the age
        // is negative — unreadable, say nothing rather than a wrong age.
        assertNull(silenceLivenessSuffix(NOW + 10 * 60_000L, NOW))
    }

    // ------------------------------------------------------- the stale class

    @Test fun `heartbeat 25 min old is the first stale minute`() {
        val s = silenceLivenessSuffix(minutesAgo(25), NOW)
        assertNotNull(s)
        assertTrue(s!!.contains("25 minutes"))
    }

    @Test fun `heartbeat 26 min old is stale`() {
        val s = silenceLivenessSuffix(minutesAgo(26), NOW)
        assertNotNull(s)
        assertTrue(s!!.contains("26 minutes"))
    }

    @Test fun `heartbeat 59 min old stays on the minutes line`() {
        val s = silenceLivenessSuffix(minutesAgo(59), NOW)
        assertTrue(s!!.contains("59 minutes"))
        assertTrue(!s.contains(" h "))
    }

    @Test fun `heartbeat 60 min old rolls to hours`() {
        val s = silenceLivenessSuffix(minutesAgo(60), NOW)
        assertTrue(s!!.contains("1 h 0 min"))
    }

    @Test fun `heartbeat 5 h 30 min old rolls to hours`() {
        val s = silenceLivenessSuffix(minutesAgo(5 * 60 + 30), NOW)
        assertTrue(s!!.contains("5 h 30 min"))
    }

    @Test fun `heartbeat 23 h 59 min old stays on the hours line`() {
        val s = silenceLivenessSuffix(minutesAgo(23 * 60 + 59), NOW)
        assertTrue(s!!.contains("23 h 59 min"))
        assertTrue(!s.contains("over a day"))
    }

    @Test fun `heartbeat 24 h old rolls to the day line`() {
        val s = silenceLivenessSuffix(minutesAgo(24 * 60), NOW)
        assertTrue(s!!.contains("over a day (1 d)"))
    }

    @Test fun `heartbeat 3 days old shows three days`() {
        val s = silenceLivenessSuffix(minutesAgo(3 * 24 * 60), NOW)
        assertTrue(s!!.contains("over a day (3 d)"))
    }

    // ------------------------------------------------------ the message body

    @Test fun `the stale suffix says the phone was dead BEFORE the command`() {
        val s = silenceLivenessSuffix(minutesAgo(40), NOW)
        assertTrue(s!!.contains("BEFORE this command"))
    }

    @Test fun `the stale suffix names the battery manager and the EMUI toggles`() {
        val s = silenceLivenessSuffix(minutesAgo(40), NOW)
        assertTrue(s!!.contains("battery manager"))
        assertTrue(s.contains("Battery → App launch"))
    }

    @Test fun `the stale suffix explains why the reinstall appeared to fix it`() {
        val s = silenceLivenessSuffix(minutesAgo(40), NOW)
        assertTrue(s!!.contains("reinstall/update appeared to fix it"))
    }

    @Test fun `the stale suffix tells the owner opening the app revives it`() {
        val s = silenceLivenessSuffix(minutesAgo(40), NOW)
        assertTrue(s!!.contains("Opening the app once on that phone revives it"))
    }

    // ------------------------------------------- boundary arithmetic exactness

    @Test fun `exactly 25 minutes is stale because 25 is not below 25`() {
        // The pinned boundary: SILENCE_STALE_AFTER_MIN itself IS stale
        // (age < threshold is the fresh condition).
        assertEquals(25L, SILENCE_STALE_AFTER_MIN)
        assertNotNull(silenceLivenessSuffix(minutesAgo(25), NOW))
    }

    @Test fun `sub-minute staleness truncates to zero minutes and stays fresh`() {
        // 24 min 59 s old — integer division floors to 24 min: fresh.
        assertNull(silenceLivenessSuffix(NOW - (25 * 60_000L - 1_000L), NOW))
    }
}
