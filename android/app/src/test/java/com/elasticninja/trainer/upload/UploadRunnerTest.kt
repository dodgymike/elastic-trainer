package com.elasticninja.trainer.upload

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** The upload runner (D31) against a fake server, token source and store. Synthetic ids only. */
class UploadRunnerTest {
    private val t0 = 1_767_000_000_000L
    private var now = t0
    private val user = "u1"
    private val on = UploadSettings(enabledForUserId = user)
    private val builtIn = mapOf("d28" to setOf("day-1", "e1", "e2"))

    private object MaxRandom : Random() {
        override fun nextBits(bitCount: Int) = 0
        override fun nextLong(until: Long) = until - 1
    }

    private fun result(id: String, programme: String = "d28", session: String = "day-1", exercises: List<String> = listOf("e1")) =
        SessionResult(id, programme, session, t0 - 60_000, t0 - 1_000, 50, true, exercises.map { ExerciseLog(it, 1, 10, 40, false) })

    private class Store(var state: OutboxState) : OutboxSaver {
        var saves = 0
        var fail = false
        override suspend fun save(change: (OutboxState) -> OutboxState): OutboxState? {
            if (fail) return null
            saves++
            state = change(state)
            return state
        }
    }

    private class Tokens(
        var refresh: RefreshOutcome = RefreshOutcome.Refreshed,
        var token: AccountToken? = AccountToken("u1", "t1"),
        val refreshedTo: AccountToken = AccountToken("u1", "t2"),
    ) : UploadTokens {
        var refreshes = 0
        var asked = 0
        override suspend fun accessToken(): AccountToken? { asked++; return token }
        override suspend fun refreshAfter401(): RefreshOutcome {
            refreshes++
            if (refresh == RefreshOutcome.Refreshed) token = refreshedTo
            return refresh
        }
    }

    /** Stands in for the process dying: not an Exception, so the runner does not treat it as "no reply". */
    private class Died : Error()

    private class Sent(val body: String, val token: String) {
        val ids: List<String> = Regex("\"resultId\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
    }

    private val sent = ArrayList<Sent>()
    private val stored = HashMap<String, SessionResult>()
    private val idMap = UploadIdMap()

    private fun queue(vararg results: SessionResult, userId: String = user): OutboxState =
        results.fold(OutboxState()) { s, r ->
            stored[r.id] = r
            Outbox.enqueue(s, r.id, userId, UploadSettings(enabledForUserId = userId), nowMs = t0 - 10_000 + s.entries.size)
        }

    private fun acceptAll(ids: List<String>) = UploadHttpReply(200, """{"accepted":[${ids.joinToString(",") { "\"$it\"" }}],"duplicate":[],"rejected":[]}""")

    private val realPreparer = UploadPreparer { rs, at -> UploadPrep.prepare(rs, idMap, ProgrammeOrigin(builtIn, emptySet()), at) }

    private fun runner(store: Store, tokens: Tokens = Tokens(), preparer: UploadPreparer = realPreparer, reply: (Sent) -> UploadHttpReply) = UploadRunner(
        nowMs = { now },
        random = MaxRandom,
        results = UploadResultSource { ids -> ids.mapNotNull { stored[it] } },
        preparer = preparer,
        sender = UploadSender { body, token -> Sent(body, token).also { sent += it }.let(reply) },
        tokens = tokens,
        saver = store,
    )

    private suspend fun run(store: Store, tokens: Tokens = Tokens(), consent: UploadSettings = on, userId: String? = user, reply: (Sent) -> UploadHttpReply) =
        runner(store, tokens, reply = reply).runOnce(store.state, userId, { consent })

    private fun entry(s: OutboxState, id: String) = s.entries.single { it.resultId == id }

    @Test fun consentOffSendsNothing() = runTest {
        val store = Store(queue(result("r1")))
        val tokens = Tokens()
        val r = run(store, tokens, consent = UploadSettings.OFF) { error("must not send") }
        assertEquals(UploadStop.NotAllowed, r.stop)
        assertEquals(store.state, r.state)
        assertEquals(0, tokens.asked)
        assertEquals(0, store.saves)
    }

    @Test fun consentForAnotherAccountOrNoUserSendsNothing() = runTest {
        val store = Store(queue(result("r1")))
        assertEquals(UploadStop.NotAllowed, run(store, consent = UploadSettings(enabledForUserId = "u2")) { error("no") }.stop)
        assertEquals(UploadStop.NotAllowed, run(store, userId = null) { error("no") }.stop)
        assertEquals(UploadStop.NotAllowed, run(store, userId = "") { error("no") }.stop)
        assertTrue(sent.isEmpty())
    }

