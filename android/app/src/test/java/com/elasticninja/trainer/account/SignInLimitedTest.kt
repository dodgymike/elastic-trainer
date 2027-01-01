package com.elasticninja.trainer.account

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** ET-92, ET-99: a 403 that is not the backend's JSON error is the CDN's per-address limit, handled as a 429. */
class SignInLimitedTest {
    private var http = FakeTransport()
    private var events = RecordingEvents()
    private var store = MemoryStore()

    private fun reset() { http = FakeTransport(); events = RecordingEvents(); store = MemoryStore() }
    private var now = 1_000_000L
    private val html = "<html><body>403 Forbidden</body></html>"
    private val json403 = "{\"error\":\"forbidden\",\"message\":\"x\"}"
    private val limited = AccountOutcome.RateLimited(null, network = true)

    private fun TestScope.session() =
        AccountSession(AuthApi(http, { now }), store, events, { now }, io = UnconfinedTestDispatcher(testScheduler))

    /** Runs sign-in with [code]/[body] on the nonce route (google = false) or the google route. */
    private suspend fun TestScope.signIn(google: Boolean, code: Int, body: String): Pair<AccountSession, AccountOutcome> {
        if (google) {
            http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
            http.reply("POST", "/v1/auth/google", code, body)
        } else {
            http.reply("POST", "/v1/auth/nonce", code, body)
        }
        val s = session()
        return s to s.signIn { "google-id-token" }
    }

    // The upload queue is untouched: AccountSession has no outbox dependency, so sign-in never reaches it.
    private fun assertNothingKept(s: AccountSession, google: Boolean) {
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertTrue(events.seen.isEmpty())
        val expected = if (google) listOf("/v1/auth/nonce", "/v1/auth/google") else listOf("/v1/auth/nonce")
        assertEquals(expected, http.requests.map { it.path })
    }

    @Test fun htmlAndEmptyBody403SaySignInLimitedOnBothEndpoints() = runTest {
        for (google in listOf(false, true)) for (body in listOf(html, "")) {
            reset()
            val (s, out) = signIn(google, 403, body)
            assertEquals("google=$google body=$body", limited, out)
            assertNothingKept(s, google)
        }
    }

    @Test fun nonceLimitDoesNotCallGoogleOrLogout() = runTest {
        val (s, out) = signIn(false, 403, html)
        assertEquals(limited, out)
        assertEquals(0, http.count("/v1/auth/google"))
        assertEquals(0, http.count("/v1/auth/logout"))
        assertNothingKept(s, false)
    }

    @Test fun googleLimitSendsNoLogoutAndKeepsNothing() = runTest {
        val (s, out) = signIn(true, 403, html)
        assertEquals(limited, out)
        assertEquals(0, http.count("/v1/auth/logout"))
        assertNothingKept(s, true)
    }

    @Test fun jsonErrorBody403IsStillFailed403() = runTest {
        for (google in listOf(false, true)) {
            reset()
            val (s, out) = signIn(google, 403, json403)
            assertEquals(AccountOutcome.Failed(403), out)
            assertNothingKept(s, google)
        }
    }

    @Test fun jsonBodiesWithoutAnErrorCodeAre403SignInLimited() = runTest {
        for (google in listOf(false, true)) for (body in listOf("{}", "{\"message\":\"x\"}", "{\"error\":null}")) {
            reset()
            val (s, out) = signIn(google, 403, body)
            assertEquals("google=$google body=$body", limited, out)
            assertNothingKept(s, google)
        }
    }

    @Test fun blankErrorCodeIsTheLimitButAnyOtherStringIsACode() = runTest {
        // One rule (ET-99): missing, null, non-string or blank `error` is no code.
        for (google in listOf(false, true)) {
            for (body in listOf("{\"error\":\"\"}", "{\"error\":\"  \"}", "{\"error\":5}")) {
                reset()
                val (s, out) = signIn(google, 403, body)
                assertEquals("google=$google body=$body", limited, out)
                assertNothingKept(s, google)
            }
            reset()
            val (s, out) = signIn(google, 403, "{\"error\":\"Forbidden\"}")
            assertEquals("google=$google", AccountOutcome.Failed(403), out)
            assertNothingKept(s, google)
        }
    }

    @Test fun otherStatusesKeepTheirMeaningOnBothEndpoints() = runTest {
        for (google in listOf(false, true)) {
            val cases = listOf<Pair<Int, (AccountOutcome) -> Boolean>>(
                400 to { it == AccountOutcome.Failed(400) },
                401 to { it == AccountOutcome.Failed(401) },
                404 to { it == AccountOutcome.Failed(404) },
                429 to { it == AccountOutcome.RateLimited(null) },
                500 to { it == AccountOutcome.Failed(500) },
                503 to { it is AccountOutcome.ServerWaking },
            )
            for ((code, ok) in cases) {
                reset()
                val (_, out) = signIn(google, code, html)
                assertTrue("google=$google code=$code got $out", ok(out))
                assertNotEquals(limited, out)
            }
        }
    }

    @Test fun refreshWithHtml403IsUnavailableRateLimitedAndStaysSignedIn() = runTest {
        store.saved = StoredAccount("u1", "r1")
        http.reply("POST", "/v1/auth/refresh", 403, html)
        val s = session()
        assertEquals(TokenResult.Unavailable(limited), s.accessToken())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertTrue(events.seen.isEmpty())
    }
}
