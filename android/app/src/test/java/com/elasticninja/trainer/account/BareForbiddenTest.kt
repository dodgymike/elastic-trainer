package com.elasticninja.trainer.account

import java.io.File
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** ET-99: a 403 with no JSON error code (the CDN's per-address limit) is a 429 with no Retry-After on every call. */
class BareForbiddenTest {
    private companion object {
        const val T = 1_767_000_000_000L
        val bare = listOf("", "<html><body>403 Forbidden</body></html>", "{}", "{\"message\":\"x\"}", "{\"error\":null}", "{\"error\":\"\"}",
            "{\"error\":5}")
        val limited = AccountOutcome.RateLimited(null, network = true)
    }

    private val http = FakeTransport()
    private val events = RecordingEvents()
    private val store = MemoryStore()
    private val pending = LogoutRetryTest.MemoryPending()
    private val jobs = LogoutRetryTest.Jobs()
    private var now = T

    private fun TestScope.retry() = LogoutRetry(pending, AuthApi(http, { now }), jobs, { now }, io = UnconfinedTestDispatcher(testScheduler))

    private fun TestScope.session(retry: LogoutRetry = retry()) =
        AccountSession(AuthApi(http, { now }), store, events, { now }, io = UnconfinedTestDispatcher(testScheduler), pendingLogouts = retry)

    private suspend fun TestScope.signedIn(retry: LogoutRetry = retry()): AccountSession {
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        val s = session(retry)
        assertEquals(AccountOutcome.Done, s.signIn { "google-id-token" })
        jobs.seen.clear()
        events.seen.clear()
        return s
    }

    @Test fun signOutWithABare403SignsOutHereAndKeepsTheLogoutQueued() = runTest {
        for (body in bare) {
            pending.saved = emptyList(); store.saved = null; jobs.seen.clear()
            val s = signedIn()
            http.reply("POST", "/v1/auth/logout", 403, body)
            assertEquals("body=$body", AccountOutcome.Done, s.signOut())
            assertNull(store.saved)
            assertEquals(AccountState.SignedOut, s.state.value)
            assertEquals("body=$body", listOf(PendingLogout("r1", T)), pending.saved)
            assertEquals(listOf("schedule ${LogoutRetry.BASE_DELAY_MS}"), jobs.seen) // no Retry-After: the default wait
        }
    }

    @Test fun signOutWith403AndAJsonCodeIsFinalAndQueuesNothing() = runTest {
        for (body in listOf("{\"error\":\"forbidden\",\"message\":\"x\"}", "{\"error\":\"Forbidden\"}")) {
            pending.saved = emptyList(); store.saved = null
            val s = signedIn()
            http.reply("POST", "/v1/auth/logout", 403, body)
            assertEquals(AccountOutcome.Done, s.signOut())
            assertEquals("body=$body", emptyList<PendingLogout>(), pending.saved)
            assertTrue(jobs.seen.isEmpty())
        }
    }

    @Test fun theRetryJobKeepsTheTokenOnABare403ThenDropsItOnSuccess() = runTest {
        for (body in bare) {
            pending.saved = listOf(PendingLogout("r-old", T)); jobs.seen.clear()
            val r = retry()
            http.reply("POST", "/v1/auth/logout", 403, body)
            assertFalse("body=$body", r.runOnce())
            assertEquals(listOf(PendingLogout("r-old", T, attempts = 1)), pending.saved)
            assertEquals(listOf("schedule ${LogoutRetry.BASE_DELAY_MS shl 1}"), jobs.seen)
            http.reply("POST", "/v1/auth/logout", 204)
            assertTrue(r.runOnce())
            assertEquals(emptyList<PendingLogout>(), pending.saved)
        }
    }

    @Test fun theRetryJobStillDropsTheTokenOnA403WithACode() = runTest {
        pending.saved = listOf(PendingLogout("r-old", T))
        http.reply("POST", "/v1/auth/logout", 403, "{\"error\":\"forbidden\"}")
        assertTrue(retry().runOnce())
        assertEquals(emptyList<PendingLogout>(), pending.saved)
        assertTrue(jobs.seen.isEmpty())
    }

    @Test fun refreshWithABare403NeverSignsOut() = runTest {
        for (body in bare) {
            val s = signedIn()
            now += 900_000
            http.reply("POST", "/v1/auth/refresh", 403, body)
            assertEquals("body=$body", TokenResult.Unavailable(limited), s.accessToken())
            assertEquals(StoredAccount("u1", "r1"), store.saved)
            assertEquals(AccountState.SignedIn("u1"), s.state.value)
            assertTrue(events.seen.isEmpty())
            assertTrue(pending.saved.isEmpty())
            store.saved = null
        }
    }

    @Test fun refreshWith403AndACodeStaysAFailure() = runTest {
        val s = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 403, "{\"error\":\"forbidden\"}")
        assertEquals(TokenResult.Unavailable(AccountOutcome.Failed(403)), s.accessToken())
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertTrue(events.seen.isEmpty())
    }

    @Test fun authorizedAndDeleteAccountTreatABare403AsTheLimitAndKeepTheSession() = runTest {
        for (body in bare) {
            val s = signedIn()
            http.reply("DELETE", "/v1/me", 403, body)
            assertEquals("body=$body", ApiResult.RateLimited(null, network = true), s.authorized { AuthApi(http, { now }).deleteMe(it) })
            http.reply("DELETE", "/v1/me", 403, body)
            assertEquals(limited, s.deleteAccount())
            assertEquals(StoredAccount("u1", "r1"), store.saved)
            assertEquals(AccountState.SignedIn("u1"), s.state.value)
            assertTrue(events.seen.isEmpty())
            store.saved = null
        }
    }

    @Test fun deleteWith403AndACodeIsStillAFailure() = runTest {
        val s = signedIn()
        http.reply("DELETE", "/v1/me", 403, "{\"error\":\"forbidden\"}")
        assertEquals(AccountOutcome.Failed(403), s.deleteAccount())
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
    }

    @Test fun aBare403IsNotARetryAfterAndOtherStatusesAreNotTheLimit() {
        assertTrue(AuthApi.cdnLimited(403, null))
        assertTrue(AuthApi.cdnLimited(403, ""))
        assertTrue(AuthApi.cdnLimited(403, " "))
        assertFalse(AuthApi.cdnLimited(403, "forbidden"))
        assertFalse(AuthApi.cdnLimited(403, "Forbidden")) // any non-blank string is a code, as on the website
        for (code in listOf(400, 401, 404, 500, 502)) assertFalse(AuthApi.cdnLimited(code, null))
    }

    // The text the user sees: read the resource file, since unit tests have no Android resources.
    private fun strings(): Map<String, String> {
        val xml = File("src/main/res/values/account_strings.xml").readText()
        return Regex("<string name=\"([a-z_0-9]+)\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2].replace("\\'", "'") }
    }

    @Test fun theNetworkLimitMessageIsTheAgreedText() {
        val s = strings()
        assertEquals("Too many requests from this network. Wait a few minutes, then try again.", s["account_network_limited"])
        assertNull(s["account_sign_in_limited"])
    }

    @Test fun theServerHelpTextHasTheNewPrivacyPhraseAndNotTheOldOne() {
        val help = strings()["account_help_server"]!!
        assertTrue(help.contains("It also uses your internet address briefly to limit how many requests one address can make. We don't store it."))
        assertFalse(help.contains("repeated sign-in attempts"))
    }
}
