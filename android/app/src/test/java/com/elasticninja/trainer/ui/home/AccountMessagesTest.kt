package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.account.AccountAction
import com.elasticninja.trainer.account.AccountOutcome
import org.junit.Assert.*
import org.junit.Test

class AccountMessagesTest {
    private val m = AccountMessages("in", "out", "deleted", "no-google", "offline", "waking", "busy", "ended", "failed", "limited")

    @Test fun doneSaysWhatHappened() {
        assertEquals("in", m.of(AccountAction.SIGN_IN, AccountOutcome.Done))
        assertEquals("out", m.of(AccountAction.SIGN_OUT, AccountOutcome.Done))
        assertEquals("deleted", m.of(AccountAction.DELETE, AccountOutcome.Done))
    }

    @Test fun noAccountAndSetupProblemsDiffer() {
        assertEquals("no-google", m.of(AccountAction.SIGN_IN, AccountOutcome.NoGoogleAccount))
        assertEquals("failed", m.of(AccountAction.SIGN_IN, AccountOutcome.GoogleUnavailable))
        assertNull(m.of(AccountAction.SIGN_IN, AccountOutcome.Cancelled))
        assertEquals("failed", m.of(AccountAction.DELETE, AccountOutcome.Failed(404)))
        assertEquals("ended", m.of(AccountAction.DELETE, AccountOutcome.SessionEnded))
        assertEquals("busy", m.of(AccountAction.SIGN_IN, AccountOutcome.RateLimited(null)))
        assertEquals("offline", m.of(AccountAction.SIGN_OUT, AccountOutcome.Offline))
        assertEquals("waking", m.of(AccountAction.SIGN_IN, AccountOutcome.ServerWaking(5_000)))
    }

    @Test fun networkLimitHasItsOwnMessage() {
        assertEquals("limited", m.of(AccountAction.SIGN_IN, AccountOutcome.RateLimited(null, network = true)))
    }
}
