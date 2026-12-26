package com.elasticninja.trainer.upload

import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

/** The pure outbox rules (D28, D29) with an injected clock and random source. */
class OutboxTest {
    private val t0 = 1_000_000L
    private val day = 24L * 60 * 60 * 1000

    /** Always the top of the jitter range, so delays are exact. */
    private object MaxRandom : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextLong(until: Long) = until - 1
    }

    private object MinRandom : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextLong(until: Long) = 0L
    }

    private fun queued(vararg pairs: Pair<String, String>): OutboxState =
        pairs.fold(OutboxState()) { s, (id, user) -> Outbox.enqueue(s, id, user, uploadEnabled = true, nowMs = t0) }

    @Test fun enqueueNeedsASignedInUserWithUploadsOn() {
        val empty = OutboxState()
        assertEquals(empty, Outbox.enqueue(empty, "r1", null, uploadEnabled = true, nowMs = t0))
        assertEquals(empty, Outbox.enqueue(empty, "r1", "", uploadEnabled = true, nowMs = t0))
        assertEquals(empty, Outbox.enqueue(empty, "r1", "u1", uploadEnabled = false, nowMs = t0))
        val s = Outbox.enqueue(empty, "r1", "u1", uploadEnabled = true, nowMs = t0)
        assertEquals(listOf(OutboxEntry("r1", "u1", t0, 0, t0, null, false)), s.entries)
    }

    @Test fun aResultIsQueuedOnceForTheFirstAccount() {
        val s = queued("r1" to "u1", "r1" to "u1", "r1" to "u2")
        assertEquals(1, s.entries.size)
        assertEquals("u1", s.entries.single().userId)
    }

    @Test fun pendingForNeverReturnsAnotherAccountsEntries() {
        val s = queued("r1" to "u1", "r2" to "u2", "r3" to "u1")
        assertEquals(listOf("r1", "r3"), Outbox.pendingFor(s, "u1").map { it.resultId })
        assertEquals(listOf("r2"), Outbox.pendingFor(s, "u2").map { it.resultId })
        assertTrue(Outbox.pendingFor(s, "u3").isEmpty())
        assertTrue(Outbox.dueFor(s, "u3", t0).isEmpty())
    }

    @Test fun dueForTakesAtMostFiftyAndSkipsHeldAndWaitingEntries() {
        var s = (1..60).fold(OutboxState()) { acc, i -> Outbox.enqueue(acc, "r$i", "u1", true, t0 + i) }
        assertEquals((1..50).map { "r$it" }, Outbox.dueFor(s, "u1", t0 + 100).map { it.resultId })
        s = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.Rejected("bad_value"), t0, MaxRandom).state
        s = Outbox.onOutcome(s, "u1", listOf("r2"), UploadOutcome.NetworkError, t0, MaxRandom).state
        val due = Outbox.dueFor(s, "u1", t0 + 100).map { it.resultId }
        assertFalse("r1" in due)
        assertFalse("r2" in due)
    }

    @Test fun acceptedAndDuplicateRemoveOnlyThatUsersEntries() {
        val s = queued("r1" to "u1", "r2" to "u1", "r3" to "u2")
        val a = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.Accepted, t0, MaxRandom)
        assertEquals(UploadSignal.Continue, a.signal)
        val d = Outbox.onOutcome(a.state, "u1", listOf("r2", "r3"), UploadOutcome.Duplicate, t0, MaxRandom)
        assertEquals("u2's r3 is not u1's to remove", listOf("r3"), d.state.entries.map { it.resultId })
    }

    @Test fun rejectedStaysHeldWithAMachineCode() {
        val s = queued("r1" to "u1", "r2" to "u1")
        val a = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.Rejected("bad_value"), t0, MaxRandom)
        val b = Outbox.onOutcome(a.state, "u1", listOf("r2"), UploadOutcome.Rejected("Free text, with spaces"), t0, MaxRandom)
        val (r1, r2) = b.state.entries
        assertTrue(r1.held && r2.held)
        assertEquals("bad_value", r1.lastError)
        assertEquals("free text is never stored", OutboxError.REJECTED, r2.lastError)
        assertEquals(1, r1.attempts)
        assertTrue(Outbox.dueFor(b.state, "u1", t0 + 365 * day).isEmpty())
    }

    @Test fun unauthorizedAsksForOneRefreshThenStops() {
        val s = queued("r1" to "u1")
        val first = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.Unauthorized, t0, MaxRandom)
        assertEquals(UploadSignal.RefreshThenRetry, first.signal)
        assertEquals("nothing counted before the retry", s, first.state)
        val second = Outbox.onOutcome(first.state, "u1", listOf("r1"), UploadOutcome.Unauthorized, t0, MaxRandom, refreshed = true)
        assertEquals(UploadSignal.Stop, second.signal)
        val e = second.state.entries.single()
        assertEquals(OutboxError.UNAUTHORIZED, e.lastError)
        assertFalse("kept for a later sign-in", e.held)
    }

    @Test fun rateLimitedWaitsForRetryAfter() {
        val s = queued("r1" to "u1")
        val step = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.RateLimited(120), t0, MaxRandom)
        assertEquals(UploadSignal.WaitUntil(t0 + 120_000), step.signal)
        assertEquals(t0 + 120_000, step.state.entries.single().nextAttemptAtEpochMs)
        assertEquals(OutboxError.RATE_LIMITED, step.state.entries.single().lastError)
        val huge = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.RateLimited(Long.MAX_VALUE), t0, MaxRandom)
        assertEquals(UploadSignal.WaitUntil(t0 + Outbox.MAX_RETRY_AFTER_MS), huge.signal)
    }

    @Test fun rateLimitedWithoutRetryAfterBacksOff() {
        val s = queued("r1" to "u1")
        val step = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.RateLimited(null), t0, MaxRandom)
        assertEquals(UploadSignal.WaitUntil(t0 + Outbox.BASE_BACKOFF_MS), step.signal)
    }

    @Test fun serverAndNetworkErrorsBackOffExponentiallyWithJitterAndACap() {
        var s = queued("r1" to "u1")
        val waits = (1..20).map {
            val step = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.ServerError(503), t0, MaxRandom)
            s = step.state
            (step.signal as UploadSignal.WaitUntil).epochMs - t0
        }
        assertEquals(30_000L, waits[0])
        assertEquals(60_000L, waits[1])
        assertEquals(120_000L, waits[2])
        assertEquals(Outbox.MAX_BACKOFF_MS, waits.last())
        assertTrue(waits.all { it <= Outbox.MAX_BACKOFF_MS })
        assertEquals(20, s.entries.single().attempts)
        assertEquals(OutboxError.SERVER, s.entries.single().lastError)

        val net = Outbox.onOutcome(queued("r1" to "u1"), "u1", listOf("r1"), UploadOutcome.NetworkError, t0, MinRandom)
        assertEquals("jitter floor is half the delay", UploadSignal.WaitUntil(t0 + 15_000), net.signal)
        assertEquals(OutboxError.NETWORK, net.state.entries.single().lastError)
    }

    @Test fun backoffStaysWithinItsJitterRange() {
        val r = Random(42)
        repeat(200) { i ->
            val attempts = i % 25 + 1
            val full = minOf(Outbox.MAX_BACKOFF_MS, Outbox.BASE_BACKOFF_MS shl minOf(attempts - 1, 30))
            val d = Outbox.backoff(attempts, r)
            assertTrue(d in full / 2..full)
        }
    }

    @Test fun otherClientErrorsStopAndHold() {
        val s = queued("r1" to "u1")
        val step = Outbox.onOutcome(s, "u1", listOf("r1"), UploadOutcome.ClientError(400), t0, MaxRandom)
        assertEquals(UploadSignal.Stop, step.signal)
        assertTrue(step.state.entries.single().held)
        assertEquals(OutboxError.CLIENT, step.state.entries.single().lastError)
    }

    @Test fun signedOutEntriesAreKeptThirtyDaysThenPurged() {
        var s = queued("r1" to "u1", "r2" to "u2")
        s = Outbox.signOut(s, "u1", t0)
        s = Outbox.signOut(s, "u1", t0 + 10 * day) // a second sign-out does not restart the clock
        assertEquals(s, Outbox.purgeExpired(s, t0 + 30 * day - 1))
        val purged = Outbox.purgeExpired(s, t0 + 30 * day)
        assertEquals(listOf("r2"), purged.entries.map { it.resultId })
        assertTrue(purged.signedOutAtEpochMs.isEmpty())
    }

    @Test fun signingInAgainStopsTheCountdown() {
        var s = Outbox.signOut(queued("r1" to "u1"), "u1", t0)
        s = Outbox.signIn(s, "u1")
        assertEquals(1, Outbox.purgeExpired(s, t0 + 365 * day).entries.size)
        val again = Outbox.enqueue(Outbox.signOut(s, "u1", t0), "r2", "u1", true, t0)
        assertTrue("queuing means signed in", again.signedOutAtEpochMs.isEmpty())
    }

    @Test fun accountGoneAndDeletedPurgeAtOnce() {
        var s = Outbox.signOut(queued("r1" to "u1", "r2" to "u2", "r3" to "u3"), "u1", t0)
        s = Outbox.accountGone(s, "u1")
        assertEquals(listOf("r2", "r3"), s.entries.map { it.resultId })
        assertFalse("u1" in s.signedOutAtEpochMs)
        s = Outbox.accountDeleted(s, "u2")
        assertEquals(listOf("r3"), s.entries.map { it.resultId })
    }
}
