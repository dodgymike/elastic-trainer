package com.elasticninja.trainer.account

import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AccountSessionTest {
    private val log = mutableListOf<String>()
    private val http = FakeTransport(log)
    private val events = RecordingEvents()
    private var now = 1_000_000L

    private fun TestScope.session(store: TokenStore) =
        AccountSession(AuthApi(http, { now }), store, events, { now }, io = UnconfinedTestDispatcher(testScheduler))

    /** Signed in as u1 with refresh token r1 and access token a1 (valid 900 s). */
    private suspend fun TestScope.signedIn(store: MemoryStore = MemoryStore(log)): Pair<AccountSession, MemoryStore> {
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        val s = session(store)
        assertEquals(AccountOutcome.Done, s.signIn { "google-id-token" })
        log.clear()
        return s to store
    }

    @Test fun signInBindsTheNonceAndKeepsOnlyUserIdAndRefreshToken() = runTest {
        val store = MemoryStore(log)
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        var askedWith: String? = null
        val s = session(store)
        assertEquals(AccountOutcome.Done, s.signIn { askedWith = it; "google-id-token" })
        assertEquals("n-1", askedWith)
        assertEquals("{\"idToken\":\"google-id-token\"}", http.requests.last().body)
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertEquals(listOf("signedIn u1"), events.seen)
        assertEquals(TokenResult.Token("a1"), s.accessToken()) // from memory, no refresh
        assertEquals(0, http.count("/v1/auth/refresh"))
    }

    @Test fun noEmailNameOrIdTokenReachesStorage() = runTest {
        val dir = Files.createTempDirectory("acct").toFile()
        try {
            val store = FileTokenStore(dir, IdentityCipher)
            // A made-up ID token whose payload carries an email, a name and a picture, as Google's does.
            val payload = "{\"sub\":\"g-123\",\"email\":\"demo.person@example.com\",\"name\":\"Demo Person\",\"picture\":\"https://x/p.png\"}"
            val idToken = "eyJhbGciOiJSUzI1NiJ9." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray()) + ".sig"
            http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
            http.reply("POST", "/v1/auth/google", 200,
                pairJson("a1", "r1", extra = ",\"email\":\"demo.person@example.com\",\"name\":\"Demo Person\""))
            val s = session(store)
            assertEquals(AccountOutcome.Done, s.signIn { idToken })
            val stored = dir.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() + "\n" +
                String(Base64.getDecoder().decode(it.readText().trim())) }
            listOf("demo.person", "example.com", "Demo Person", "picture", "g-123", idToken, "a1").forEach {
                assertFalse("stored $it", stored.contains(it))
            }
            assertTrue(stored.contains("\"refreshToken\":\"r1\""))
            assertEquals(StoredAccount("u1", "r1"), store.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun cancelledPickerSendsNothingToTheBackend() = runTest {
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        val s = session(MemoryStore(log))
        assertEquals(AccountOutcome.Cancelled, s.signIn { throw IdTokenException(IdTokenException.Kind.CANCELLED) })
        assertEquals(0, http.count("/v1/auth/google"))
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(emptyList<String>(), events.seen)
    }

    @Test fun noGoogleAccountAndSetupProblemsAreTold() = runTest {
        repeat(2) { http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON) }
        val s = session(MemoryStore(log))
        assertEquals(AccountOutcome.NoGoogleAccount, s.signIn { throw IdTokenException(IdTokenException.Kind.NO_ACCOUNT) })
        assertEquals(AccountOutcome.GoogleUnavailable, s.signIn { throw IdTokenException(IdTokenException.Kind.UNAVAILABLE) })
        assertEquals(0, http.count("/v1/auth/google"))
    }

    @Test fun lostSignInReplyRetriesWithANewNonce() = runTest {
        val store = MemoryStore(log)
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.lose("POST", "/v1/auth/google")
        val s = session(store)
        assertEquals(AccountOutcome.Offline, s.signIn { "t1" })
        assertNull(store.saved)
        http.reply("POST", "/v1/auth/nonce", 200, "{\"nonce\":\"n-2\",\"expiresIn\":600}")
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        var nonce = ""
        assertEquals(AccountOutcome.Done, s.signIn { nonce = it; "t2" })
        assertEquals("n-2", nonce)
        assertEquals(2, http.count("/v1/auth/nonce"))
    }

    @Test fun signInThatCannotBeSavedIsLoggedOutAndFails() = runTest {
        val store = MemoryStore(log).apply { failSaves = true }
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        http.reply("POST", "/v1/auth/logout", 204)
        val s = session(store)
        assertEquals(AccountOutcome.Failed(null), s.signIn { "t" })
        assertEquals("{\"refreshToken\":\"r1\"}", http.requests.last().body)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(emptyList<String>(), events.seen)
    }

    @Test fun expiredAccessTokenRefreshesAndSavesTheNewRefreshTokenFirst() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2", userId = null))
        http.reply("DELETE", "/v1/me", 500)
        s.authorized { AuthApi(http, { now }).deleteMe(it) }
        assertEquals(listOf("send /v1/auth/refresh bearer=null", "save r2", "send /v1/me bearer=a2"), log)
        assertEquals("{\"refreshToken\":\"r1\"}", http.requests.first { it.path == "/v1/auth/refresh" }.body)
        assertEquals(StoredAccount("u1", "r2"), store.saved)
    }

    @Test fun refreshesShortlyBeforeExpiry() = runTest {
        val (s, _) = signedIn()
        now += 900_000 - AccountSession.EARLY_MS - 1
        assertEquals(TokenResult.Token("a1"), s.accessToken())
        now += 1
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        assertEquals(TokenResult.Token("a2"), s.accessToken())
    }

    @Test fun lostRefreshReplyRetriesWithTheOldTokenAndKeepsTheReissuedOne() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.lose("POST", "/v1/auth/refresh")
        assertEquals(TokenResult.Unavailable(AccountOutcome.Offline), s.accessToken())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        // Rule c: the previous generation, while the new pair is unused, gets the same new refresh token again.
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2b", "r2"))
        assertEquals(TokenResult.Token("a2b"), s.accessToken())
        assertEquals(List(2) { "{\"refreshToken\":\"r1\"}" }, http.requests.filter { it.path == "/v1/auth/refresh" }.map { it.body })
        assertEquals(StoredAccount("u1", "r2"), store.saved)
    }

    @Test fun aNewAccessTokenIsNeverUsedIfItsRefreshTokenCouldNotBeSaved() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        store.failSaves = true
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        var called = false
        val r = s.authorized<Unit> { called = true; ApiResult.Ok(Unit) }
        assertFalse(called)
        assertTrue(r is ApiResult.Failed)
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        // Next time it refreshes again from the saved (old) token.
        store.failSaves = false
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        assertEquals(TokenResult.Token("a2"), s.accessToken())
        assertEquals("{\"refreshToken\":\"r1\"}", http.requests.last { it.path == "/v1/auth/refresh" }.body)
        assertEquals(StoredAccount("u1", "r2"), store.saved)
    }

    @Test fun refresh401SignsOutAndKeepsQueuedResultsForThatUser() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"invalid_token\",\"message\":\"x\"}")
        assertEquals(TokenResult.SignedOut, s.accessToken())
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(listOf("signedIn u1", "signedOut u1"), events.seen)
        assertEquals(TokenResult.SignedOut, s.accessToken())
        assertEquals(1, http.count("/v1/auth/refresh"))
    }

    @Test fun refresh429Or5xxKeepsTheSession() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 429, "{\"error\":\"rate_limited\"}", retryAfter = "30")
        http.reply("POST", "/v1/auth/refresh", 503, "")
        assertEquals(TokenResult.Unavailable(AccountOutcome.RateLimited(30_000)), s.accessToken())
        assertEquals(TokenResult.Unavailable(AccountOutcome.ServerWaking(null)), s.accessToken())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        http.reply("DELETE", "/v1/me", 204)
        http.reply("POST", "/v1/auth/refresh", 429, "", retryAfter = "5")
        assertEquals(ApiResult.RateLimited(5_000), s.authorized { AuthApi(http, { now }).deleteMe(it) })
    }

    /** Section 6: the backend's database pauses when idle; a 503 while it wakes never signs anyone out. */
    @Test fun refresh503WithRetryAfterKeepsTheSession() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 503, "", retryAfter = "5")
        assertEquals(TokenResult.Unavailable(AccountOutcome.ServerWaking(5_000)), s.accessToken())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertEquals(listOf("signedIn u1"), events.seen)
        http.reply("POST", "/v1/auth/refresh", 503, "{\"error\":\"unavailable\",\"message\":\"x\"}", retryAfter = "5")
        assertEquals(ApiResult.Failed(503, retryAfterMs = 5_000), s.authorized<Unit> { ApiResult.Ok(Unit) })
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        assertEquals(TokenResult.Token("a2"), s.accessToken())
    }

    @Test fun signIn503IsRetryableAndChangesNothing() = runTest {
        val store = MemoryStore(log)
        http.reply("POST", "/v1/auth/nonce", 503, "", retryAfter = "5")
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 503, "")
        val s = session(store)
        assertEquals(AccountOutcome.ServerWaking(5_000), s.signIn { "t" })
        assertEquals(AccountOutcome.ServerWaking(null), s.signIn { "t" })
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(emptyList<String>(), events.seen)
    }

    @Test fun a401CallRefreshesOnceAndRetries() = runTest {
        val (s, _) = signedIn()
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        val bearers = mutableListOf<String>()
        val r = s.authorized<Unit> { bearers += it; ApiResult.Failed(401) }
        assertEquals(listOf("a1", "a2"), bearers)
        assertEquals(ApiResult.Failed(401), r)
        assertEquals(1, http.count("/v1/auth/refresh"))
    }

    @Test fun onlyOneRefreshRunsAtATime() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        val gate = CompletableDeferred<Unit>()
        http.on("POST", "/v1/auth/refresh") { gate.await(); HttpResponse(200, pairJson("a2", "r2")) }
        val calls = List(3) { async { s.accessToken() } }
        runCurrent()
        gate.complete(Unit)
        assertEquals(List(3) { TokenResult.Token("a2") }, calls.awaitAll())
        assertEquals(1, http.count("/v1/auth/refresh"))
        assertEquals(StoredAccount("u1", "r2"), store.saved)
    }

    @Test fun twoCallsThatBothGot401ShareOneRefresh() = runTest {
        val (s, _) = signedIn()
        val gate = CompletableDeferred<Unit>()
        http.on("POST", "/v1/auth/refresh") { gate.await(); HttpResponse(200, pairJson("a2", "r2")) }
        val calls = List(2) { async { s.authorized<String> { t -> if (t == "a1") ApiResult.Failed(401) else ApiResult.Ok(t) } } }
        runCurrent()
        gate.complete(Unit)
        assertEquals(List(2) { ApiResult.Ok("a2") }, calls.awaitAll())
        assertEquals(1, http.count("/v1/auth/refresh"))
    }

    @Test fun signOutRevokesAndClearsEvenOffline() = runTest {
        val (s, store) = signedIn()
        http.lose("POST", "/v1/auth/logout")
        assertEquals(AccountOutcome.Done, s.signOut())
        assertEquals("{\"refreshToken\":\"r1\"}", http.requests.last().body)
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(listOf("signedIn u1", "signedOut u1"), events.seen)
        assertEquals(TokenResult.SignedOut, s.accessToken())
    }

    @Test fun deleteAccountClearsAndTellsTheOutbox() = runTest {
        val (s, store) = signedIn()
        http.reply("DELETE", "/v1/me", 204)
        assertEquals(AccountOutcome.Done, s.deleteAccount())
        assertEquals("a1", http.requests.last().bearer)
        assertNull(store.saved)
        assertEquals(listOf("signedIn u1", "accountDeleted u1"), events.seen)
    }

    @Test fun delete404IsAFailureNeverGone() = runTest {
        val (s, store) = signedIn()
        http.reply("DELETE", "/v1/me", 404, "")
        http.reply("DELETE", "/v1/me", 404, "{\"error\":\"not_found\",\"message\":\"x\"}")
        assertEquals(AccountOutcome.Failed(404), s.deleteAccount())
        assertEquals(AccountOutcome.Failed(404), s.deleteAccount())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(listOf("signedIn u1"), events.seen)
    }

    @Test fun refresh404DuringDeleteIsAFailureAndDeletesNothing() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 404, "")
        assertEquals(AccountOutcome.Failed(404), s.deleteAccount())
        assertEquals(0, http.count("/v1/me"))
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(listOf("signedIn u1"), events.seen)
    }

    @Test fun delete401AccountGoneMeansAnEarlierDeleteGotThrough() = runTest {
        val (s, store) = signedIn()
        http.reply("DELETE", "/v1/me", 401, "{\"error\":\"account_gone\",\"message\":\"x\"}")
        assertEquals(AccountOutcome.Done, s.deleteAccount())
        assertNull(store.saved)
        assertEquals(listOf("signedIn u1", "accountDeleted u1"), events.seen)
        assertEquals(0, http.count("/v1/auth/refresh"))
    }

    @Test fun refreshAccountGoneDuringDeleteIsDeleted() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"account_gone\"}")
        assertEquals(AccountOutcome.Done, s.deleteAccount())
        assertNull(store.saved)
        assertEquals(listOf("signedIn u1", "accountDeleted u1"), events.seen)
    }

    @Test fun refreshAccountGoneIsAccountGone() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"account_gone\",\"message\":\"x\"}")
        assertEquals(TokenResult.AccountGone, s.accessToken())
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(listOf("signedIn u1", "accountGone u1"), events.seen)
    }

    @Test fun callAccountGoneSignsOutWithoutRefreshing() = runTest {
        val (s, store) = signedIn()
        val r = s.authorized<Unit> { ApiResult.Failed(401, "account_gone") }
        assertEquals(ApiResult.Failed(401, "account_gone"), r)
        assertEquals(0, http.count("/v1/auth/refresh"))
        assertNull(store.saved)
        assertEquals(listOf("signedIn u1", "accountGone u1"), events.seen)
    }

    @Test fun otherErrorCodesOn401AreNotGone() = runTest {
        val (s, _) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"Account_Gone\"}")
        assertEquals(TokenResult.SignedOut, s.accessToken())
        assertEquals(listOf("signedIn u1", "signedOut u1"), events.seen)
    }

    @Test fun signInSurvivesCancellationAfterTheServerReplied() = runTest {
        val store = MemoryStore(log)
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.on("POST", "/v1/auth/google") {
            currentCoroutineContext().cancel() // the caller goes away just as the reply arrives
            HttpResponse(200, pairJson("a1", "r1"))
        }
        val s = session(store)
        val job = launch { s.signIn { "t" } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertEquals(listOf("signedIn u1"), events.seen)
    }

    @Test fun deleteSurvivesCancellationAfterTheServerReplied() = runTest {
        val (s, store) = signedIn()
        http.on("DELETE", "/v1/me") {
            currentCoroutineContext().cancel()
            HttpResponse(204, "")
        }
        val job = launch { s.deleteAccount() }
        job.join()
        assertNull(store.saved)
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(listOf("signedIn u1", "accountDeleted u1"), events.seen)
    }

    @Test fun keystoreErrorsOnSaveFailSignInAndRevokeTheNewSession() = runTest {
        listOf<() -> Exception>({ java.security.GeneralSecurityException("ks") }, { java.security.ProviderException("ks") },
            { IllegalArgumentException("ks") }).forEach { failure ->
            val dir = Files.createTempDirectory("acct").toFile()
            try {
                val cipher = FakeCipher().apply { failEncrypt = failure }
                http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
                http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
                http.reply("POST", "/v1/auth/logout", 204)
                val s = session(FileTokenStore(dir, cipher))
                assertEquals(AccountOutcome.Failed(null), s.signIn { "t" })
                assertEquals("/v1/auth/logout", http.requests.last().path)
                assertEquals(AccountState.SignedOut, s.state.value)
            } finally {
                dir.deleteRecursively()
            }
        }
        assertEquals(emptyList<String>(), events.seen)
    }

    @Test fun keystoreErrorOnRefreshSaveKeepsTheOldToken() = runTest {
        val dir = Files.createTempDirectory("acct").toFile()
        try {
            val cipher = FakeCipher()
            val store = FileTokenStore(dir, cipher)
            store.save(StoredAccount("u1", "r1"))
            val s = session(store)
            s.load()
            cipher.failEncrypt = { java.security.ProviderException("ks") }
            http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
            var used = false
            assertTrue(s.authorized<Unit> { used = true; ApiResult.Ok(Unit) } is ApiResult.Failed)
            assertFalse(used)
            assertEquals(StoredAccount("u1", "r1"), store.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun failedDeleteKeepsTheSession() = runTest {
        val (s, store) = signedIn()
        http.reply("DELETE", "/v1/me", 500, "{\"error\":\"internal\",\"message\":\"x\"}")
        assertEquals(AccountOutcome.Failed(500), s.deleteAccount())
        http.lose("DELETE", "/v1/me")
        assertEquals(AccountOutcome.Offline, s.deleteAccount())
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(listOf("signedIn u1"), events.seen)
    }

    @Test fun deleteWhoseRefreshIsRefusedEndsTheSessionWithoutDeleting() = runTest {
        val (s, _) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 401, "")
        assertEquals(AccountOutcome.SessionEnded, s.deleteAccount())
        assertEquals(0, http.count("/v1/me"))
        assertEquals(listOf("signedIn u1", "signedOut u1"), events.seen)
    }

    @Test fun loadRestoresTheSavedSessionAndRefreshesBeforeFirstUse() = runTest {
        val store = MemoryStore(log, saved = StoredAccount("u9", "r9"))
        val s = session(store)
        assertEquals(AccountState.Loading, s.state.value)
        s.load()
        assertEquals(AccountState.SignedIn("u9"), s.state.value)
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a10", "r10", userId = "u9"))
        assertEquals(TokenResult.Token("a10"), s.accessToken())
        assertEquals(StoredAccount("u9", "r10"), store.saved)
    }

    @Test fun refreshReplyForAnotherUserIsRefused() = runTest {
        val (s, store) = signedIn()
        now += 900_000
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2", userId = "someone-else"))
        assertTrue(s.accessToken() is TokenResult.Unavailable)
        assertEquals(StoredAccount("u1", "r1"), store.saved)
    }

    private object IdentityCipher : TokenCipher {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(sealed: ByteArray) = sealed
        override fun destroyKey() = Unit
    }
}
