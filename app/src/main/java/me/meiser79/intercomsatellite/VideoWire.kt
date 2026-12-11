package me.meiser79.intercomsatellite

import java.io.ByteArrayOutputStream

/**
 * One video frame on the wire: a 9 byte header (flags, width, height, capture time in ms, all big
 * endian) followed by one H.264 access unit in Annex B form. Bit 0 of the flags marks a key frame,
 * which carries its SPS and PPS so any frame after a gap can start a decoder.
 */
internal object VideoWire {
    const val HEADER = 9
    const val KEY = 1
    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    private val START = byteArrayOf(0, 0, 0, 1)

    private fun u(b: Byte): Int = b.toInt() and 255

    fun isKey(frame: ByteArray?): Boolean =
        frame != null && frame.isNotEmpty() && frame[0].toInt() and KEY != 0

    fun width(frame: ByteArray): Int = (u(frame[1]) shl 8) or u(frame[2])

    fun height(frame: ByteArray): Int = (u(frame[3]) shl 8) or u(frame[4])

    fun timeMs(frame: ByteArray): Long =
        (u(frame[5]).toLong() shl 24) or
            (u(frame[6]).toLong() shl 16) or
            (u(frame[7]).toLong() shl 8) or
            u(frame[8]).toLong()

    /** The Annex B payload after the header. */
    fun payload(frame: ByteArray): ByteArray = frame.copyOfRange(HEADER, frame.size)

    fun type(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1f

    /** Builds a frame. Parameter sets in [units] are dropped; key frames get [sps]/[pps]. */
    fun pack(
        key: Boolean,
        width: Int,
        height: Int,
        timeMs: Long,
        sps: ByteArray?,
        pps: ByteArray?,
        units: List<ByteArray>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(if (key) KEY else 0)
        out.write(width shr 8)
        out.write(width)
        out.write(height shr 8)
        out.write(height)
        out.write((timeMs shr 24).toInt())
        out.write((timeMs shr 16).toInt())
        out.write((timeMs shr 8).toInt())
        out.write(timeMs.toInt())
        if (key) {
            out.write(START)
            out.write(sps!!)
            out.write(START)
            out.write(pps!!)
        }
        for (unit in units) {
            val t = type(unit)
            if (t < 0 || t == NAL_SPS || t == NAL_PPS) continue
            out.write(START)
            out.write(unit)
        }
        return out.toByteArray()
    }

    /** Splits Annex B data (3 or 4 byte start codes) into NAL units without their start codes. */
    fun nals(data: ByteArray, offset: Int, length: Int): MutableList<ByteArray> {
        val units = ArrayList<ByteArray>()
        val end = offset + length
        var start = -1
        var i = offset
        while (i + 2 < end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                if (start >= 0) units.add(trim(data, start, i))
                i += 3
                start = i
            } else i++
        }
        if (start in 0 until end) units.add(data.copyOfRange(start, end))
        else if (start < 0 && length > 0) units.add(data.copyOfRange(offset, end))
        return units
    }

    fun nals(data: ByteArray): MutableList<ByteArray> = nals(data, 0, data.size)

    /** Drops the zero byte a 4 byte start code leaves at the end of the unit before it. */
    private fun trim(data: ByteArray, from: Int, to: Int): ByteArray {
        var end = to
        while (end > from && data[end - 1].toInt() == 0) end--
        return data.copyOfRange(from, end)
    }

    fun find(units: List<ByteArray>, type: Int): ByteArray? = units.firstOrNull { type(it) == type }
}
