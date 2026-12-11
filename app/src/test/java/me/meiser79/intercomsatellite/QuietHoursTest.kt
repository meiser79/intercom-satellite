package me.meiser79.intercomsatellite

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuietHoursTest {
    @Test
    fun daytimeUsesSelectedStartDayAndExclusiveEnd() {
        assertFalse(QuietHours.active(true, 1, 540, 1020, LocalDateTime.of(2026, 9, 28, 8, 59)))
        assertTrue(QuietHours.active(true, 1, 540, 1020, LocalDateTime.of(2026, 9, 28, 9, 0)))
        assertFalse(QuietHours.active(true, 1, 540, 1020, LocalDateTime.of(2026, 9, 28, 17, 0)))
    }

    @Test
    fun overnightWindowBelongsToPreviousDay() {
        val monday = 1
        assertTrue(QuietHours.active(true, monday, 1320, 420, LocalDateTime.of(2026, 9, 28, 23, 0)))
        assertTrue(QuietHours.active(true, monday, 1320, 420, LocalDateTime.of(2026, 9, 29, 6, 59)))
        assertFalse(QuietHours.active(true, monday, 1320, 420, LocalDateTime.of(2026, 9, 29, 7, 0)))
        assertFalse(QuietHours.active(true, monday, 1320, 420, LocalDateTime.of(2026, 9, 29, 23, 0)))
    }

    @Test
    fun disabledAndEmptyDaysNeverBlock() {
        val now = LocalDateTime.of(2026, 9, 28, 23, 0)
        assertFalse(QuietHours.active(false, 127, 1320, 420, now))
        assertFalse(QuietHours.active(true, 0, 1320, 420, now))
    }

    @Test
    fun nextChangeIsTheNextStartEndOrMidnight() {
        val evening = LocalDateTime.of(2026, 9, 28, 21, 30)
        assertEquals(LocalDateTime.of(2026, 9, 28, 22, 0), QuietHours.nextChange(1320, 420, evening))
        val night = LocalDateTime.of(2026, 9, 28, 22, 0)
        assertEquals(LocalDateTime.of(2026, 9, 29, 0, 0), QuietHours.nextChange(1320, 420, night))
        val early = LocalDateTime.of(2026, 9, 29, 3, 0)
        assertEquals(LocalDateTime.of(2026, 9, 29, 7, 0), QuietHours.nextChange(1320, 420, early))
        val morning = LocalDateTime.of(2026, 9, 29, 7, 0)
        assertEquals(LocalDateTime.of(2026, 9, 29, 22, 0), QuietHours.nextChange(1320, 420, morning))
    }
}
