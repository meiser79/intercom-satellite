package me.meiser79.intercomsatellite

/**
 * ITU-T G.722 at 64 kbit/s, as the gateway codes it (src/audio/g722.go there): 16 kHz PCM16 split by
 * a QMF into a low and a high band, each coded with sub-band ADPCM. One byte carries two samples,
 * so the relay's audio takes 64 instead of 256 kbit/s. The gateway turns it into PCM for the kiosk.
 */
internal object G722 {
    /**
     * The WebSocket subprotocol that agrees on it: offered on an audio socket, taken in the answer,
     * as the gateway does with the kiosk's sockets it codes (docs/Relay.md in the gateway).
     */
    const val HEADER = "Sec-WebSocket-Protocol"
    const val NAME = "intercom-g722"

    private val q6 =
        intArrayOf(0, 35, 72, 110, 150, 190, 233, 276, 323, 370, 422, 473, 530, 587, 650, 714,
            786, 858, 940, 1023, 1121, 1219, 1339, 1458, 1612, 1765, 1980, 2195, 2557, 2919, 0, 0)
    private val iln =
        intArrayOf(0, 63, 62, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22, 21, 20, 19,
            18, 17, 16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 0)
    private val ilp =
        intArrayOf(0, 61, 60, 59, 58, 57, 56, 55, 54, 53, 52, 51, 50, 49, 48, 47,
            46, 45, 44, 43, 42, 41, 40, 39, 38, 37, 36, 35, 34, 33, 32, 0)
    private val wl = intArrayOf(-60, -30, 58, 172, 334, 538, 1198, 3042)
    private val rl42 = intArrayOf(0, 7, 6, 5, 4, 3, 2, 1, 7, 6, 5, 4, 3, 2, 1, 0)
    private val ilb =
        intArrayOf(2048, 2093, 2139, 2186, 2233, 2282, 2332, 2383, 2435, 2489, 2543, 2599, 2656,
            2714, 2774, 2834, 2896, 2960, 3025, 3091, 3158, 3228, 3298, 3371, 3444, 3520, 3597, 3676,
            3756, 3838, 3922, 4008)
    private val qm4 =
        intArrayOf(0, -20456, -12896, -8968, -6288, -4240, -2584, -1200,
            20456, 12896, 8968, 6288, 4240, 2584, 1200, 0)
    private val qm6 =
        intArrayOf(
            -136, -136, -136, -136, -24808, -21904, -19008, -16704,
            -14984, -13512, -12280, -11192, -10232, -9360, -8576, -7856,
            -7192, -6576, -6000, -5456, -4944, -4464, -4008, -3576,
            -3168, -2776, -2400, -2032, -1688, -1360, -1040, -728,
            24808, 21904, 19008, 16704, 14984, 13512, 12280, 11192,
            10232, 9360, 8576, 7856, 7192, 6576, 6000, 5456,
            4944, 4464, 4008, 3576, 3168, 2776, 2400, 2032,
            1688, 1360, 1040, 728, 432, 136, -432, -136)
    private val qm2 = intArrayOf(-7408, -1616, 7408, 1616)
    private val qmf = intArrayOf(3, -11, 12, 32, -210, 951, 3876, -805, 362, -156, 53, -11)
    private val ihn = intArrayOf(0, 1, 0)
    private val ihp = intArrayOf(0, 3, 2)
    private val wh = intArrayOf(0, -214, 798)
    private val rh2 = intArrayOf(2, 1, 2, 1)

    private fun sat16(x: Int): Int = if (x > 32767) 32767 else if (x < -32768) -32768 else x

    private fun scale(nb: Int, shift: Int): Int {
        val wd1 = (nb shr 6) and 31
        val wd2 = shift - (nb shr 11)
        return if (wd2 < 0) (ilb[wd1] shl -wd2) shl 2 else (ilb[wd1] shr wd2) shl 2
    }

    /** The adaptive predictor and quantizer scale of one band. */
    private class Band(var det: Int) {
        var s = 0
        var sp = 0
        var sz = 0
        val r = IntArray(3)
        val a = IntArray(3)
        val ap = IntArray(3)
        val p = IntArray(3)
        val d = IntArray(7)
        val b = IntArray(7)
        val bp = IntArray(7)
        val sg = IntArray(7)
        var nb = 0

        /** Block 4: reconstruction and the predictor's adaptation, for the quantized difference. */
        fun update(dq: Int) {
            d[0] = dq
            r[0] = sat16(s + dq)
            p[0] = sat16(sz + dq)

            for (i in 0 until 3) sg[i] = p[i] shr 15
            var wd1 = sat16(a[1] shl 2)
            var wd2 = if (sg[0] == sg[1]) -wd1 else wd1
            if (wd2 > 32767) wd2 = 32767
            var wd3 = if (sg[0] == sg[2]) 128 else -128
            wd3 += wd2 shr 7
            wd3 += (a[2] * 32512) shr 15
            if (wd3 > 12288) wd3 = 12288 else if (wd3 < -12288) wd3 = -12288
            ap[2] = wd3

            sg[0] = p[0] shr 15
            sg[1] = p[1] shr 15
            wd1 = if (sg[0] == sg[1]) 192 else -192
            wd2 = (a[1] * 32640) shr 15
            ap[1] = sat16(wd1 + wd2)
            wd3 = sat16(15360 - ap[2])
            if (ap[1] > wd3) ap[1] = wd3 else if (ap[1] < -wd3) ap[1] = -wd3

            wd1 = if (dq == 0) 0 else 128
            sg[0] = dq shr 15
            for (i in 1 until 7) {
                sg[i] = d[i] shr 15
                wd2 = if (sg[i] == sg[0]) wd1 else -wd1
                wd3 = (b[i] * 32640) shr 15
                bp[i] = sat16(wd2 + wd3)
            }

            for (i in 6 downTo 1) {
                d[i] = d[i - 1]
                b[i] = bp[i]
            }
            for (i in 2 downTo 1) {
                r[i] = r[i - 1]
                p[i] = p[i - 1]
                a[i] = ap[i]
            }

            wd1 = sat16(r[1] + r[1])
            wd1 = (a[1] * wd1) shr 15
            wd2 = sat16(r[2] + r[2])
            wd2 = (a[2] * wd2) shr 15
            sp = sat16(wd1 + wd2)

            var z = 0
            for (i in 6 downTo 1) {
                wd1 = sat16(d[i] + d[i])
                z += (b[i] * wd1) shr 15
            }
            sz = sat16(z)

            s = sat16(sp + sz)
        }

