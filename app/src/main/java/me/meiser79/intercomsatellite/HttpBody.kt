package me.meiser79.intercomsatellite

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** NanoHTTPD does not decode chunked request bodies. Consume one bounded JSON body. */
internal object HttpBody {
    const val LIMIT = 65536

    class Invalid(val code: Int) : IOException()

    fun read(input: InputStream, headers: Map<String, String?>): String {
        val transfer = headers["transfer-encoding"]
        val length = headers["content-length"]
        val out = ByteArrayOutputStream()
        if (transfer != null) {
            if (length != null || !transfer.trim().equals("chunked", ignoreCase = true))
                throw Invalid(400)
            repeat(1024) {
                val sizeText = line(input).split(";", limit = 2)[0]
                if (!sizeText.matches(Regex("[0-9a-fA-F]{1,8}"))) throw Invalid(400)
                val size = sizeText.toLong(16)
                if (size > LIMIT - out.size()) throw Invalid(413)
                if (size == 0L) {
                    var trailers = 0
                    do {
                        val trailer = line(input)
                        trailers += trailer.length + 2
                        if (trailers > 8192) throw Invalid(413)
                    } while (trailer.isNotEmpty())
                    return out.toString(Charsets.UTF_8.name())
                }
                copy(input, out, size.toInt())
                if (input.read() != '\r'.code || input.read() != '\n'.code) throw Invalid(400)
            }
            throw Invalid(413)
        }
        if (length == null || !length.matches(Regex("[0-9]{1,10}"))) throw Invalid(400)
        val size = length.toLong()
        if (size > LIMIT) throw Invalid(413)
        copy(input, out, size.toInt())
        return out.toString(Charsets.UTF_8.name())
    }

    private fun line(input: InputStream): String {
        val b = StringBuilder()
        while (b.length < 1024) {
            val c = input.read()
            if (c < 0) throw Invalid(400)
            if (c == '\r'.code) {
                if (input.read() != '\n'.code) throw Invalid(400)
                return b.toString()
            }
            if (c == '\n'.code) throw Invalid(400)
            b.append(c.toChar())
        }
        throw Invalid(413)
    }

    private fun copy(input: InputStream, out: ByteArrayOutputStream, length: Int) {
        var left = length
        val buffer = ByteArray(minOf(4096, maxOf(1, left)))
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size))
            if (n < 0) throw Invalid(400)
            if (n == 0) continue
            out.write(buffer, 0, n)
            left -= n
        }
    }
}
