package com.elasticninja.trainer.account

import java.net.SocketTimeoutException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AuthApiTest {
    private val http = FakeTransport()
    private val now = 1_767_000_000_000L
    private val api = AuthApi(http, { now })

    @Test fun nonceIsParsedAndUnknownFieldsIgnored() = runTest {
        http.reply("POST", "/v1/auth/nonce", 200, "{\"nonce\":\"abc\",\"expiresIn\":600,\"extra\":1}")
        assertEquals(ApiResult.Ok(Nonce("abc", 600)), api.nonce())
        assertNull(http.requests.single().body)
    }

    @Test fun googleSendsOnlyTheIdToken() = runTest {
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1", extra = ",\"email\":\"x@example.com\""))
        val r = api.google("id-token")
        assertEquals(ApiResult.Ok(TokenPair("a1", 900, "r1", "u1")), r)
        assertEquals("{\"idToken\":\"id-token\"}", http.requests.single().body)
        assertNull(http.requests.single().bearer)
    }

    @Test fun signInReplyWithoutUserIdIsABadReply() = runTest {
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1", userId = null))
        assertEquals(ApiResult.Failed(200, AuthApi.BAD_REPLY), api.google("t"))
    }

    @Test fun refreshReplyMayLeaveOutTheUserId() = runTest {
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2", userId = null))
        assertEquals(ApiResult.Ok(TokenPair("a2", 900, "r2", null)), api.refresh("r1"))
        assertEquals("{\"refreshToken\":\"r1\"}", http.requests.single().body)
    }

    @Test fun malformedOrInvalidSuccessBodiesAreBadReplies() = runTest {
        http.reply("POST", "/v1/auth/refresh", 200, "not json")
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a 2", "r2"))
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2", expiresIn = 0))
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2", userId = "bad id!"))
        repeat(4) { assertEquals(ApiResult.Failed(200, AuthApi.BAD_REPLY), api.refresh("r1")) }
    }

    @Test fun errorShapeIsParsed() = runTest {
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"invalid_token\",\"message\":\"Sign in again\"}")
        assertEquals(ApiResult.Failed(401, "invalid_token", "Sign in again"), api.refresh("r1"))
    }

    @Test fun errorWithoutTheShapeKeepsTheStatus() = runTest {
        http.reply("POST", "/v1/auth/refresh", 502, "<html>bad gateway</html>")
        assertEquals(ApiResult.Failed(502), api.refresh("r1"))
    }

    @Test fun rateLimitReadsRetryAfterSecondsOrDate() = runTest {
        http.reply("POST", "/v1/auth/nonce", 429, "{\"error\":\"rate_limited\"}", retryAfter = "120")
        http.reply("POST", "/v1/auth/nonce", 429, "", retryAfter = "Mon, 29 Dec 2025 09:21:40 GMT")
        http.reply("POST", "/v1/auth/nonce", 429, "")
        http.reply("POST", "/v1/auth/nonce", 429, "", retryAfter = "soon")
        assertEquals(ApiResult.RateLimited(120_000), api.nonce())
        assertEquals(ApiResult.RateLimited(100_000), api.nonce()) // now is 09:20:00 that day
        assertEquals(ApiResult.RateLimited(null), api.nonce())
        assertEquals(ApiResult.RateLimited(null), api.nonce())
    }

    /** API Gateway can answer throttling, oversize and 5xx with no JSON body and no Retry-After (section 6). */
    @Test fun gatewayErrorsWithoutABodyAreDecidedByStatus() = runTest {
        http.reply("POST", "/v1/auth/refresh", 429, "")
        http.reply("POST", "/v1/auth/refresh", 413, "")
        http.reply("POST", "/v1/auth/refresh", 503, "")
        http.reply("POST", "/v1/auth/refresh", 405, "")
        http.reply("POST", "/v1/auth/refresh", 400, "{\"message\":\"Invalid request body\"}")
        assertEquals(ApiResult.RateLimited(null), api.refresh("r1"))
        assertEquals(ApiResult.Failed(413), api.refresh("r1"))
        assertEquals(ApiResult.Failed(503), api.refresh("r1"))
        assertEquals(ApiResult.Failed(405), api.refresh("r1"))
        assertEquals(ApiResult.Failed(400, null, "Invalid request body"), api.refresh("r1"))
    }

    @Test fun a503CarriesItsRetryAfter() = runTest {
        http.reply("POST", "/v1/auth/nonce", 503, "", retryAfter = "5")
        assertEquals(ApiResult.Failed(503, retryAfterMs = 5_000), api.nonce())
    }

    @Test fun empty204IsOk() = runTest {
        http.reply("POST", "/v1/auth/logout", 204, "")
        http.reply("DELETE", "/v1/me", 204, "")
        assertEquals(ApiResult.Ok(Unit), api.logout("r1"))
        assertEquals(ApiResult.Ok(Unit), api.deleteMe("a1"))
    }

    @Test fun retryAfterIsCappedAndNeverNegative() {
        assertEquals(86_400_000L, AuthApi.retryAfterMs("999999999", now))
        assertNull(AuthApi.retryAfterMs("-5", now))
        assertEquals(0L, AuthApi.retryAfterMs("Thu, 01 Jan 1970 00:00:00 GMT", now))
    }

    @Test fun noReplyKeepsOnlyTheExceptionType() = runTest {
        http.on("POST", "/v1/auth/nonce") { throw SocketTimeoutException("secret detail") }
        assertEquals(ApiResult.NoReply("SocketTimeoutException"), api.nonce())
    }

    @Test fun logoutAndDeleteAre204s() = runTest {
        http.reply("POST", "/v1/auth/logout", 204)
        http.reply("DELETE", "/v1/me", 204)
        assertEquals(ApiResult.Ok(Unit), api.logout("r1"))
        assertEquals(ApiResult.Ok(Unit), api.deleteMe("a1"))
        assertEquals("a1", http.requests.last().bearer)
        assertNull(http.requests.last().body)
    }

    @Test fun requestsAndRepliesNeverPrintTokensOrBodies() {
        val text = HttpRequest("POST", "/v1/auth/refresh", "{\"refreshToken\":\"r-secret\"}", bearer = "a-secret").toString() +
            HttpResponse(200, pairJson("a-secret", "r-secret")).toString() + TokenPair("a-secret", 900, "r-secret", "u1") +
            StoredAccount("u1", "r-secret")
        assertFalse(text, text.contains("secret"))
    }
}
