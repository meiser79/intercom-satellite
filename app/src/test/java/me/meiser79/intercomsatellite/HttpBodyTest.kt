package me.meiser79.intercomsatellite

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class HttpBodyTest {
    private fun read(body: String, headers: Map<String, String>): String =
        HttpBody.read(ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)), headers)

    private fun refused(body: String, headers: Map<String, String>, code: Int) {
        try {
            read(body, headers)
            fail("accepted invalid body")
        } catch (e: HttpBody.Invalid) {
            assertEquals(code, e.code)
        }
    }

    @Test
    fun multipleChunksExtensionsAndTrailersAreDecoded() {
        assertEquals(
            "{\"ok\":true}",
            read(
                "5;x=y\r\n{\"ok\"\r\n6\r\n:true}\r\n0\r\nX-Note: value\r\n\r\n",
                mapOf("transfer-encoding" to "chunked"),
            ),
        )
    }

    @Test
    fun ambiguousOrTruncatedRequestsAreRefused() {
        refused("0\r\n\r\n", mapOf("transfer-encoding" to "chunked", "content-length" to "5"), 400)
        refused("1\r\nx", mapOf("transfer-encoding" to "chunked"), 400)
        refused("{}", mapOf("content-length" to "5"), 400)
        refused("{}", mapOf(), 400)
        refused("-1\r\n", mapOf("transfer-encoding" to "chunked"), 400)
    }

    @Test
    fun bothEncodingsEnforceTheSameTotalLimit() {
        refused("", mapOf("content-length" to "65537"), 413)
        refused("10001\r\n", mapOf("transfer-encoding" to "chunked"), 413)
        refused(
            "8000\r\n" + "x".repeat(32768) + "\r\n8001\r\n",
            mapOf("transfer-encoding" to "chunked"),
            413,
        )
        assertEquals(65536, read("x".repeat(65536), mapOf("content-length" to "65536")).length)
    }
}
