package com.example.wifip2pchat

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Thrown when an incoming socket text line exceeds the maximum permitted byte length
 * (protecting against memory exhaustion from malformed AVATAR/FILE/envelope lines).
 */
class LineTooLongException(message: String) : IOException(message)

object LineReaderUtil {

    const val DEFAULT_MAX_LINE_BYTES = 1_048_576 // 1 MB

    /**
     * Reads one UTF-8 line terminated by `\n` (stripping trailing `\r`) without allocating
     * more than [maxBytes]. Throws [LineTooLongException] if a line exceeds [maxBytes].
     * Returns `null` on clean EOF before any bytes are read.
     */
    @Throws(IOException::class)
    fun readLineBounded(input: InputStream, maxBytes: Int = DEFAULT_MAX_LINE_BYTES): String? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        val buffer = ByteArrayOutputStream(256)
        var sawAnyByte = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (!sawAnyByte) null else buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
            }
            sawAnyByte = true
            if (b == '\n'.code) {
                return buffer.toString(Charsets.UTF_8.name()).trimEnd('\r')
            }
            if (buffer.size() >= maxBytes) {
                throw LineTooLongException("Incoming socket line exceeded $maxBytes bytes")
            }
            buffer.write(b)
        }
    }
}
