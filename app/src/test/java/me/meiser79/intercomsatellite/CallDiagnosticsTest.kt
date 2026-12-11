package me.meiser79.intercomsatellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallDiagnosticsTest {
    @Test
    fun signedUrlsAndKeysInExceptionsAreNeverCopied() {
        val d = CallDiagnostics()
        d.error(
            "WebSocket",
            RuntimeException("https://device/api/audio?token=SECRET", SecurityException("shared-key")),
        )
        val r = d.report()
        assertTrue(r.contains("RuntimeException / SecurityException"))
        assertFalse(r.contains("SECRET"))
        assertFalse(r.contains("device"))
        assertFalse(r.contains("shared-key"))
    }

    @Test
    fun historyIsBoundedAndNewCallResetsIt() {
        val d = CallDiagnostics()
        for (i in 0 until 80) d.event("event $i")
        assertEquals(61, lines(d.report()))
        d.clear()
        assertEquals(1, lines(d.report()))
    }

    /** The lines of a report, a trailing line break not counted. */
    private fun lines(report: String): Int = report.split("\n").dropLastWhile { it.isEmpty() }.size
}
