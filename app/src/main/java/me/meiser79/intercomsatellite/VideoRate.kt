package me.meiser79.intercomsatellite

import kotlin.math.max
import kotlin.math.min

/**
 * The bitrate the camera's encoder sends at, adapted to what the link carries. A link that drops
 * frames (VideoLink) has more on its way than arrives: each second with a drop takes the rate down
 * by 30 %, to [lowest] at most, so the picture stays fluid and gets only as soft as it must. Each
 * [CLEAN_MS] without one take it up by 20 % again, to the chosen quality's [highest]. On the home
 * Wi-Fi nothing drops and the rate stays where it is.
 */
internal class VideoRate(private val highest: Int, private val lowest: Int = LOWEST) {
    /** The rate now, in bit/s. */
    var rate = highest
        private set

    /** The lowest rate this call came down to, for the diagnostics. */
    var low = highest
        private set

    private var windowStart = 0L
    private var dropsInWindow = false
    private var cleanSince = 0L

    /** Notes one frame, sent or dropped, at [now] ms; returns the new rate when it changes, else 0. */
    fun frame(dropped: Boolean, now: Long): Int {
        if (windowStart == 0L) {
            windowStart = now
            cleanSince = now
        }
        if (dropped) dropsInWindow = true
        if (now - windowStart < WINDOW_MS) return 0
        val old = rate
        if (dropsInWindow) {
            rate = max(min(lowest, highest), rate * 7 / 10)
            cleanSince = now
        } else if (now - cleanSince >= CLEAN_MS && rate < highest) {
            rate = min(highest, rate * 12 / 10)
            cleanSince = now
        }
        windowStart = now
        dropsInWindow = false
        low = min(low, rate)
        return if (rate != old) rate else 0
    }

    companion object {
        const val LOWEST = 150_000
        const val WINDOW_MS = 1_000L
        const val CLEAN_MS = 3_000L
    }
}
