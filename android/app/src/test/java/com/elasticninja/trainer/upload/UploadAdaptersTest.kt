package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.AccountSession
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.FakeTransport
import com.elasticninja.trainer.account.MemoryStore
import com.elasticninja.trainer.account.NONCE_JSON
import com.elasticninja.trainer.account.RecordingEvents
import com.elasticninja.trainer.account.pairJson
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** The app's adapters for the upload runner (D34): the outbox saver and the session's tokens. Synthetic ids only. */
class UploadAdaptersTest {
    @Test fun saverAppliesUnderTheStoreLockWithAConcurrentEnqueue() = runBlocking {
        val dir = Files.createTempDirectory("saver").toFile()
        try {
            val store = OutboxStore(dir)
            val on = UploadSettings("u1")
            assertTrue(store.enqueue("base", "u1", on))
            val saver = StoreOutboxSaver(store)
            val jobs = (0 until 40).flatMap { i ->
                listOf(
                    async(Dispatchers.Default) {
                        saver.save { s ->
                            Thread.sleep(1) // widen the window a lost update would need
                            s.copy(entries = s.entries.map { if (it.resultId == "base") it.copy(attempts = it.attempts + 1) else it })
                        }
                    },
                    async(Dispatchers.Default) { if (store.enqueue("r$i", "u1", on)) null else error("not queued") },
                )
            }
            val returned = jobs.awaitAll().filterIsInstance<OutboxState>()
            val final = store.state()
            assertEquals(41, final.entries.size) // no enqueue was overwritten
            assertEquals(40, final.entries.single { it.resultId == "base" }.attempts) // no change was lost
            assertEquals(40, returned.size)
            assertEquals(final, saver.save { it }) // returns the saved state
            assertEquals(final, OutboxStore(dir).state()) // and it is on disk
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun saverReturnsNullWhenTheChangeCannotBeSaved() = runBlocking {
        val file = Files.createTempFile("not-a-dir", "").toFile() // a file where the folder should be
        try {
            assertNull(StoreOutboxSaver(OutboxStore(file)).save { it.copy(entries = listOf(OutboxEntry("r", "u1", 1))) })
        } finally {
            file.delete()
        }
    }

    private val http = FakeTransport()
    private val events = RecordingEvents()

    private suspend fun TestScope.signedIn(userId: String = "u1"): AccountSession {
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1", userId = userId))
        val s = AccountSession(AuthApi(http, { 0L }), MemoryStore(), events, { 0L }, io = UnconfinedTestDispatcher(testScheduler))
        s.signIn { "google-id-token" }
        return s
    }

    @Test fun tokensComeWithTheirAccount() = runTest {
        val s = signedIn("u2")
        val tokens = SessionUploadTokens { s }
        assertEquals(AccountToken("u2", "a1"), tokens.accessToken()) // another account: the runner compares and stops
        assertNull(SessionUploadTokens { null }.accessToken())
        assertEquals(RefreshOutcome.SignedOut, SessionUploadTokens { null }.refreshAfter401())
    }

    @Test fun refreshFailuresOtherThanSignedOutOrGoneAreUnavailable() = runTest {
        val s = signedIn()
        val tokens = SessionUploadTokens { s }
        tokens.accessToken()
        http.reply("POST", "/v1/auth/refresh", 503, "", retryAfter = "5")
        assertEquals(RefreshOutcome.Unavailable, tokens.refreshAfter401())
        http.lose("POST", "/v1/auth/refresh")
        assertEquals(RefreshOutcome.Unavailable, tokens.refreshAfter401())
        http.reply("POST", "/v1/auth/refresh", 500, "{\"error\":\"internal\"}")
        assertEquals(RefreshOutcome.Unavailable, tokens.refreshAfter401())
        http.reply("POST", "/v1/auth/refresh", 200, "not json")
        assertEquals(RefreshOutcome.Unavailable, tokens.refreshAfter401())
        http.reply("POST", "/v1/auth/refresh", 200, pairJson("a2", "r2"))
        assertEquals(RefreshOutcome.Refreshed, tokens.refreshAfter401())
        assertEquals(AccountToken("u1", "a2"), tokens.accessToken())
        assertTrue(events.seen.none { it.startsWith("signedOut") || it.startsWith("accountGone") }) // a 503 never signs out
    }

    @Test fun theLastTokenIsForgottenOnceSignedOut() = runTest {
        val s = signedIn()
        val tokens = SessionUploadTokens { s }
        tokens.accessToken()
        assertEquals("a1", tokens.lastToken)
        http.reply("POST", "/v1/auth/logout", 204)
        s.signOut()
        assertNull(tokens.accessToken())
        assertNull(tokens.lastToken)
    }

    @Test fun refresh401SignsOut() = runTest {
        val s = signedIn()
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"invalid_token\"}")
        assertEquals(RefreshOutcome.SignedOut, SessionUploadTokens { s }.refreshAfter401())
        assertTrue("signedOut u1" in events.seen)
        assertNull(SessionUploadTokens { s }.accessToken())
    }

    @Test fun accountGoneIsReportedAsGone() = runTest {
        val s = signedIn()
        http.reply("POST", "/v1/auth/refresh", 401, "{\"error\":\"account_gone\"}")
        assertEquals(RefreshOutcome.AccountGone, SessionUploadTokens { s }.refreshAfter401())
        assertTrue("accountGone u1" in events.seen)
    }
}
