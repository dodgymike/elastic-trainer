package com.elasticninja.trainer.account

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** `account_gone` seen by the upload job (outside the session) ends the session like any other call (D34). */
class AccountGoneTest {
    @Test fun endsTheSessionOnceAndOnlyForThatAccount() = runTest {
        val http = FakeTransport()
        val events = RecordingEvents()
        val store = MemoryStore()
        http.reply("POST", "/v1/auth/nonce", 200, NONCE_JSON)
        http.reply("POST", "/v1/auth/google", 200, pairJson("a1", "r1"))
        val s = AccountSession(AuthApi(http, { 0L }), store, events, { 0L }, io = UnconfinedTestDispatcher(testScheduler))
        s.signIn { "google-id-token" }
        events.seen.clear()

        s.accountGone("u2") // not the signed-in account: nothing changes
        assertEquals(AccountState.SignedIn("u1"), s.state.value)
        assertEquals(StoredAccount("u1", "r1"), store.saved)
        assertEquals(emptyList<String>(), events.seen)

        s.accountGone("u1")
        assertEquals(AccountState.SignedOut, s.state.value)
        assertNull(store.saved)
        assertEquals(TokenResult.SignedOut, s.accessToken())
        s.accountGone("u1")
        assertEquals(listOf("accountGone u1"), events.seen) // fired once
        assertEquals(0, http.count("/v1/auth/logout")) // the account is gone: nothing to revoke
    }
}
