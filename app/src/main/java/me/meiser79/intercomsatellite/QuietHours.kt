package me.meiser79.intercomsatellite

import java.time.LocalDateTime

internal object QuietHours {
    // Bits 0–6 represent Monday through Sunday. The start day owns an overnight window.
    fun active(enabled: Boolean, days: Int, start: Int, end: Int, now: LocalDateTime): Boolean {
        if (!enabled || days == 0 || start !in 0..1439 || end !in 0..1439) return false
        val minute = now.hour * 60 + now.minute
        val today = now.dayOfWeek.value - 1
        if (start == end) return days and (1 shl today) != 0
        if (start < end) return days and (1 shl today) != 0 && minute >= start && minute < end
        if (minute >= start) return days and (1 shl today) != 0
        val yesterday = (today + 6) % 7
        return minute < end && days and (1 shl yesterday) != 0
    }

    /**
     * The next moment after now at which active() can change: the start, the end, or midnight,
     * when the day of the week changes.
     */
    fun nextChange(start: Int, end: Int, now: LocalDateTime): LocalDateTime {
        var next: LocalDateTime? = null
        for (minute in intArrayOf(start, end, 0)) {
            if (minute !in 0..1439) continue
            var at = now.toLocalDate().atTime(minute / 60, minute % 60)
            if (!at.isAfter(now)) at = at.plusDays(1)
            if (next == null || at.isBefore(next)) next = at
        }
        // Midnight always counts.
        return next!!
    }
}
