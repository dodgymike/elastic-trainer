package com.elasticninja.trainer.upload

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ET-96: a Delete all progress clear is never stamped below a stamp this phone already sent. Injected time, synthetic ids. */
class DaysDoneClearFloorTest {
    private val dir = Files.createTempDirectory("ddfloor").toFile()
    private val t0 = 1_767_000_000_000L
    private val hour = 3_600_000L
    private var now = t0
    private val store = DaysDoneStore(dir, nowMs = { now })
    private val settings = UploadSettingsStore(File(dir, "settings"), nowMs = { now })
    private val sent = mutableListOf<String>()
    private val replies = ArrayDeque<UploadHttpReply>()
    private var duringSend: suspend () -> Unit = {}

    private val tokens = object : UploadTokens {
        override suspend fun accessToken() = AccountToken("u1", "t-u1")
        override suspend fun refreshAfter401() = RefreshOutcome.Unavailable
    }
    private val sender = object : ProgressSender {
        override suspend fun changes(pathId: String, body: String, accessToken: String) = record("changes $pathId $body")
        override suspend fun clear(pathId: String, body: String, accessToken: String) = record("clear $pathId $body")
        private suspend fun record(s: String): UploadHttpReply { sent += s; duringSend(); return replies.removeFirstOrNull() ?: UploadHttpReply(200, "{}") }
    }
    private val runner = DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { it }, sendDaysDone = true)

    @After fun tearDown() { dir.deleteRecursively() }

    private suspend fun agree() { settings.enable("u1", afterRun = false); settings.acceptDaysDone("u1") }
    private suspend fun queue(vararg days: Int, p: String = "p28") { store.apply { DaysDone.noticed(it, "u1", p, days.toSet(), now) } }
    private suspend fun clearAll(p: String = "p28") { store.apply { DaysDone.clearAll(it, "u1", mapOf(p to p), now) } }
    private suspend fun run() = runner.runOnce("u1") { settings.get() }
    private suspend fun rec(p: String = "p28") = store.state()!!.records.singleOrNull { it.userId == "u1" && it.programmeId == p }
    private fun stamps(kind: String) = sent.filter { it.startsWith(kind) }.flatMap { Regex("""(?:changedAtEpochMs|clearedAtEpochMs)":(\d+)""").findAll(it).map { m -> m.groupValues[1].toLong() }.toList() }

    /** Days sent and accepted at a stamp 24 h ahead, then the clock corrected back to [t0]. */
    private suspend fun fastThenCorrected(): Long {
        agree()
        now = t0 + 24 * hour
        queue(1)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + 24 * hour), stamps("changes"))
        sent.clear()
        now = t0
        return t0 + 24 * hour
    }

    // ---- a. fast then corrected

    @Test fun aFastClockThenCorrectedStampsTheFirstClearAtTheFloorNotNow() = runBlocking {
        val floor = fastThenCorrected()
        clearAll()
        assertEquals(floor, rec()!!.clears.single().clearedAtEpochMs)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf("clear p28 {\"clearedAtEpochMs\":$floor}"), sent) // the first request, no 400 needed
    }

    // ---- b. lost reply

    @Test fun aBatchWithNoReplyFloorsTheNextClearAndItsStampWasSavedBeforeTheSend() = runBlocking {
        agree()
        now = t0 + 2 * hour
        queue(1, 2)
        var heldWhenSent: Long? = null
        duringSend = { heldWhenSent = rec()?.sendingMs; duringSend = {}; throw IOException("no reply") }
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(t0 + 2 * hour, heldWhenSent) // in the file when the transport was called
        assertEquals(t0 + 2 * hour, rec()!!.sendingMs)
        now = t0; clearAll(); sent.clear()
        store.apply { DaysDone.clearWait(it, "u1") }
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + 2 * hour), stamps("clear")) // not t0
    }

    @Test fun aBatchAnswered5xxFloorsTheNextClear() = runBlocking {
        agree()
        now = t0 + 2 * hour
        queue(1)
        replies += UploadHttpReply(503, null, 5)
        assertEquals(DaysDoneStop.Waiting, run().stop)
        now = t0; clearAll(); sent.clear()
        store.apply { DaysDone.clearWait(it, "u1") }
        run()
        assertEquals(listOf(t0 + 2 * hour), stamps("clear"))
    }

    // ---- c. an accepted clear's stamp floors the next clear

    @Test fun anAcceptedRaisedClearFloorsTheNextClearOnASlowerClock() = runBlocking {
        val s = fastThenCorrected()
        clearAll(); run()
        assertEquals(listOf(s), stamps("clear"))
        assertEquals(emptyList<PendingClear>(), rec()!!.clears)
        sent.clear()
        now = t0 - hour
        clearAll()
        assertEquals(s, rec()!!.clears.single().clearedAtEpochMs)
        run()
        assertEquals(listOf(s), stamps("clear"))
    }

    // ---- d. a normal clock is unchanged

    @Test fun aFloorBelowNowLeavesTheClearAtNowAndLaterChangesAsTheyWere() = runBlocking {
        agree()
        queue(1); run() // accepted at t0
        sent.clear()
        now = t0 + hour
        clearAll()
        val c = rec()!!.clears.single()
        assertEquals(t0 + hour, c.clearedAtEpochMs)
        assertEquals(t0, c.floorMs)
        now += 1000
        queue(3)
        assertEquals(listOf(PendingDay(3, true, t0 + hour + 1000)), rec()!!.pending)
        run()
        assertEquals(listOf(t0 + hour), stamps("clear"))
        assertEquals(listOf(t0 + hour + 1000), stamps("changes"))
    }

    // ---- e. pending ordering

    @Test fun changesNoticedAfterTheClearGoStampedAfterItWhileItWaitsAndAfterItWasAccepted() = runBlocking {
        val s = fastThenCorrected()
        clearAll()
        queue(2) // the clock still says t0, under the clear's stamp
        assertEquals(listOf(PendingDay(2, true, s + 1)), rec()!!.pending)
        run()
        assertEquals(listOf(s), stamps("clear"))
        assertEquals(listOf(s + 1), stamps("changes"))
        sent.clear()
        queue(2, 5) // after the clear was accepted: stamped t0 by the clock, it goes after day 2's s + 1 (ET-97)
        assertEquals(listOf(PendingDay(5, true, s + 2)), rec()!!.pending)
        run()
        assertEquals(listOf(s + 2), stamps("changes"))
    }

    @Test fun aClearAtLongMaxDoesNotOverflowItsPendingChanges() {
        val r = DaysDoneRecord("u1", "p28", clears = listOf(PendingClear("p28", Long.MAX_VALUE, floorMs = Long.MAX_VALUE)))
        val s = DaysDone.noticed(DaysDoneState(records = listOf(r)), "u1", "p28", setOf(1), t0)
        assertEquals(listOf(PendingDay(1, true, Long.MAX_VALUE)), s.records.single().pending)
        val accepted = DaysDone.sent(s, "u1", DaysDoneRequest.Clear("p28", r.clears.single()), t0)
        val again = DaysDone.noticed(accepted, "u1", "p28", setOf(1, 2), t0)
        assertTrue(again.records.single().pending.all { it.changedAtEpochMs == Long.MAX_VALUE })
    }

    // ---- f. state round trip

    @Test fun theNewFieldsSurviveTheStoreAndAnOldFileStillLoads() = runBlocking {
        val state = DaysDoneState(records = listOf(DaysDoneRecord(
            "u1", "p28", sent = setOf(1), pending = listOf(PendingDay(2, true, 9)),
            clears = listOf(PendingClear("p28", 8, floorMs = 7, sentMs = 8)), sentMaxMs = 6, sendingMs = 5, clearedMs = 4,
        )))
        store.apply { state }
        assertEquals(state, DaysDoneStore(dir).state())
        val raised = DaysDone.clearAll(DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sentMaxMs = t0 + 24 * hour))), "u1", mapOf("p28" to "p28"), t0)
        store.apply { raised }
        assertEquals(raised, DaysDoneStore(dir).state())
        File(dir, DaysDoneStore.FILE).writeText("""{"records":[{"userId":"u1","programmeId":"p28","sent":[1],"sentMaxMs":3,"clears":[{"pathId":"p28","clearedAtEpochMs":5}]}]}""")
        val old = DaysDoneStore(dir).state()!!.records.single()
        assertEquals(setOf(1), old.sent)
        assertNull(old.sendingMs); assertNull(old.clearedMs); assertNull(old.clears.single().sentMs)
        assertEquals(3L, old.sentMaxMs)
    }

    // ---- g. ET-93 re-stamp

    @Test fun aRestampAfter400NeverGoesBelowTheFloorAndPendingChangesStayAfterIt() = runBlocking {
        agree()
        now = t0 - hour
        queue(1); run() // accepted at t0 - 1 h
        sent.clear()
        now = t0
        clearAll()
        queue(2) // pending at t0
        replies += UploadHttpReply(400, """{"error":"stamp_too_far"}""", null, t0 - 5 * hour)
        run()
        assertEquals(listOf(t0, t0 - hour), stamps("clear")) // re-stamped to the floor, not the server's t0 - 5 h
        assertEquals(listOf(t0), stamps("changes"))
    }

    @Test fun restampAtIsFlooredAndMovesPendingChangesJustAfterIt() {
        var s = DaysDone.clearAll(DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sentMaxMs = t0))), "u1", mapOf("p28" to "p28"), t0 + 10)
        s = DaysDone.noticed(s, "u1", "p28", setOf(4), t0 + 20)
        assertEquals(t0, DaysDone.restampAt(s, "u1", "p28", "p28", t0 - 50 * hour))
        val r = DaysDone.restampClear(s, "u1", "p28", "p28", "stamp_too_far", t0 - 50 * hour).records.single()
        assertEquals(t0, r.clears.single().clearedAtEpochMs)
        assertEquals(listOf(PendingDay(4, true, t0 + 20)), r.pending)
        // A pending change at the floor itself goes to floor + 1.
        val s2 = s.copy(records = s.records.map { it.copy(pending = listOf(PendingDay(4, true, t0))) })
        assertEquals(listOf(PendingDay(4, true, t0 + 1)), DaysDone.restampClear(s2, "u1", "p28", "p28", "stamp_too_far", 0).records.single().pending)
    }

    // ---- h. unanswered floors are capped at server time + 24 h; answered ones never

    private val day = 24 * hour
    /** The unanswered cap: server time + 24 h - 1 s (ET-97). */
    private val capped = day - 1000
    private fun err(code: String, dateMs: Long? = null) = UploadHttpReply(400, """{"error":"$code"}""", null, dateMs)

    /** A batch stamped [aheadMs] after t0 goes out and gets no reply; the clock is then corrected to t0. */
    private suspend fun lostBatchThenCorrected(aheadMs: Long) {
        agree()
        now = t0 + aheadMs
        queue(1)
        duringSend = { duringSend = {}; throw IOException("no reply") }
        assertEquals(DaysDoneStop.Waiting, run().stop)
        now = t0
        store.apply { DaysDone.clearWait(it, "u1") }
    }

    @Test fun aLostBatchFromAClock100HoursFastFloorsTheFirstClearAtNowPlus24hAndItIsAccepted() = runBlocking {
        lostBatchThenCorrected(100 * hour)
        assertEquals(t0 + 100 * hour, rec()!!.sendingMs)
        clearAll(); sent.clear()
        assertEquals(t0 + capped, rec()!!.clears.single().clearedAtEpochMs) // not t0 + 100 h
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + capped), stamps("clear"))
        assertEquals(emptyList<PendingClear>(), rec()?.clears.orEmpty())
    }

    @Test fun anInFutureRefusalOfACappedUnansweredFloorIsRestampedWithinServerTimePlus24hAndResolves() = runBlocking {
        lostBatchThenCorrected(100 * hour)
        clearAll(); sent.clear()
        queue(2) // held behind the clear
        val server = t0 - 2 * hour // the phone is 2 h fast: the clear at t0 + 24 h is over the server's limit
        replies += err(DaysDone.CLOCK_CODE, server)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + capped, server + capped), stamps("clear")) // re-stamped to the server's limit, then accepted
        assertEquals(emptyList<PendingClear>(), rec()?.clears.orEmpty()) // not held forever
        assertEquals(1, stamps("changes").size) // the held change went after the clear
        assertTrue(stamps("changes").all { it <= server + day + 1 })
    }

    @Test fun aRestampedCappedFloorIsAtMostServerTimePlus24h() {
        val server = t0 - 2 * hour
        var s = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sendingMs = t0 + 100 * hour)))
        s = DaysDone.clearAll(s, "u1", mapOf("p28" to "p28"), t0)
        s = DaysDone.restampClear(s, "u1", "p28", "p28", DaysDone.CLOCK_CODE, server)
        val c = s.records.single().clears.single()
        assertEquals(server + capped, c.clearedAtEpochMs)
        assertTrue(c.sendingFloorMs!! <= server + capped)
    }

    @Test fun aRestampLowersPendingChangesLiftedByTheOldFloorButKeepsGenuinelyLaterOnes() {
        val server = t0 - 2 * hour
        var s = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sendingMs = t0 + 100 * hour)))
        s = DaysDone.clearAll(s, "u1", mapOf("p28" to "p28"), t0)
        s = DaysDone.noticed(s, "u1", "p28", setOf(2), t0) // lifted to the old floor + 1
        assertEquals(listOf(PendingDay(2, true, t0 + capped + 1)), s.records.single().pending)
        val r = DaysDone.restampClear(s, "u1", "p28", "p28", DaysDone.CLOCK_CODE, server).records.single()
        assertTrue(r.pending.all { it.changedAtEpochMs <= server + day + 1 })
        // A change genuinely later than the old floor + 1 keeps its stamp.
        val later = t0 + day + 5
        val s2 = s.copy(records = s.records.map { it.copy(pending = listOf(PendingDay(3, true, later))) })
        assertEquals(listOf(PendingDay(3, true, later)), DaysDone.restampClear(s2, "u1", "p28", "p28", DaysDone.CLOCK_CODE, server).records.single().pending)
    }

    @Test fun aBatchWithNoReplyThenTheSameBatchResentAndRefusedLeavesNoFloor() = runBlocking {
        lostBatchThenCorrected(50 * hour)
        now = t0 + 50 * hour // the resend goes out of the same batch (same stamps)
        replies += err("bad_request")
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(2, stamps("changes").size)
        assertEquals(stamps("changes")[0], stamps("changes")[1])
        assertNull(rec()?.sendingMs)
        assertNull(rec()?.unansweredMs)
        now = t0
        clearAll(); sent.clear()
        assertEquals(t0, rec()!!.clears.single().clearedAtEpochMs)
        run()
        assertEquals(listOf(t0), stamps("clear"))
    }

    @Test fun aGivenUpClearKeepsTheFloorOfTheChangesAcceptedBeforeIt() = runBlocking {
        val f = fastThenCorrected()
        clearAll()
        assertEquals(f, rec()!!.clears.single().clearedAtEpochMs)
        store.apply { st -> st.copy(records = st.records.map { r -> r.copy(clears = r.clears.map {
            it.copy(restampedFor = "bad_request", refusals = 40, firstRefusedMs = now - 8 * day, notBeforeEpochMs = null)
        }) }) }
        replies += err("bad_request")
        run()
        assertEquals(setOf("p28"), store.state()!!.clearGivenUp["u1"])
        assertEquals(emptyList<PendingClear>(), rec()!!.clears)
        assertEquals(f, rec()!!.sentMaxMs) // the floor survived the give-up
        sent.clear()
        clearAll()
        assertTrue(rec()!!.clears.single().clearedAtEpochMs >= f)
        run()
        assertTrue(stamps("clear").all { it >= f })
    }

    @Test fun anAnsweredFloorIsNeverCappedEvenWhenServerTimeIsKnownToBeLow() {
        val f = t0 + 100 * hour
        val low = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sentMaxMs = f)), serverSeenMs = t0 - 30 * day)
        val cleared = DaysDone.clearAll(low, "u1", mapOf("p28" to "p28"), t0)
        assertEquals(f, cleared.records.single().clears.single().clearedAtEpochMs)
        assertEquals(f, cleared.records.single().clears.single().floorMs)
        // A re-stamp against an old server time stays at the answered floor too.
        assertEquals(f, DaysDone.restampAt(cleared, "u1", "p28", "p28", t0 - 30 * day))
    }
}