        fun scaleLow(ril: Int) {
            nb = ((nb * 127) shr 7) + wl[rl42[ril]]
            if (nb < 0) nb = 0 else if (nb > 18432) nb = 18432
            det = scale(nb, 8)
        }

        fun scaleHigh(ihigh: Int) {
            nb = ((nb * 127) shr 7) + wh[rh2[ihigh]]
            if (nb < 0) nb = 0 else if (nb > 22528) nb = 22528
            det = scale(nb, 10)
        }
    }

    /** Codes 16 kHz PCM16 little endian; keeps its state across frames, one per socket. */
    class Encoder {
        private val x = IntArray(24)
        private val lo = Band(32)
        private val hi = Band(8)
        private var held = 0
        private var odd = false

        /** One byte per two samples; an odd sample is kept for the next frame. */
        fun encode(pcm: ByteArray): ByteArray {
            val samples = pcm.size / 2
            val out = ByteArray((samples + (if (odd) 1 else 0)) / 2)
            var n = 0
            for (i in 0 until samples) {
                val v = ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 255)).toShort().toInt()
                if (!odd) {
                    held = v
                    odd = true
                    continue
                }
                odd = false
                out[n++] = pair(held, v)
            }
            return out
        }

        private fun pair(s0: Int, s1: Int): Byte {
            System.arraycopy(x, 2, x, 0, 22)
            x[22] = s0
            x[23] = s1
            var sumeven = 0
            var sumodd = 0
            for (i in 0 until 12) {
                sumodd += x[2 * i] * qmf[i]
                sumeven += x[2 * i + 1] * qmf[11 - i]
            }
            val xlow = (sumeven + sumodd) shr 14
            val xhigh = (sumeven - sumodd) shr 14

            val el = sat16(xlow - lo.s)
            var wd = if (el < 0) -(el + 1) else el
            var i = 1
            while (i < 30) {
                if (wd < (q6[i] * lo.det) shr 12) break
                i++
            }
            val ilow = if (el < 0) iln[i] else ilp[i]
            val ril = ilow shr 2
            val dlow = (lo.det * qm4[ril]) shr 15
            lo.scaleLow(ril)
            lo.update(dlow)

            val eh = sat16(xhigh - hi.s)
            wd = if (eh < 0) -(eh + 1) else eh
            val mih = if (wd >= (564 * hi.det) shr 12) 2 else 1
            val ihigh = if (eh < 0) ihn[mih] else ihp[mih]
            val dhigh = (hi.det * qm2[ihigh]) shr 15
            hi.scaleHigh(ihigh)
            hi.update(dhigh)

            return ((ihigh shl 6) or ilow).toByte()
        }
    }

    /** Turns G.722 back into 16 kHz PCM16 little endian; keeps its state, one per socket. */
    class Decoder {
        private val x = IntArray(24)
        private val lo = Band(32)
        private val hi = Band(8)

        /** Two samples per byte. */
        fun decode(g722: ByteArray): ByteArray {
            val out = ByteArray(g722.size * 4)
            var n = 0
            for (c in g722) {
                val code = c.toInt() and 255
                val ilow = code and 0x3F
                val ihigh = (code shr 6) and 3

                var rlow = lo.s + ((lo.det * qm6[ilow]) shr 15)
                if (rlow > 16383) rlow = 16383 else if (rlow < -16384) rlow = -16384
                val ril = ilow shr 2
                val dlow = (lo.det * qm4[ril]) shr 15
                lo.scaleLow(ril)
                lo.update(dlow)

                val dhigh = (hi.det * qm2[ihigh]) shr 15
                var rhigh = dhigh + hi.s
                if (rhigh > 16383) rhigh = 16383 else if (rhigh < -16384) rhigh = -16384
                hi.scaleHigh(ihigh)
                hi.update(dhigh)

                System.arraycopy(x, 2, x, 0, 22)
                x[22] = rlow + rhigh
                x[23] = rlow - rhigh
                var xout1 = 0
                var xout2 = 0
                for (i in 0 until 12) {
                    xout2 += x[2 * i] * qmf[i]
                    xout1 += x[2 * i + 1] * qmf[11 - i]
                }
                val v1 = sat16(xout1 shr 11)
                val v2 = sat16(xout2 shr 11)
                out[n++] = v1.toByte()
                out[n++] = (v1 shr 8).toByte()
                out[n++] = v2.toByte()
                out[n++] = (v2 shr 8).toByte()
            }
            return out
        }
    }
}
