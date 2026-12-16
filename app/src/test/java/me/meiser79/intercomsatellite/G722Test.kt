package me.meiser79.intercomsatellite

import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Test

/** The phone codes G.722 byte for byte as the gateway does: the hashes come from its Go code. */
class G722Test {
    private fun sha(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun signal(): ByteArray {
        val pcm = ByteArray(3200 * 2)
        for (i in 0 until 3200) {
            val v = (8000 * sin(i * 2 * PI * 440 / 16000) + 3000 * sin(i * 2 * PI * 3100 / 16000)).toInt()
            pcm[2 * i] = v.toByte()
            pcm[2 * i + 1] = (v shr 8).toByte()
        }
        return pcm
    }

    @Test
    fun codesAsTheGatewayDoes() {
        val pcm = signal()
        val enc = G722.Encoder()
        val code = java.io.ByteArrayOutputStream()
        // 80 ms frames, the last one short, as the gateway's vectors were made.
        var at = 0
        while (at < pcm.size) {
            val end = minOf(at + 2560, pcm.size)
            code.write(enc.encode(pcm.copyOfRange(at, end)))
            at = end
        }
        val g = code.toByteArray()
        assertEquals(1600, g.size)
        assertEquals("12fc81c40eb814d4cc8fe0ca3396e07d09f56574d688264e9983ccb297b1e83f", sha(g))

        val out = G722.Decoder().decode(g)
        assertEquals(6400, out.size)
        assertEquals("7fe0163146c31e5ebf2be32f01c911f3a59afd3a0ce61d062f3b2af8a66ff817", sha(out))
    }

    @Test
    fun keepsAnOddSampleForTheNextFrame() {
        val pcm = signal()
        val whole = G722.Encoder().encode(pcm)
        val enc = G722.Encoder()
        val split = enc.encode(pcm.copyOfRange(0, 6)) + enc.encode(pcm.copyOfRange(6, pcm.size))
        assertEquals(sha(whole), sha(split))
    }
}
