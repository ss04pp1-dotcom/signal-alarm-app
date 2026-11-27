package com.signal.receiver.calls

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Round 2 fix (callrec#2) — the JVM mirror test for the CALLS+SMS report's
 * phone-number canonicalizer: one spelling per contact across the CallLog
 * and SMS halves of the report. Pure function, the StaleRingVerdictTest
 * pattern (the provider queries themselves stay Android-only).
 */
class CallsSmsReporterNumberTest {

    @Test
    fun `separator variants of the same e164 number collapse`() {
        assertEquals("+8801712345678", CallsSmsReporter.canonNumber("+880 1712-345678"))
        assertEquals("+8801712345678", CallsSmsReporter.canonNumber("+8801712345678"))
        assertEquals("+8801712345678", CallsSmsReporter.canonNumber("(+880) 1712 345678"))
        assertEquals("+8801712345678", CallsSmsReporter.canonNumber("\t+880.1712345678 "))
    }

    @Test
    fun `idd prefix becomes plus`() {
        assertEquals("+8801712345678", CallsSmsReporter.canonNumber("008801712345678"))
        assertEquals("+441632960961", CallsSmsReporter.canonNumber("00 44 1632 960961"))
    }

    @Test
    fun `national numbers keep their shape`() {
        assertEquals("01712345678", CallsSmsReporter.canonNumber("01712-345678"))
        assertEquals("911", CallsSmsReporter.canonNumber("911"))
    }

    @Test
    fun `non phone values are kept verbatim`() {
        assertEquals("mom@gmail.com", CallsSmsReporter.canonNumber("mom@gmail.com"))
        assertEquals("FACEBOOK", CallsSmsReporter.canonNumber("FACEBOOK"))
        assertEquals("", CallsSmsReporter.canonNumber("   "))
    }
}