    @Test fun nothingDueSendsNothingAndHintsTheNextTime() = runTest {
        val s = queue(result("r1"))
        val later = s.copy(entries = s.entries.map { it.copy(nextAttemptAtEpochMs = t0 + 5_000) })
        val tokens = Tokens()
        val r = run(Store(later), tokens) { error("no") }
        assertEquals(UploadStop.NothingDue, r.stop)
        assertEquals(t0 + 5_000, r.nextRunAtEpochMs)
        assertEquals(0, tokens.asked)
        assertEquals(UploadStop.NothingDue, run(Store(OutboxState()), tokens) { error("no") }.stop)
    }

    @Test fun onlyTheSignedInAccountsEntriesAreSent() = runTest {
        val mine = queue(result("r1"))
        val theirs = queue(result("r2"), userId = "u2")
        val store = Store(OutboxState(mine.entries + theirs.entries))
        val r = run(store) { acceptAll(it.ids) }
        assertEquals(listOf("r1"), sent.single().ids)
        assertEquals(listOf("r2"), r.state.entries.map { it.resultId })
        assertNull(r.nextRunAtEpochMs)
    }

    @Test fun reply200AppliesEachResultsOutcome() = runTest {
        val store = Store(queue(result("a"), result("d"), result("x"), result("both")))
        val r = run(store) {
            UploadHttpReply(200, """{"accepted":["a","both"],"duplicate":["d"],"rejected":[{"resultId":"x","reason":"in_future"},
                {"resultId":"both","reason":"invalid_result"},{"resultId":"","reason":"invalid_result_id"}],"extra":{"n":1}}""")
        }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(listOf("x"), r.state.entries.map { it.resultId })
        assertTrue(entry(r.state, "x").held)
        assertEquals("in_future", entry(r.state, "x").lastError)
        assertNull(r.nextRunAtEpochMs)
        assertEquals(1, store.saves)
        assertEquals(r.state, store.state)
    }

    @Test fun aMissingOrMalformedBodyOn200IsARetryableFailure() = runTest {
        for (body in listOf(null, "", "not json", "[]", """{"accepted":["r1"]}""", """{"accepted":"r1","duplicate":[],"rejected":[]}""",
            """{"accepted":[1],"duplicate":[],"rejected":[]}""", """{"accepted":["r1"],"duplicate":[],"rejected":[{"resultId":"r1"}]}""")) {
            now = t0
            val r = run(Store(queue(result("r1")))) { UploadHttpReply(200, body) }
            assertEquals("body $body", UploadStop.Waiting, r.stop)
            val e = entry(r.state, "r1")
            assertEquals(OutboxError.SERVER, e.lastError)
            assertFalse(e.held)
            assertEquals(t0 + Outbox.BASE_BACKOFF_MS, e.nextAttemptAtEpochMs)
            assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
        }
    }

