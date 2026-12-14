package com.s1scope.mobile.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogMaskingTest {

    @Test
    fun `api keys keep only the first four characters`() {
        assertEquals("abcd***", LogMasking.maskApiKey("abcd1234567890"))
        assertEquals("***", LogMasking.maskApiKey("abc"))
        assertEquals("<none>", LogMasking.maskApiKey(null))
        assertEquals("<none>", LogMasking.maskApiKey("  "))
    }

    @Test
    fun `pairing codes keep the first and last digit`() {
        assertEquals("1****6", LogMasking.maskPairingCode("123456"))
        assertEquals("1*3", LogMasking.maskPairingCode("123"))
        assertEquals("*", LogMasking.maskPairingCode("7"))
        assertEquals("<none>", LogMasking.maskPairingCode(""))
    }

    @Test
    fun `redact removes a known secret from free text`() {
        val text = "server said code 123456 is invalid"
        assertEquals(
            "server said code *** is invalid",
            LogMasking.redact(text, "123456"),
        )
        // Nothing to redact leaves the text alone.
        assertEquals(text, LogMasking.redact(text, ""))
    }

    @Test
    fun `detail collapses whitespace and bounds length`() {
        assertEquals("a b c", LogMasking.detail("  a\n b\t c  "))
        val long = "x".repeat(50)
        val bounded = LogMasking.detail(long, maxLength = 10)
        assertEquals("xxxxxxxxxx…", bounded)
    }

    @Test
    fun `levels are ordered`() {
        assertTrue(LogLevel.WARN.isLoggable(LogLevel.DEBUG))
        assertFalse(LogLevel.DEBUG.isLoggable(LogLevel.WARN))
        assertTrue(LogLevel.ERROR.isLoggable(LogLevel.ERROR))
    }

    @Test
    fun `a formatted line carries timestamp level tag and message`() {
        val entry = LogEntry(
            timestamp = 0L,
            level = LogLevel.INFO,
            tag = "RideRecorder",
            message = "ride started",
        )
        val line = LogFormat.line(entry, java.time.ZoneId.of("UTC"))
        assertTrue(line.startsWith("1970-01-01T00:00:00.000Z"))
        assertTrue(line.contains("I/RideRecorder: ride started"))
    }
}
