package me.meiser79.intercomsatellite;

import java.time.LocalDateTime;

final class QuietHours {
    private QuietHours() {}

    // Bits 0–6 represent Monday through Sunday. The start day owns an overnight window.
    static boolean active(boolean enabled, int days, int start, int end, LocalDateTime now) {
        if (!enabled || days == 0 || start < 0 || start > 1439 || end < 0 || end > 1439)
            return false;
        int minute = now.getHour() * 60 + now.getMinute();
        int today = now.getDayOfWeek().getValue() - 1;
        if (start == end) return (days & (1 << today)) != 0;
        if (start < end) return (days & (1 << today)) != 0 && minute >= start && minute < end;
        if (minute >= start) return (days & (1 << today)) != 0;
        int yesterday = (today + 6) % 7;
        return minute < end && (days & (1 << yesterday)) != 0;
    }

    /**
     * The next moment after now at which active() can change: the start, the end, or midnight,
     * when the day of the week changes.
     */
    static LocalDateTime nextChange(int start, int end, LocalDateTime now) {
        LocalDateTime next = null;
        for (int minute : new int[] {start, end, 0}) {
            if (minute < 0 || minute > 1439) continue;
            LocalDateTime at = now.toLocalDate().atTime(minute / 60, minute % 60);
            if (!at.isAfter(now)) at = at.plusDays(1);
            if (next == null || at.isBefore(next)) next = at;
        }
        return next;
    }
}
