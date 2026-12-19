package com.techhelperz.thvision

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/** Small HTTP helper (no extra dependencies). Call from a background thread. */
object Net {

    private fun connect(url: String): HttpURLConnection {
        var current = url.trim()
        repeat(6) {
            val conn = URL(current).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "THVision/1.0 (Android)")
            conn.setRequestProperty("Accept-Encoding", "gzip")
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect without location")
                current = URL(URL(current), location).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                throw IOException("HTTP $code")
            }
        }
        throw IOException("Too many redirects")
    }

    /** Opens a stream, transparently handling gzip (many EPG feeds are .gz). */
    fun openStream(url: String): InputStream {
        val conn = connect(url)
        val raw = conn.inputStream
        val encoding = conn.contentEncoding?.lowercase() ?: ""
        if (encoding.contains("gzip")) return GZIPInputStream(raw)
        // Sniff the gzip magic bytes in case the server does not declare it.
        val pushback = PushbackInputStream(raw, 2)
        val magic = ByteArray(2)
        val read = pushback.read(magic)
        if (read == 2) pushback.unread(magic)
        return if (read == 2 &&
            magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte()
        ) {
            GZIPInputStream(pushback)
        } else {
            pushback
        }
    }

    /** Reads a text response with a hard size cap so a bad URL cannot OOM us. */
    fun getText(url: String, maxBytes: Int = 64 * 1024 * 1024): String {
        openStream(url).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                if (out.size() > maxBytes) throw IOException("Response too large")
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
