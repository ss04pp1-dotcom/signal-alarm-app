package com.signal.receiver.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.5 (audit LOW "test coverage"): wire-contract tests for [SignalType].
 * The lowercase wire string is the FCM + Firestore contract shared by phone
 * builds that can be many versions apart, so a silent parsing change is a
 * cross-version break — every shape below is load-bearing.
 */
class SignalTypeTest {

    @Test
    fun everyTypeRoundTripsThroughItsWireName() {
        for (t in SignalType.entries) {
            assertEquals(t, SignalType.fromWire(t.wire))
        }
    }

    @Test
    fun wireNameIsAlwaysLowercase() {
        for (t in SignalType.entries) {
            assertEquals(t.wire, t.wire.lowercase())
        }
    }

    @Test
    fun parsesCaseInsensitively() {
        // The Cloud Function / Firestore docs historically mixed casing.
        assertEquals(SignalType.rt_audio, SignalType.fromWire("RT_AUDIO"))
        assertEquals(SignalType.alarm, SignalType.fromWire("Alarm"))
    }

    @Test
    fun nullInputYieldsNull() {
        assertNull(SignalType.fromWire(null))
    }

    @Test
    fun unknownInputYieldsNullNeverAnException() {
        // A tampered / future field value must degrade to null (callers fall
        // back), never crash the receiver's signal dispatch.
        assertNull(SignalType.fromWire("definitely_not_a_type"))
        assertNull(SignalType.fromWire(""))
        assertNull(SignalType.fromWire("  message  ")) // no trim on purpose
    }

    @Test
    fun legacyNamesStillParse() {
        // The very first wire names must keep working — old kid phones in
        // the field still write these exact strings.
        assertEquals(SignalType.message, SignalType.fromWire("message"))
        assertEquals(SignalType.both, SignalType.fromWire("both"))
        assertEquals(SignalType.stop, SignalType.fromWire("stop"))
        assertEquals(SignalType.account_link, SignalType.fromWire("account_link"))
        assertEquals(SignalType.rt_control, SignalType.fromWire("rt_control"))
    }

    @Test
    fun noTwoTypesShareAWireName() {
        val names = SignalType.entries.map { it.wire }
        assertEquals(names.size, names.toSet().size)
        assertTrue(names.isNotEmpty())
    }
}
