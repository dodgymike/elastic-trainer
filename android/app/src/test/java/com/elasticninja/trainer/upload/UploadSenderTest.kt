package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.UrlConnectionTransport
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The real results sender over HttpURLConnection against a tiny local HTTP/1.1 server (D34). Synthetic data only. */
class UploadSenderTest {
    private class Seen(val requestLine: String, val headers: Map<String, String>, val body: String)

    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    private val seen = CopyOnWriteArrayList<Seen>()
    @Volatile private var reply: () -> ByteArray = { response(200, "{}") }
    private val now = 1_767_000_000_000L

    private fun response(code: Int, body: String, vararg headers: String): ByteArray = response(code, body.toByteArray(), *headers)
    private fun response(code: Int, body: ByteArray, vararg headers: String): ByteArray {
        val head = "HTTP/1.1 $code X\r\n" + headers.joinToString("") { "$it\r\n" } +
            "Content-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        return head.toByteArray() + body
    }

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
                    runCatching { s.getOutputStream().apply { write(reply()); flush() } }
                }
            }
        }
    }

    @After fun stop() = server.close()

    private val sender = HttpUploadSender(
        UrlConnectionTransport("http://127.0.0.1:${server.localPort}", UrlConnectionTransport.userAgent("0.2.9"), ResultsReply.MAX_BODY_CHARS),
        { now },
    )

    private val body = "{\"results\":[{\"resultId\":\"r-demo\"}]}"

    @Test fun postsResultsWithBearerAndOnlyTheFixedUserAgent() = runBlocking {
        reply = { response(200, "{\"accepted\":[\"r-demo\"],\"duplicate\":[],\"rejected\":[]}") }
        val r = sender.send(body, "token-demo")
        assertEquals(200, r.status)
        assertEquals("{\"accepted\":[\"r-demo\"],\"duplicate\":[],\"rejected\":[]}", r.body)
        assertNull(r.retryAfterSeconds)
        val s = seen.single()
        assertEquals("POST /v1/results HTTP/1.1", s.requestLine)
        assertEquals("Bearer token-demo", s.headers["authorization"])
        assertEquals("elastic-trainer/0.2.9", s.headers["user-agent"])
        assertTrue(s.headers["content-type"]!!.startsWith("application/json"))
        assertEquals(body, s.body)
    }

    @Test fun retryAfterInSecondsOrAsADateRoundedUp() = runBlocking {
        reply = { response(429, "", "Retry-After: 7") }
        assertEquals(UploadHttpReply(429, null, 7), sender.send(body, "t"))
        val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now + 90_500).atOffset(ZoneOffset.UTC))
        reply = { response(503, "", "Retry-After: $date") }
        val r = sender.send(body, "t")
        assertEquals(503, r.status)
        assertTrue(r.retryAfterSeconds in 90L..91L) // the header has whole seconds; never sooner than it says
        reply = { response(503, "") }
        assertNull(sender.send(body, "t").retryAfterSeconds)
        reply = { response(429, "", "Retry-After: soon") }
        assertNull(sender.send(body, "t").retryAfterSeconds)
    }

    @Test fun aReplyOverAboutOneMegabyteCountsAsNoReply() = runBlocking {
        val max = ResultsReply.MAX_BODY_CHARS
        reply = { response(200, ByteArray(max) { 'x'.code.toByte() }) }
        assertEquals(max, sender.send(body, "t").body!!.length)
        reply = { response(200, ByteArray(max + 1) { 'x'.code.toByte() }) }
        val e = assertThrows(IOException::class.java) { runBlocking { sender.send(body, "t") } }
        assertFalse(e.message.orEmpty().contains("x".repeat(16)))
    }

    @Test fun nothingPrintableCarriesTheBodyOrToken() = runBlocking {
        reply = { response(400, "{\"error\":\"invalid_request\",\"message\":\"secret-detail\"}") }
        val r = sender.send(body, "token-demo")
        assertEquals(400, r.status)
        assertEquals("UploadHttpReply(status=400)", r.toString())
        assertFalse(AccountToken("u1", "token-demo").toString().contains("token-demo"))
    }
}
