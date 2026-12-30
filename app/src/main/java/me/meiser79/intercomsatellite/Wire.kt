package me.meiser79.intercomsatellite

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/** Independent implementation of the public Kiosk Satellite intercom wire format. */
class Wire(private val key: String, private val clock: () -> Long) {
    private val used = HashMap<String, Long>()

    constructor(key: String) : this(key, { System.currentTimeMillis() })

    private fun sign(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec("intercom:$key".toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getUrlEncoder().encodeToString(mac.doFinal(payload.toByteArray(Charsets.UTF_8)))
    }

    fun token(call: String, from: String): String =
        try {
            val payload =
                Base64.getUrlEncoder()
                    .encodeToString(
                        obj(
                                "intercom", call,
                                "from", from,
                                "n", UUID.randomUUID().toString(),
                                "exp", clock() + 60000,
                            )
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                    )
            payload + "." + sign(payload)
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }

    @Synchronized
    fun verify(token: String?, call: String): JSONObject? {
        try {
            if (key.isEmpty() || token == null || token.length > 8192) return null
            val p = token.split(".")
            if (p.size != 2 ||
                !MessageDigest.isEqual(
                    sign(p[0]).toByteArray(Charsets.US_ASCII),
                    p[1].toByteArray(Charsets.US_ASCII),
                )
            ) return null
            val j = JSONObject(String(Base64.getUrlDecoder().decode(p[0]), Charsets.UTF_8))
            val now = clock()
            val exp = j.getLong("exp")
            if (exp <= now ||
                exp > now + 90000 ||
                call != j.optString("intercom") ||
                j.optString("from").isEmpty()
            ) return null
            used.entries.removeIf { it.value < now }
            if (used.containsKey(token) || used.size > 4096) return null
            used[token] = exp
            return j
        } catch (e: Exception) {
            return null
        }
    }

    companion object {
        const val RATE = 16000

        /** What a baby monitor's token names instead of a call. */
        const val MONITOR = "babymonitor"
        const val FRAME_BYTES = 2560

        fun obj(vararg pairs: Any?): JSONObject {
            val j = JSONObject()
            try {
                for (i in pairs.indices step 2) j.put(pairs[i].toString(), pairs[i + 1])
            } catch (e: Exception) {
                throw IllegalArgumentException(e)
            }
            return j
        }

        fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 255) }

        fun fingerprint(key: String): String {
            if (key.isEmpty()) return ""
            return try {
                hex(MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)))
                    .substring(0, 8)
            } catch (e: Exception) {
                throw IllegalStateException(e)
            }
        }

        fun validCallId(id: String?): Boolean =
            id != null && id.matches(Regex("[A-Za-z0-9_-]{1,160}"))
    }
}
