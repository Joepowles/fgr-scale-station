package com.falcongreenresources.scalephone

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads the PC's /live stream: multipart/x-mixed-replace, each part a JPEG
 * with its Content-Length (phones.rs `live`).
 */
class MjpegReader(input: InputStream) {
    private val input = BufferedInputStream(input, 64 * 1024)

    /** The next picture, or null at the end of the stream. */
    fun next(): ByteArray? {
        var length = -1
        // Headers: the boundary, then Content-Type and Content-Length, then a blank line.
        var sawHeader = false
        while (true) {
            val line = readLine() ?: return null
            if (line.isEmpty()) {
                if (sawHeader) break else continue
            }
            sawHeader = true
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                length = line.substring(colon + 1).trim().toIntOrNull() ?: -1
            }
        }
        if (length < 0 || length > MAX_PICTURE) return null
        val picture = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(picture, read, length - read)
            if (n < 0) return null
            read += n
        }
        return picture
    }

    private fun readLine(): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString(Charsets.US_ASCII.name())
            if (b == '\n'.code) return out.toString(Charsets.US_ASCII.name()).trimEnd('\r')
            if (out.size() > 1024) return null
            out.write(b)
        }
    }

    companion object {
        const val MAX_PICTURE = 8 * 1024 * 1024
    }
}
