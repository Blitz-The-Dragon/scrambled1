package io.github.blitzthedragon.bustracker.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

class HttpStatusException(val code: Int) : IOException("HTTP $code")

/** Plain HttpURLConnection GET with redirects across http/https and a size cap. */
object Http {

    @Volatile
    var userAgent: String = "BusTracker/1.0"

    private const val MAX_REDIRECTS = 5

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = 64 * 1024 * 1024,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
    ): ByteArray {
        var current = url
        repeat(MAX_REDIRECTS + 1) {
            val connection = URL(current).openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.setRequestProperty("User-Agent", userAgent)
                connection.setRequestProperty("Accept", "*/*")
                for ((name, value) in headers) connection.setRequestProperty(name, value)

                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: throw HttpStatusException(code)
                    current = URL(URL(current), location).toString()
                    return@repeat
                }
                if (code !in 200..299) throw HttpStatusException(code)

                val raw = connection.inputStream
                val stream = if ("gzip".equals(connection.contentEncoding, ignoreCase = true)) GZIPInputStream(raw) else raw
                return stream.use { readLimited(it, maxBytes) }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }

    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(64 * 1024)
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw IOException("Response too large")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }
}
