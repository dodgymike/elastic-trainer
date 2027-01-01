package com.elasticninja.trainer.account

import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The real HttpURLConnection transport against a tiny local HTTP/1.1 server: headers, bodies, status handling. */
class TransportTest {
    private class Seen(val requestLine: String, val headers: Map<String, String>, val body: String)

    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    private val seen = CopyOnWriteArrayList<Seen>()
    private val base get() = "http://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                socket.use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    fun line(): String {
                        val b = StringBuilder()
                        while (true) {
                            val c = input.read()
                            if (c < 0 || c == '\n'.code) break
                            if (c != '\r'.code) b.append(c.toChar())
                        }
                        return b.toString()
                    }
                    val requestLine = line()
                    val headers = generateSequence { line().takeIf { it.isNotEmpty() } }
                        .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                    val len = headers["content-length"]?.toInt() ?: 0
                    val body = ByteArray(len).also { var o = 0; while (o < len) o += input.read(it, o, len - o) }
                    seen += Seen(requestLine, headers, body.toString(Charsets.UTF_8))
                    val reply = when {
                        requestLine.contains("/v1/me") -> "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                        requestLine.contains("/dated") -> "HTTP/1.1 400 Bad Request\r\nDate: Wed, 21 Oct 2015 07:28:00 GMT\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        requestLine.contains("/slow") -> "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 7\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else -> "{\"nonce\":\"n\",\"expiresIn\":600}".let {
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${it.length}\r\nConnection: close\r\n\r\n$it"
                        }
                    }
                    s.getOutputStream().apply { write(reply.toByteArray()); flush() }
                }
            }
        }
    }

    @After fun stop() = server.close()

    @Test fun sendsOnlyTheFixedUserAgent() = runBlocking {
        val t = UrlConnectionTransport(base, UrlConnectionTransport.userAgent("0.2.123"))
        val r = t.send(HttpRequest("POST", "/v1/auth/refresh", "{\"refreshToken\":\"r\"}"))
        assertEquals(200, r.code)
        val s = seen.single()
        assertEquals("elastic-trainer/0.2.123", s.headers["user-agent"])
        assertEquals("{\"refreshToken\":\"r\"}", s.body)
        assertTrue(s.headers["content-type"]!!.startsWith("application/json"))
        assertNull(s.headers["authorization"])
    }

    @Test fun empty204AndBodylessErrorsWithRetryAfter() = runBlocking {
        val t = UrlConnectionTransport(base, UrlConnectionTransport.userAgent("1"))
        assertEquals(HttpResponse(204, ""), t.send(HttpRequest("DELETE", "/v1/me", bearer = "a1")))
        assertEquals("Bearer a1", seen.last().headers["authorization"])
        assertTrue(seen.last().requestLine.startsWith("DELETE "))
        assertEquals("elastic-trainer/1", seen.last().headers["user-agent"])
        assertEquals(HttpResponse(429, "", "7"), t.send(HttpRequest("POST", "/slow")))
    }

    @Test fun theDateHeaderIsKeptOnTheResponse() = runBlocking {
        val t = UrlConnectionTransport(base, UrlConnectionTransport.userAgent("1"))
        val r = t.send(HttpRequest("POST", "/dated"))
        assertEquals(400, r.code)
        assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", r.date)
    }

    @Test fun userAgentKeepsOnlyVersionCharacters() {
        assertEquals("elastic-trainer/0.2-debug", UrlConnectionTransport.userAgent("0.2-debug"))
        assertEquals("elastic-trainer/0", UrlConnectionTransport.userAgent(null))
        assertEquals("elastic-trainer/12Pixel", UrlConnectionTransport.userAgent("1 2 (Pixel)"))
    }
}
