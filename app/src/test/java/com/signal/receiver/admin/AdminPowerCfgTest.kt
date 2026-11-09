package com.signal.receiver.admin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.21 POWER CONSOLE — the powerCfg codec's round-trip tests (pure JVM).
 *
 * The string crosses phones, app versions and a cloud doc both sides write
 * and read — every parse/merge shape below is load-bearing wire contract:
 *  - the OWNER side merge-writes the full state on every toggle;
 *  - the KID side parses it (signal fast path: one key; heartbeat ensure:
 *    the whole map) and re-asserts it against the DPM;
 *  - a phone from ANY future version must be able to read whatever an
 *    older one wrote (unknown keys dropped, bad values skipped, never a
 *    crash on a tampered doc).
 */
class AdminPowerCfgTest {

    // ---------------------------------------------------------- round trip

    @Test
    fun encodesInCanonicalOrder() {
        val s = AdminPowers.encode(mapOf("so" to 1L, "mf" to 3L, "cb" to 0L))
        assertEquals("mf=3;cb=0;so=1", s)
    }

    @Test
    fun parseRoundTripsEveryKey() {
        val original = mapOf(
            "mf" to 5L, "ph" to 3L, "lt" to 15_000L, "cb" to 1L,
            "fp" to 0L, "fc" to 1L, "sm" to 1L, "nf" to 0L, "cm" to 1L,
            "sc" to 1L, "at" to 0L, "mp" to 6L, "st" to 600_000L, "so" to 1L,
        )
        assertEquals(original, AdminPowers.parse(AdminPowers.encode(original)))
    }

    @Test
    fun parsesPlainString() {
        assertEquals(mapOf("cb" to 1L, "mf" to 3L), AdminPowers.parse("cb=1;mf=3"))
    }

    // ------------------------------------------------------- tolerance

    @Test
    fun parseNullAndBlankGiveEmpty() {
        assertTrue(AdminPowers.parse(null).isEmpty())
        assertTrue(AdminPowers.parse("").isEmpty())
        assertTrue(AdminPowers.parse("   ").isEmpty())
    }

    @Test
    fun parseGarbageGivesEmpty() {
        assertTrue(AdminPowers.parse("hello world").isEmpty())
        assertTrue(AdminPowers.parse("====;;;;").isEmpty())
    }

    @Test
    fun parseDropsUnknownKeysAndBadValues() {
        // A newer owner app may write keys this build doesn't know; a
        // tampered doc may hold anything. Neither may crash the parse.
        val parsed = AdminPowers.parse("zz=9;cb=1;mf=abc;pl=;")
        assertEquals(mapOf("cb" to 1L), parsed)
    }

    @Test
    fun parseToleratesOtherSeparators() {
        // Defensive: commas / newlines / ampersands parse too, so a future
        // writer change can never brick an older kid phone.
        assertEquals(mapOf("cb" to 1L, "mf" to 3L), AdminPowers.parse("cb=1,mf=3"))
        assertEquals(mapOf("cb" to 1L, "mf" to 3L), AdminPowers.parse("cb=1\nmf=3"))
    }

    @Test
    fun parseDuplicateKeyKeepsLast() {
        assertEquals(mapOf("cb" to 0L), AdminPowers.parse("cb=1;cb=0"))
    }

    @Test
    fun parseNegativeValuesSurvive() {
        // st=-1 is the "never touched" sentinel — it must round-trip.
        assertEquals(mapOf("st" to -1L), AdminPowers.parse("st=-1"))
    }

    // -------------------------------------------------------------- merge

    @Test
    fun mergeIntoEmptyCfg() {
        assertEquals("cb=1", AdminPowers.merge(null, "cb", 1L))
        assertEquals("cb=1", AdminPowers.merge("", "cb", 1L))
    }

    @Test
    fun mergePreservesOtherKeys() {
        val base = AdminPowers.encode(mapOf("mf" to 5L, "cb" to 1L, "so" to 0L))
        val merged = AdminPowers.merge(base, "cb", 0L)
        assertEquals(mapOf("mf" to 5L, "cb" to 0L, "so" to 0L), AdminPowers.parse(merged))
    }

    @Test
    fun mergeOverwritesSameKey() {
        val base = AdminPowers.encode(mapOf("ph" to 3L))
        assertEquals(mapOf("ph" to 10L), AdminPowers.parse(AdminPowers.merge(base, "ph", 10L)))
    }

