package me.meiser79.intercomsatellite

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The voice-operated switch of one listener when this phone sends the room, as the baby monitor
 * plugin's: it hears every frame and says whether the listener gets it. A quiet room stays silent;
 * a sound above the threshold opens the gate, which then holds a while, so a cry is not cut into
 * pieces. The threshold is set above the room's floor, a low percentile of the last minute, capped,
 * so a long, loud cry cannot raise it out of reach. Time is counted by the audio itself.
 */
internal class VoxGate(aboveFloorDb: Double = DEFAULT_ABOVE_FLOOR_DB, private val holdMs: Long = HOLD_MS) {
    private var above = clampThreshold(aboveFloorDb)
    private var level = SILENCE_DB
    private var floor = MIN_FLOOR_DB
    private var open = false
    private val history = DoubleArray(FLOOR_FRAMES)
    private val sorted = DoubleArray(FLOOR_FRAMES)
    private var filled = 0
    private var next = 0
    private var loud = 0
    private var belowMs = 0L

    @Synchronized fun setAboveFloorDb(db: Double) {
        above = clampThreshold(db)
    }

    @Synchronized fun aboveFloorDb(): Double = above

    /** The smoothed level of the room, in dBFS. */
    @Synchronized fun levelDb(): Double = level

    /** The room's floor, in dBFS. */
    @Synchronized fun floorDb(): Double = floor

    /** The level at which the gate opens, in dBFS. */
    @Synchronized fun thresholdDb(): Double = floor + above

    @Synchronized fun isOpen(): Boolean = open

    /** Takes one frame of 16 kHz PCM16 and says whether the gate is open after it. */
    @Synchronized
    fun feed(frame: ByteArray): Boolean {
        val samples = frame.size / 2
        if (samples == 0) return open
        val ms = samples * 1000L / Wire.RATE
        val now = dbfs(frame)
        // Fast up, slowly down: a cry shows at once, the level falls back over about a second.
        level = if (now >= level) now else level + (now - level) * min(1.0, ms / RELEASE_MS)
        remember(now)
        val threshold = floor + above
        if (!open) {
            // Opening counts the frames themselves: the smoothed level would carry a click on.
            loud = if (now > threshold) loud + 1 else 0
            if (loud >= OPEN_FRAMES) {
                open = true
                belowMs = 0
            }
        } else if (level < threshold - HYSTERESIS_DB) {
            belowMs += ms
            if (belowMs >= holdMs) {
                open = false
                loud = 0
            }
        } else {
            belowMs = 0
        }
        return open
    }

    private fun remember(db: Double) {
        history[next] = db
        next = (next + 1) % history.size
        if (filled < history.size) filled++
        System.arraycopy(history, 0, sorted, 0, filled)
        sorted.sort(0, filled)
        val low = sorted[min((filled * FLOOR_PERCENTILE).toInt(), filled - 1)]
        floor = max(MIN_FLOOR_DB, min(MAX_FLOOR_DB, low))
    }

    companion object {
        const val DEFAULT_ABOVE_FLOOR_DB = 12.0
        const val MIN_ABOVE_FLOOR_DB = 3.0
        const val MAX_ABOVE_FLOOR_DB = 40.0
        /** How long the gate stays open once the room is quiet again. */
        const val HOLD_MS = 5000L
        const val MIN_FLOOR_DB = -80.0
        const val MAX_FLOOR_DB = -45.0
        const val SILENCE_DB = -90.0
        /** Frames above the threshold before the gate opens: 240 ms, so a click does not. */
        private const val OPEN_FRAMES = 3
        private const val HYSTERESIS_DB = 3.0
        private const val RELEASE_MS = 1000.0
        /** The floor: the 10th percentile of the last minute of 80 ms frames. */
        private const val FLOOR_FRAMES = 750
        private const val FLOOR_PERCENTILE = 0.1

        fun clampThreshold(db: Double): Double =
            if (db.isNaN()) DEFAULT_ABOVE_FLOOR_DB else max(MIN_ABOVE_FLOOR_DB, min(MAX_ABOVE_FLOOR_DB, db))

        /** The RMS level of a frame of PCM16 in dBFS. */
        fun dbfs(frame: ByteArray): Double {
            var sum = 0.0
            var i = 0
            while (i + 1 < frame.size) {
                val v = ((frame[i].toInt() and 0xff) or (frame[i + 1].toInt() shl 8)).toShort().toDouble()
                sum += v * v
                i += 2
            }
            val rms = sqrt(sum / max(1, frame.size / 2))
            return if (rms < 1) SILENCE_DB else max(SILENCE_DB, 20 * log10(rms / 32768.0))
        }
    }
}