    @Test fun anIdTheReplySkipsBacksOff() = runTest {
        val r = run(Store(queue(result("a"), result("b")))) { acceptAll(listOf("a")) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(listOf("b"), r.state.entries.map { it.resultId })
        assertEquals(OutboxError.SERVER, entry(r.state, "b").lastError)
    }

    @Test fun a401RefreshesOnceAndRetriesTheBatch() = runTest {
        val tokens = Tokens()
        val r = run(Store(queue(result("r1"))), tokens) { if (it.token == "t1") UploadHttpReply(401) else acceptAll(it.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(listOf("t1", "t2"), sent.map { it.token })
        assertEquals(1, tokens.refreshes)
        assertTrue(r.state.entries.isEmpty())
    }

    @Test fun aSecond401StopsAndBacksOff() = runTest {
        val tokens = Tokens()
        val r = run(Store(queue(result("r1"))), tokens) { UploadHttpReply(401, """{"error":"unauthorized"}""") }
        assertEquals(UploadStop.Unauthorized, r.stop)
        assertEquals(2, sent.size)
        assertEquals(1, tokens.refreshes)
        assertEquals(OutboxError.UNAUTHORIZED, entry(r.state, "r1").lastError)
        assertTrue(entry(r.state, "r1").nextAttemptAtEpochMs > t0)
    }

    @Test fun accountGonePurgesThatAccountOnly() = runTest {
        val other = queue(result("o1"), userId = "u2")
        val store = Store(OutboxState(queue(result("r1"), result("r2")).entries + other.entries))
        val tokens = Tokens()
        val r = run(store, tokens) { UploadHttpReply(401, """{"error":"account_gone","message":"x"}""") }
        assertEquals(UploadStop.AccountGone, r.stop)
        assertEquals(listOf("o1"), r.state.entries.map { it.resultId })
        assertEquals(0, tokens.refreshes)
        assertNull(r.nextRunAtEpochMs)
    }

    @Test fun accountGoneOnTheRetryOrFromRefreshPurges() = runTest {
        var r = run(Store(queue(result("r1")))) { if (it.token == "t1") UploadHttpReply(401) else UploadHttpReply(401, """{"error":"account_gone"}""") }
        assertEquals(UploadStop.AccountGone, r.stop)
        assertTrue(r.state.entries.isEmpty())
        r = run(Store(queue(result("r1"))), Tokens(RefreshOutcome.AccountGone)) { UploadHttpReply(401) }
        assertEquals(UploadStop.AccountGone, r.stop)
        assertTrue(r.state.entries.isEmpty())
    }

    @Test fun aBare401OrA404NeverPurges() = runTest {
        var r = run(Store(queue(result("r1")))) { UploadHttpReply(401, """{"error":"Account_gone"}""") }
        assertEquals(1, r.state.entries.size)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(404, """{"error":"account_gone"}""") }
        assertEquals(1, r.state.entries.size)
    }

    @Test fun refreshSignedOutStopsAndKeepsEntries() = runTest {
        val r = run(Store(queue(result("r1"))), Tokens(RefreshOutcome.SignedOut)) { UploadHttpReply(401) }
        assertEquals(UploadStop.SignedOut, r.stop)
        val e = entry(r.state, "r1")
        assertEquals(0, e.attempts)
        assertFalse(e.held)
        assertEquals(t0, r.state.signedOutAtEpochMs[user])
        assertNull(r.nextRunAtEpochMs)
        assertEquals(1, sent.size)
    }

    @Test fun refreshUnavailableBacksOff() = runTest {
        val r = run(Store(queue(result("r1"))), Tokens(RefreshOutcome.Unavailable)) { UploadHttpReply(401) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(OutboxError.NETWORK, entry(r.state, "r1").lastError)
    }

    @Test fun noTokenSendsNothing() = runTest {
        val store = Store(queue(result("r1")))
        val r = run(store, Tokens(token = null)) { error("no") }
        assertEquals(UploadStop.NoToken, r.stop)
        assertEquals(store.state, r.state)
        assertTrue(sent.isEmpty())
    }

    @Test fun rateLimitedWaitsForRetryAfter() = runTest {
        val r = run(Store(queue(result("r1"), result("r2")))) { UploadHttpReply(429, null, retryAfterSeconds = 120) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(1, sent.size)
        assertEquals(t0 + 120_000, entry(r.state, "r1").nextAttemptAtEpochMs)
        assertEquals(OutboxError.RATE_LIMITED, entry(r.state, "r1").lastError)
        assertEquals(t0 + 120_000, r.nextRunAtEpochMs)
    }

    @Test fun rateLimitedWithoutRetryAfterBacksOffAndAHugeOneIsCapped() = runTest {
        var r = run(Store(queue(result("r1")))) { UploadHttpReply(429) }
        assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(429, retryAfterSeconds = Long.MAX_VALUE) }
        assertEquals(t0 + Outbox.MAX_RETRY_AFTER_MS, entry(r.state, "r1").nextAttemptAtEpochMs)
        assertEquals(t0 + Outbox.MAX_RETRY_AFTER_MS, r.nextRunAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(429, retryAfterSeconds = 0) }
        assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
    }

    @Test fun tooLargeSplitsDownToOneResultThenHoldsIt() = runTest {
        val store = Store(queue(result("a"), result("b"), result("big"), result("c"), result("d")))
        val r = run(store) { if ("big" in it.ids) UploadHttpReply(413) else acceptAll(it.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(listOf("big"), r.state.entries.map { it.resultId })
        assertTrue(entry(r.state, "big").held)
        assertEquals(UploadRunner.TOO_LARGE, entry(r.state, "big").lastError)
        assertTrue(sent.any { it.ids == listOf("big") })
        assertEquals(listOf(5, 2, 3, 1, 2), sent.map { it.ids.size })
        assertEquals(setOf("a", "b", "c", "d"), sent.filter { "big" !in it.ids }.flatMap { it.ids }.toSet())
        assertTrue(sent.all { it.ids.isNotEmpty() })
    }

    @Test fun a400HoldsTheBatchWithItsCode() = runTest {
        var r = run(Store(queue(result("r1"), result("r2")))) { UploadHttpReply(400, """{"error":"unknown_field","message":"m"}""") }
        assertEquals(UploadStop.Held, r.stop)
        assertTrue(r.state.entries.all { it.held && it.lastError == "unknown_field" })
        assertNull("nothing left to retry", r.nextRunAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(400) }
        assertEquals(OutboxError.CLIENT, entry(r.state, "r1").lastError)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(400, """{"error":"Not A Code!"}""") }
        assertEquals(OutboxError.REJECTED, entry(r.state, "r1").lastError)
    }

    @Test fun anotherClientErrorStopsWithoutHoldingAnything() = runTest {
        for (status in listOf(403, 404, 405, 408, 409, 418)) {
            sent.clear()
            val many = queue(*Array(60) { result("r$it") })
            val store = Store(many)
            val r = run(store) { UploadHttpReply(status, """{"error":"not_found"}""") }
            assertEquals(UploadStop.ClientError, r.stop)
            assertEquals(1, sent.size)
            assertEquals("entries unchanged after $status", many, r.state)
            assertEquals(t0 + UploadRunner.CLIENT_ERROR_WAIT_MS, r.nextRunAtEpochMs)
        }
    }

    @Test fun a503HonoursRetryAfterOrBacksOff() = runTest {
        var r = run(Store(queue(result("r1")))) { UploadHttpReply(503, null, retryAfterSeconds = 5) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(t0 + 5_000, entry(r.state, "r1").nextAttemptAtEpochMs)
        assertEquals(OutboxError.SERVER, entry(r.state, "r1").lastError)
        assertEquals(t0 + 5_000, r.nextRunAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(503) }
        assertEquals(t0 + Outbox.BASE_BACKOFF_MS, entry(r.state, "r1").nextAttemptAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(503, retryAfterSeconds = Long.MAX_VALUE) }
        assertEquals(t0 + Outbox.MAX_RETRY_AFTER_MS, r.nextRunAtEpochMs)
    }

    @Test fun aTokenForAnotherAccountIsNeverUsed() = runTest {
        var r = run(Store(queue(result("r1"))), Tokens(token = AccountToken("u2", "t9"))) { error("no") }
        assertEquals(UploadStop.NotAllowed, r.stop)
        assertTrue(sent.isEmpty())
        val tokens = Tokens(refreshedTo = AccountToken("u2", "t9"))
        r = run(Store(queue(result("r1"))), tokens) { UploadHttpReply(401) }
        assertEquals(UploadStop.NotAllowed, r.stop)
        assertEquals(listOf("t1"), sent.map { it.token })
        assertEquals(0, r.state.entries.single().attempts)
    }

    @Test fun anotherAccountSigningInMidRunStopsBeforeTheNextRequest() = runTest {
        val tokens = Tokens()
        val store = Store(queue(*Array(60) { result("r$it") }))
        val r = run(store, tokens) { s -> acceptAll(s.ids).also { tokens.token = AccountToken("u2", "t9") } }
        assertEquals(UploadStop.NotAllowed, r.stop)
        assertEquals(1, sent.size)
        assertEquals(10, r.state.entries.size)
    }

    @Test fun aRuntimeExceptionFromTheSenderIsNoReply() = runTest {
        val r = run(Store(queue(result("r1")))) { throw IllegalStateException("socket") }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(OutboxError.NETWORK, entry(r.state, "r1").lastError)
    }

    @Test fun cancellationPropagatesAndSavesNothing() = runTest {
        val store = Store(queue(result("r1")))
        val before = store.state
        val thrown = try { run(store) { throw kotlinx.coroutines.CancellationException("job cancelled") }; null }
            catch (e: kotlinx.coroutines.CancellationException) { e }
        assertNotNull(thrown)
        assertEquals(0, store.saves)
        assertEquals(before, store.state)
    }

    @Test fun anEntryQueuedMidRunSurvivesAndIsSentInTheSameRun() = runTest {
        val store = Store(queue(result("r1")))
        stored["late"] = result("late")
        val r = run(store) { s ->
            if ("r1" in s.ids) store.state = Outbox.enqueue(store.state, "late", user, on, nowMs = t0)
            acceptAll(s.ids)
        }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(listOf(listOf("r1"), listOf("late")), sent.map { it.ids })
        assertTrue(store.state.entries.isEmpty())
    }

    @Test fun a401OnALaterBatchAfterARefreshBacksOffWithoutASecondRefresh() = runTest {
        val tokens = Tokens()
        var calls = 0
        val r = run(Store(queue(*Array(60) { result("r$it") })), tokens) { s ->
            when (++calls) { 1, 3 -> UploadHttpReply(401); else -> acceptAll(s.ids) }
        }
        assertEquals(UploadStop.Unauthorized, r.stop)
        assertEquals(1, tokens.refreshes)
        assertEquals(3, sent.size)
        assertEquals(10, r.state.entries.count { it.lastError == OutboxError.UNAUTHORIZED })
    }

    @Test fun aFailingPreparerStopsAsPrepareFailed() = runTest {
        for (failure in listOf(IOException("id table"), IllegalStateException("bug"))) {
            val store = Store(queue(result("r1")))
            val r = runner(store, preparer = { _, _ -> throw failure }) { error("no") }.runOnce(store.state, user, { on })
            assertEquals(UploadStop.PrepareFailed, r.stop)
            assertEquals(store.state, r.state)
            assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
        }
        assertTrue(sent.isEmpty())
    }

    @Test fun replyAndTokenNeverPrintTheirContent() {
        assertEquals("UploadHttpReply(status=200)", UploadHttpReply(200, "{\"accepted\":[\"secret\"]}", 5).toString())
        assertFalse(AccountToken("u1", "secret-token").toString().contains("secret"))
    }

    @Test fun serverErrorsAndNoReplyBackOff() = runTest {
        var r = run(Store(queue(result("r1")))) { UploadHttpReply(503) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(OutboxError.SERVER, entry(r.state, "r1").lastError)
        r = run(Store(queue(result("r1")))) { throw IOException("offline") }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(OutboxError.NETWORK, entry(r.state, "r1").lastError)
        assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
        r = run(Store(queue(result("r1")))) { UploadHttpReply(204) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertFalse(entry(r.state, "r1").held)
    }

    @Test fun saveIsCalledAfterEachBatch() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") }))
        val r = run(store) { acceptAll(it.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(listOf(50, 10), sent.map { it.ids.size })
        assertEquals(2, store.saves)
        assertTrue(store.state.entries.isEmpty())
    }

    @Test fun aCrashBetweenBatchesDoesNotResendAcceptedResults() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") }))
        var calls = 0
        val crash = try { run(store) { if (++calls == 1) acceptAll(it.ids) else throw Died() }; null } catch (e: Died) { e }
        assertNotNull(crash)
        assertEquals(10, store.state.entries.size)
        val first = sent.first().ids.toSet()
        sent.clear()
        val r = run(store) { acceptAll(it.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertEquals(10, sent.single().ids.size)
        assertTrue(sent.single().ids.none { it in first })
    }

    @Test fun aFailedSaveStops() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") })).apply { fail = true }
        val r = run(store) { acceptAll(it.ids) }
        assertEquals(UploadStop.SaveFailed, r.stop)
        assertEquals(1, sent.size)
    }

    @Test fun turningConsentOffMidRunStopsAtOnce() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") }))
        var consent = on
        val r = runner(store) { s -> acceptAll(s.ids).also { consent = UploadSettings.OFF } }.runOnce(store.state, user, { consent })
        assertEquals(UploadStop.NotAllowed, r.stop)
        assertEquals(1, sent.size)
        assertEquals(10, r.state.entries.size)
    }

    @Test fun localRejectsAndMissingResultsAreHeldWithoutSending() = runTest {
        val s = queue(result("ok"), result("neg").copy(activeSeconds = -1), result("gone"))
        stored.remove("gone")
        val r = run(Store(s)) { acceptAll(it.ids) }
        assertEquals(listOf("ok"), sent.single().ids)
        assertEquals("negative_number", entry(r.state, "neg").lastError)
        assertEquals(UploadRunner.RESULT_MISSING, entry(r.state, "gone").lastError)
        assertTrue(r.state.entries.all { it.held })
    }

    @Test fun importedPlansUploadSwappedIds() = runTest {
        val r = run(Store(queue(result("r1", "quick-test", "q1", listOf("squat", "side-plank")), result("r2")))) { acceptAll(it.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        val body = sent.single().body
        for (original in listOf("quick-test", "\"q1\"", "squat", "side-plank")) assertFalse(original, body.contains(original))
        assertTrue(body.contains(idMap.table.programmes.getValue("quick-test")))
        assertTrue("built-in ids stay", body.contains("\"programmeId\":\"d28\""))
        assertEquals(listOf("r1", "r2"), sent.single().ids)
    }

    @Test fun replyParsingIsStrictOnTypesAndToleratesUnknownFields() {
        val ok = ResultsReply.parse("""{"accepted":["a"],"duplicate":[],"rejected":[{"resultId":"b","reason":"in_future","x":1}],"v":2}""")
        assertEquals(ResultsReply(listOf("a"), emptyList(), listOf(ResultsReply.Rejection("b", "in_future"))), ok)
        for (bad in listOf(null, " ", "null", "1", "{", """{"accepted":[],"duplicate":[]}""", """{"accepted":[null],"duplicate":[],"rejected":[]}""",
            """{"accepted":[],"duplicate":[],"rejected":["b"]}""", """{"accepted":[],"duplicate":[],"rejected":[{"resultId":1,"reason":"r"}]}""",
            """{"accepted":[],"duplicate":[],"rejected":[{"resultId":"b","reason":null}]}""", "[".repeat(100_000))) {
            assertNull(bad, ResultsReply.parse(bad))
        }
        assertEquals("account_gone", ResultsReply.errorCode("""{"error":"account_gone"}"""))
        assertNull(ResultsReply.errorCode("""{"error":1}"""))
        assertNull(ResultsReply.errorCode("<html>"))
    }

    private fun reply200(accepted: List<String> = emptyList(), duplicate: List<String> = emptyList(), full: List<String> = emptyList()) =
        UploadHttpReply(200, """{"accepted":[${accepted.joinToString(",") { "\"$it\"" }}],"duplicate":[${duplicate.joinToString(",") { "\"$it\"" }}],""" +
            """"rejected":[${full.joinToString(",") { "{\"resultId\":\"$it\",\"reason\":\"storage_full\"}" }}]}""")

    @Test fun aPartialStorageFullIn200KeepsTheRestAsStorageFullAndSendsNoMore() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") }))
        val r = run(store) { s -> reply200(accepted = s.ids.take(2), full = s.ids.drop(2)) }
        assertEquals(UploadStop.StorageFull, r.stop)
        assertEquals("the second batch is never sent", 1, sent.size)
        assertNull(r.nextRunAtEpochMs)
        assertEquals(58, r.state.entries.size)
        val full = r.state.entries.filter { it.storageFull }
        assertEquals(48, full.size)
        assertTrue(full.all { !it.held && it.lastError == OutboxError.STORAGE_FULL })
        assertTrue(r.state.entries.filterNot { it.storageFull }.all { it.lastError == null && it.attempts == 0 })
        now += Outbox.MAX_RETRY_AFTER_MS
        val again = run(store) { error("must not send while storage is full") }
        assertEquals(UploadStop.NothingDue, again.stop)
        assertNull(again.nextRunAtEpochMs)
    }

    @Test fun aWhole403StorageFullKeepsTheBatchAsStorageFull() = runTest {
        val store = Store(queue(*Array(60) { result("r$it") }))
        val r = run(store) { UploadHttpReply(403, """{"error":"storage_full","message":"m"}""") }
        assertEquals(UploadStop.StorageFull, r.stop)
        assertEquals(1, sent.size)
        assertNull(r.nextRunAtEpochMs)
        assertEquals(50, r.state.entries.count { it.storageFull && !it.held && it.attempts == 0 }) // a cap, not a failed try
        assertEquals(10, r.state.entries.count { !it.storageFull && it.attempts == 0 })
        assertEquals(UploadStop.NothingDue, run(store) { error("no") }.stop)
    }

    @Test fun a403WithoutTheStorageFullCodeIsUnchanged() = runTest {
        // A 403 with no code at all is the CDN's limit (ET-99), not this case.
        for (body in listOf("""{"error":"forbidden"}""", """{"error":"storage_full_x"}""", """{"error":"Forbidden"}""")) {
            sent.clear()
            val q = queue(result("r1"))
            val r = run(Store(q)) { UploadHttpReply(403, body) }
            assertEquals(UploadStop.ClientError, r.stop)
            assertEquals(q, r.state)
            assertEquals(t0 + UploadRunner.CLIENT_ERROR_WAIT_MS, r.nextRunAtEpochMs)
        }
    }

    private val bare403Bodies = listOf(null, "", "<html><body>403 Forbidden</body></html>", "{}", """{"message":"x"}""", """{"error":null}""",
        """{"error":""}""")

    @Test fun aBare403BacksOffLikeA429WithNoRetryAfterAndKeepsEverything() = runTest {
        val want = run(Store(queue(result("r1"), result("r2")))) { UploadHttpReply(429) }
        for (body in bare403Bodies) {
            sent.clear()
            val store = Store(queue(result("r1"), result("r2")))
            val r = run(store) { UploadHttpReply(403, body) }
            assertEquals("body=$body", UploadStop.Waiting, r.stop)
            assertEquals("body=$body", want.state, r.state)
            assertEquals("body=$body", want.nextRunAtEpochMs, r.nextRunAtEpochMs)
            assertEquals(t0 + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
            assertEquals(listOf("r1", "r2"), r.state.entries.map { it.resultId })
            assertTrue(r.state.entries.none { it.held || it.storageFull })
            assertEquals(OutboxError.RATE_LIMITED, entry(r.state, "r1").lastError)
            assertEquals(1, sent.size)
        }
    }

    @Test fun aBare403NeverGivesUpAcrossManyTries() = runTest {
        val store = Store(queue(result("r1")))
        repeat(12) {
            now = maxOf(now, store.state.entries.single().nextAttemptAtEpochMs ?: now)
            val r = run(store) { UploadHttpReply(403, "") }
            assertEquals(UploadStop.Waiting, r.stop)
        }
        assertEquals(listOf("r1"), store.state.entries.map { it.resultId })
        assertFalse(store.state.entries.single().held)
    }

    @Test fun a403WithAJsonCodeKeepsItsOldMeaningOnResults() = runTest {
        val full = run(Store(queue(result("r1")))) { UploadHttpReply(403, """{"error":"storage_full","message":"m"}""") }
        assertEquals(UploadStop.StorageFull, full.stop)
        for (code in listOf("too_many_programmes", "forbidden", "no_account")) {
            val r = run(Store(queue(result("r1")))) { UploadHttpReply(403, """{"error":"$code"}""") }
            assertEquals(code, UploadStop.ClientError, r.stop)
            assertEquals(t0 + UploadRunner.CLIENT_ERROR_WAIT_MS, r.nextRunAtEpochMs)
        }
    }

    @Test fun anAllDuplicates200AtTheCapDrainsNormally() = runTest {
        val r = run(Store(queue(result("a"), result("b")))) { s -> reply200(duplicate = s.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertTrue(r.state.entries.isEmpty())
    }

    @Test fun aDailyCap429WithA24HourRetryAfterWaitsTheFullDay() = runTest {
        val r = run(Store(queue(result("r1")))) { UploadHttpReply(429, retryAfterSeconds = 24L * 60 * 60) }
        assertEquals(UploadStop.Waiting, r.stop)
        assertEquals(t0 + Outbox.MAX_RETRY_AFTER_MS, entry(r.state, "r1").nextAttemptAtEpochMs)
        assertEquals(t0 + Outbox.MAX_RETRY_AFTER_MS, r.nextRunAtEpochMs)
        assertTrue(Outbox.dueFor(r.state, user, on, t0 + Outbox.MAX_RETRY_AFTER_MS - 1).isEmpty())
        assertEquals(1, Outbox.dueFor(r.state, user, on, t0 + Outbox.MAX_RETRY_AFTER_MS).size)
    }

    @Test fun releasedStorageFullResultsAreSentOnceMore() = runTest {
        val store = Store(queue(result("a"), result("b")))
        run(store) { UploadHttpReply(403, """{"error":"storage_full"}""") }
        store.state = Outbox.releaseStorageFull(store.state)
        assertTrue(store.state.entries.none { it.storageFull })
        val r = run(store) { s -> reply200(accepted = s.ids) }
        assertEquals(UploadStop.Drained, r.stop)
        assertTrue(r.state.entries.isEmpty())
        assertEquals(2, sent.size)
    }
}