    @Test
    fun mergeToleratesGarbageBase() {
        assertEquals(
            mapOf("sm" to 1L),
            AdminPowers.parse(AdminPowers.merge("not a cfg at all", "sm", 1L)),
        )
    }

    @Test
    fun mergeDropsUnknownKeyAtEncode() {
        // Unknown keys can never enter the wire string even if a caller
        // somehow passes one (they are filtered by the canonical order).
        val s = AdminPowers.merge(null, "zz", 9L)
        assertNull(AdminPowers.parse(s)["zz"])
        assertFalse(s.contains("zz"))
    }

    // -------------------------------------------------- v1.23.30 keyguard split

    @Test
    fun splitPutsBiometricsAlone() {
        // The field case: fp=1 + notification/camera/widget blocks — the
        // biometric refusal must leave the rest of the toolbox alone.
        val (bio, rest) = AdminPowers.splitKeyguardCfg(
            mapOf("fp" to 1L, "nf" to 1L, "cm" to 1L, "sc" to 1L, "sm" to 1L)
        )
        assertEquals(mapOf("fp" to 1L), bio)
        assertEquals(mapOf("nf" to 1L, "cm" to 1L, "sc" to 1L, "sm" to 1L), rest)
    }

    @Test
    fun splitCoversFaceToo() {
        val (bio, rest) = AdminPowers.splitKeyguardCfg(mapOf("fc" to 1L, "cm" to 1L))
        assertEquals(mapOf("fc" to 1L), bio)
        assertEquals(mapOf("cm" to 1L), rest)
    }

    @Test
    fun splitOnBiometricsOnlyLeavesRestEmpty() {
        val (bio, rest) = AdminPowers.splitKeyguardCfg(mapOf("fp" to 1L, "fc" to 1L))
        assertEquals(mapOf("fp" to 1L, "fc" to 1L), bio)
        assertTrue(rest.isEmpty())
    }

    @Test
    fun splitOnRestOnlyLeavesBioEmpty() {
        val (bio, rest) = AdminPowers.splitKeyguardCfg(mapOf("sm" to 1L, "nf" to 0L))
        assertTrue(bio.isEmpty())
        assertEquals(mapOf("sm" to 1L, "nf" to 0L), rest)
    }

    @Test
    fun splitIgnoresNonKeyguardKeys() {
        // mf/cb/st… are NOT keyguard powers — they must never leak into
        // either DPM call.
        val (bio, rest) = AdminPowers.splitKeyguardCfg(
            mapOf("mf" to 3L, "cb" to 1L, "fp" to 0L, "st" to 600_000L)
        )
        // fp=0 is present but off — it still belongs to the biometric
        // group (an all-zero biometric call is a legitimate "re-enable"
        // request when the owner turns the block OFF).
        assertEquals(mapOf("fp" to 0L), bio)
        assertTrue(rest.isEmpty())
    }

    // ------------------------------------ v1.23.33 read-back verdict

    @Test
    fun verdictTrueWhenAllDemandedBitsPresent() {
        // The field phone's shape: EMUI stores the demanded biometric
        // bits AND throws — only the read-back tells the truth, and the
        // truth is "applied".
        assertTrue(AdminPowers.biometricsAppliedDespiteRefusal(0b0110, 0b0110))
        // Extra bits (the rest-group flags ride along in the same
        // policy) must not change the verdict.
        assertTrue(AdminPowers.biometricsAppliedDespiteRefusal(0b1111, 0b0110))
        assertTrue(AdminPowers.biometricsAppliedDespiteRefusal(0b0001, 0b0001))
    }

    @Test
    fun verdictFalseWhenAnyDemandedBitMissing() {
        // A ROM that truly refuses leaves the demanded bits out of the
        // stored policy — that, and only that, is keyguard_biometrics_
        // refused.
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(0b0100, 0b0110))
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(0b0000, 0b0110))
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(0, 0b0001))
    }

    @Test
    fun verdictFalseWhenTheReadItselfFailed() {
        // -1 = getKeyguardDisabledFeatures threw too — no verdict is
        // possible, so the honest refusal stands.
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(-1, 0b0110))
    }

    @Test
    fun verdictFalseForZeroDemandedBits() {
        // bioFlags == 0 never reaches the verdict path (the biometric
        // call only runs when the owner wants a block ON) — pin that
        // contract so a future reorder cannot turn "asked for nothing"
        // into "applied".
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(0, 0))
        assertFalse(AdminPowers.biometricsAppliedDespiteRefusal(0b0110, 0))
    }
}
