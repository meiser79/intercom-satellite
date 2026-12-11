package me.meiser79.intercomsatellite

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoWireTest {
    @Test
    fun headerCarriesFlagsSizeAndTimeBigEndian() {
        val frame = VideoWire.pack(false, 1280, 720, 0x01020304L, SPS, PPS, listOf(SLICE))
        assertEquals(0, frame[0].toInt())
        assertEquals(1280, VideoWire.width(frame))
        assertEquals(720, VideoWire.height(frame))
        assertEquals(0x01020304L, VideoWire.timeMs(frame))
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x41, 6), VideoWire.payload(frame))
        assertFalse(VideoWire.isKey(frame))
    }

    @Test
    fun keyFrameLeadsWithItsParameterSetsOnce() {
        // An encoder that repeats SPS/PPS inline must not send them twice.
        val frame = VideoWire.pack(true, 480, 640, 7, SPS, PPS, listOf(SPS, PPS, IDR))
        assertTrue(VideoWire.isKey(frame))
        val units = VideoWire.nals(VideoWire.payload(frame))
        assertEquals(3, units.size)
        assertArrayEquals(SPS, units[0])
        assertArrayEquals(PPS, units[1])
        assertArrayEquals(IDR, units[2])
    }

    @Test
    fun splitsThreeAndFourByteStartCodes() {
        val data = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 0, 1, 0x65, 3)
        val units = VideoWire.nals(data)
        assertEquals(3, units.size)
        assertArrayEquals(byteArrayOf(0x67, 1), units[0])
        assertArrayEquals(byteArrayOf(0x68, 2), units[1])
        assertArrayEquals(byteArrayOf(0x65, 3), units[2])
        assertArrayEquals(byteArrayOf(0x68, 2), VideoWire.find(units, VideoWire.NAL_PPS))
        assertNull(VideoWire.find(listOf(SLICE), VideoWire.NAL_IDR))
    }

    private companion object {
        val SPS = byteArrayOf(0x67, 1, 2)
        val PPS = byteArrayOf(0x68, 3)
        val IDR = byteArrayOf(0x65, 4, 5)
        val SLICE = byteArrayOf(0x41, 6)
    }
}
