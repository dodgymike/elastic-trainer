package com.elasticninja.trainer.account

import java.nio.file.Files
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** A logout the server could not confirm is retried in the background with the old token kept sealed (D34). */
class LogoutRetryTest {
    private val log = mutableListOf<String>()
    private val http = FakeTransport(log)
    private val pending = MemoryPending()
    private val jobs = Jobs()

    class MemoryPending(var saved: PendingLogout? = null) : PendingLogoutStore {
        override fun load() = saved
        override fun save(p: PendingLogout) { saved = p }
        override fun clear() { saved = null }
    }

    class Jobs : LogoutScheduler {
        val seen = mutableListOf<String>()
        override fun schedule(delayMs: Long) { seen += "schedule $delayMs" }
        override fun cancel() { seen += "cancel" }
    }

    private fun TestScope.retry() = LogoutRetry(pending, AuthApi(http, { 0L }), jobs, io = UnconfinedTestDispatcher(testScheduler))

    private suspend fun TestScope.signedIn(store: MemoryStore, retry: LogoutRetry): AccountSession {
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        val s = AccountSession(AuthApi(http, { 0L }), store, NoAccountEvents, { 0L }, io = UnconfinedTestDispatcher(testScheduler), pendingLogouts = retry)
        assertEquals(AccountOutcome.Done, s.signIn { "google-id-token" })
        jobs.seen.clear()
        return s
    }

    @Test fun logout503SignsOutHereAndSchedulesARetryWithTheOldToken() = runTest {
        val store = MemoryStore(log)
        val s = signedIn(store, retry())
        http.reply("POST", "/v1/auth/logout", 503, "", retryAfter = "5")
        assertEquals(AccountOutcome.Done, s.signOut())
        assertNull(store.saved) // cleared on the phone at once
        assertEquals(AccountState.SignedOut, s.state.value)
        assertEquals(PendingLogout("r1"), pending.saved)
        assertEquals(listOf("schedule 5000"), jobs.seen) // Retry-After honoured
    }

    @Test fun noReplyAlsoSchedulesAndA204DoesNot() = runTest {
        val s = signedIn(MemoryStore(log), retry())
        http.lose("POST", "/v1/auth/logout")
        s.signOut()
        assertEquals(PendingLogout("r1"), pending.saved)
        assertEquals(listOf("schedule ${LogoutRetry.BASE_DELAY_MS}"), jobs.seen)

        pending.saved = null
        jobs.seen.clear()
        val s2 = signedIn(MemoryStore(log), retry())
        http.reply("POST", "/v1/auth/logout", 204)
        s2.signOut()
        assertNull(pending.saved)
        assertEquals(emptyList<String>(), jobs.seen)
    }

    @Test fun retrySuccessOr401DeletesTheToken() = runTest {
        for (code in listOf(204, 401, 400)) {
            pending.saved = PendingLogout("r-old")
            http.reply("POST", "/v1/auth/logout", code)
            assertTrue(retry().runOnce())
            assertNull("after $code", pending.saved)
            assertEquals("{\"refreshToken\":\"r-old\"}", http.requests.last().body)
        }
        assertEquals(emptyList<String>(), jobs.seen)
    }

    @Test fun retriesBackOffThenGiveUpAfterTheLastAttempt() = runTest {
        pending.saved = PendingLogout("r-old")
        val r = retry()
        repeat(LogoutRetry.MAX_ATTEMPTS - 1) { i ->
            if (i == 0) http.reply("POST", "/v1/auth/logout", 503, "", retryAfter = "9") else http.lose("POST", "/v1/auth/logout")
            assertFalse(r.runOnce())
            assertEquals(PendingLogout("r-old", attempts = i + 1), pending.saved)
        }
        assertEquals(listOf("schedule 9000", "schedule 120000", "schedule 240000", "schedule 480000"), jobs.seen)
        http.lose("POST", "/v1/auth/logout")
        assertTrue(r.runOnce())
        assertNull(pending.saved)
        assertEquals(4, jobs.seen.size) // nothing after the last attempt
        assertTrue(r.runOnce()) // nothing left: no request
        assertEquals(LogoutRetry.MAX_ATTEMPTS, http.count("/v1/auth/logout"))
    }

    @Test fun signingInAgainDeletesThePendingToken() = runTest {
        pending.saved = PendingLogout("r-old")
        signedIn(MemoryStore(log), retry().also { jobs.seen.clear() })
        assertNull(pending.saved)
        assertEquals(0, http.count("/v1/auth/logout"))
    }

    @Test fun forgetCancelsAndDeletes() = runTest {
        pending.saved = PendingLogout("r-old")
        retry().forget()
        assertNull(pending.saved)
        assertEquals(listOf("cancel"), jobs.seen)
    }

    @Test fun theFileIsSealedAndNeverShowsTheToken() {
        val dir = Files.createTempDirectory("logout").toFile()
        try {
            val cipher = FakeCipher()
            val store = FilePendingLogoutStore(dir, cipher)
            store.save(PendingLogout("refresh-demo-token", 2))
            val raw = java.io.File(dir, FilePendingLogoutStore.FILE).readText()
            assertFalse(raw.contains("refresh-demo-token"))
            assertEquals(PendingLogout("refresh-demo-token", 2), store.load())
            assertFalse(PendingLogout("refresh-demo-token").toString().contains("refresh-demo-token"))
            cipher.destroyKey() // unreadable now: counts as none and is removed
            assertNull(store.load())
            assertFalse(java.io.File(dir, FilePendingLogoutStore.FILE).exists())
            store.save(PendingLogout("t2"))
            store.clear()
            assertNull(store.load())
        } finally {
            dir.deleteRecursively()
        }
    }
}
