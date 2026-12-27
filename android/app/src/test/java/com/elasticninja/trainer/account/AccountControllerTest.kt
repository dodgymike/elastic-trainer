package com.elasticninja.trainer.account

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AccountControllerTest {
    private fun TestScope.controller(): AccountController {
        val session = AccountSession(AuthApi(FakeTransport(), { 0L }), MemoryStore(), NoAccountEvents, { 0L },
            io = UnconfinedTestDispatcher(testScheduler))
        return AccountController(session, backgroundScope)
    }

    @Test fun oneActionAtATimeAndTheResultWaitsForTheScreen() = runTest {
        val c = controller()
        val gate = CompletableDeferred<Unit>()
        assertTrue(c.run(AccountAction.SIGN_OUT) { gate.await(); AccountOutcome.Done })
        runCurrent()
        assertEquals(AccountAction.SIGN_OUT, c.working.value)
        assertFalse(c.run(AccountAction.DELETE) { AccountOutcome.Done })
        gate.complete(Unit)
        runCurrent()
        assertNull(c.working.value)
        val r = c.result.value!!
        assertEquals(AccountResult(AccountAction.SIGN_OUT, AccountOutcome.Done), r)
        c.consumed(r)
        assertNull(c.result.value)
    }

    @Test fun anExceptionBecomesAFailureInsteadOfReachingTheScope() = runTest {
        val c = controller()
        c.run(AccountAction.SIGN_IN) { throw java.security.ProviderException("keystore") }
        runCurrent()
        assertEquals(AccountResult(AccountAction.SIGN_IN, AccountOutcome.Failed(null)), c.result.value)
        assertNull(c.working.value)
        assertTrue(c.run(AccountAction.SIGN_IN) { AccountOutcome.Cancelled })
    }
}
