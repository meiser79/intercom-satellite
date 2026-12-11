package me.meiser79.intercomsatellite

import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireTest {
    // Constructed independently in the documented Dart AuthStore order and encoding.
    private fun kioskToken(payload: String, key: String): String {
        val encoded = Base64.getUrlEncoder().encodeToString(payload.toByteArray(Charsets.UTF_8))
        val hmac = Mac.getInstance("HmacSHA256")
        hmac.init(SecretKeySpec("intercom:$key".toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return encoded + "." +
            Base64.getUrlEncoder().encodeToString(hmac.doFinal(encoded.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun acceptsKioskTokenWithPaddedBase64AndMillisecondExpiry() {
        val token =
            kioskToken(
                "{\"intercom\":\"test-call-1\",\"from\":\"kitchen\",\"n\":\"a1b\",\"exp\":1060000}",
                "test-shared-key",
            )
        val wire = Wire("test-shared-key") { 1000000L }
        val verified = wire.verify(token, "test-call-1")
        assertNotNull(verified)
        assertEquals("kitchen", verified!!.getString("from"))
        assertNull("single-use token", wire.verify(token, "test-call-1"))
    }

    @Test
    fun refusesWrongKeyCallAndTampering() {
        val w = Wire("correct")
        val t = w.token("call", "phone")
        assertNull(Wire("wrong").verify(t, "call"))
        assertNull(Wire("correct").verify(t, "other"))
        assertNull(Wire("correct").verify(t + "x", "call"))
    }

    @Test
    fun expiryIsMillisecondsAndStrict() {
        val now = AtomicLong(1000000)
        val w = Wire("key", now::get)
        val t = w.token("call", "phone")
        now.addAndGet(60000)
        assertNull(w.verify(t, "call"))
    }

    @Test
    fun rejectsUnboundedExpiryAndMalformedData() {
        val w = Wire("key") { 1000000L }
        assertNull(w.verify(kioskToken("{\"intercom\":\"c\",\"from\":\"f\",\"exp\":2000000}", "key"), "c"))
        assertNull(w.verify("a.b.c", "c"))
        assertNull(w.verify(null, "c"))
        assertNull(Wire("").verify(Wire("").token("c", "f"), "c"))
    }

    @Test
    fun publicKeyFingerprintMatchesSha256() {
        assertEquals("ba7816bf", Wire.fingerprint("abc"))
        assertEquals("", Wire.fingerprint(""))
    }

    @Test
    fun callIdsCannotEscapeRoute() {
        assertTrue(Wire.validCallId("m1-0_ab"))
        assertFalse(Wire.validCallId("../identity"))
        assertFalse(Wire.validCallId("a?token=x"))
        assertFalse(Wire.validCallId(""))
    }

    @Test
    fun audioFrameIsEightyMilliseconds() {
        assertEquals(80, Wire.FRAME_BYTES * 1000 / (Wire.RATE * 2))
    }
}
