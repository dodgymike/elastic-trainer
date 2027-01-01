package com.elasticninja.trainer.account

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One HTTP exchange. [body] is JSON or null; [bearer] is the access token for authorised calls. */
data class HttpRequest(val method: String, val path: String, val body: String? = null, val bearer: String? = null) {
    // Never print tokens or bodies (docs/backend-api.md section 3).
    override fun toString() = "HttpRequest($method $path)"
}

/** [retryAfter] and [date] are the raw Retry-After and Date headers, if any. */
data class HttpResponse(val code: Int, val body: String, val retryAfter: String? = null, val date: String? = null) {
    override fun toString() = "HttpResponse($code)"
}

/** The network seam: tests replace it with a scripted fake. Throws IOException when no reply arrives. */
fun interface HttpTransport {
    suspend fun send(request: HttpRequest): HttpResponse
}

/**
 * HttpURLConnection against [baseUrl] (D30: no extra HTTP library). No caching, no redirects, bodies capped.
 * [userAgent] replaces the platform default, which names the device model and build.
 */
class UrlConnectionTransport(
    private val baseUrl: String,
    private val userAgent: String,
    /** A longer reply throws, so it counts as no reply. */
    private val maxBody: Int = MAX_BODY,
) : HttpTransport {
    override suspend fun send(request: HttpRequest): HttpResponse = withContext(Dispatchers.IO) {
        val conn = URL(baseUrl + request.path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = request.method
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept", "application/json")
            request.bearer?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            if (request.body != null) {
                val bytes = request.body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            HttpResponse(code, stream?.use { readCapped(it, maxBody) } ?: "", conn.getHeaderField("Retry-After"), conn.getHeaderField("Date"))
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val TIMEOUT_MS = 20_000
        const val MAX_BODY = 64 * 1024

        /** The only client description the server sees. */
        fun userAgent(versionName: String?) = "elastic-trainer/" + (versionName?.filter { it.isLetterOrDigit() || it in ".-_" }?.take(32) ?: "0")

        fun readCapped(input: InputStream, max: Int = MAX_BODY): String {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > max) throw IOException("Reply too large")
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
