package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.ProgressExport
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ET-97: days-done floor hardening after ET-96. Injected time, synthetic ids only. */
class DaysDoneFloorHardeningTest {
    private val dir = Files.createTempDirectory("ddharden").toFile()
    private val t0 = 1_767_000_000_000L
    private val hour = 3_600_000L
    private val day = 24 * hour
    private val capped = day - 1000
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
    private fun err(code: String, dateMs: Long? = null) = UploadHttpReply(400, """{"error":"$code"}""", null, dateMs)
    private suspend fun seed(ms: Long?, at: Long?) { store.apply { it.copy(serverSeenMs = ms, serverSeenAtMs = at) } }

    // ---- 1. a clear queued while an older unanswered stamp U and a batch B in flight

    /** U never answered, then B goes out and (inside its send) a Clear all is queued; returns U and B. */
    private suspend fun clearQueuedDuringB(): Pair<Long, Long> {
        agree()
        now = t0 + 2 * hour
        queue(1)
        duringSend = { duringSend = {}; throw IOException("no reply") }
        assertEquals(DaysDoneStop.Waiting, run().stop)
        val u = t0 + 2 * hour
        assertEquals(u, rec()!!.sendingMs)
        now = t0 + 3 * hour
        queue(2)
        store.apply { DaysDone.clearWait(it, "u1") }
        duringSend = { duringSend = {}; clearAll() }
        return u to (t0 + 3 * hour)
    }

    @Test fun aRefusedBatchInFlightLeavesTheOlderUnansweredStampFlooringTheClear() = runBlocking {
        val (u, b) = clearQueuedDuringB()
        replies += err("bad_day")
        assertEquals(DaysDoneStop.Drained, run().stop)
        val c = rec()!!.clears.single()
        assertEquals(u, c.unansweredFloorMs)
        assertNull(c.sendingFloorMs)
        assertNull(c.floorMs)
        // A later re-stamp never goes below min(U, cap): U for a server time near it, the cap for one far below.
        assertEquals(u, DaysDone.restampAt(store.state()!!, "u1", "p28", "p28", t0))
        val far = t0 - 10 * day
        assertEquals(far + capped, DaysDone.restampAt(store.state()!!, "u1", "p28", "p28", far))
        assertTrue(b > u)
    }

    @Test fun anAcceptedBatchInFlightFloorsTheClearAsBefore() = runBlocking {
        val (u, b) = clearQueuedDuringB()
        assertEquals(DaysDoneStop.Drained, run().stop)
        val c = rec()!!.clears.single()
        assertEquals(b, c.floorMs)
        assertTrue(c.clearedAtEpochMs >= b)
        assertNull(c.sendingFloorMs)
        assertEquals(u, c.unansweredFloorMs)
    }

    @Test fun theBatchInFlightIsKeptApartFromTheOlderUnansweredStampOnTheClear() {
        val r = DaysDoneRecord("u1", "p28", unansweredMs = t0 + hour, sendingMs = t0 + 2 * hour)
        val c = DaysDone.clearAll(DaysDoneState(records = listOf(r)), "u1", mapOf("p28" to "p28"), t0).records.single().clears.single()
        assertEquals(t0 + hour, c.unansweredFloorMs)
        assertEquals(t0 + 2 * hour, c.sendingFloorMs)
        assertEquals(t0 + 2 * hour, c.clearedAtEpochMs)
    }

    @Test fun aRestampNeverGoesBelowTheCappedOlderStampWhenTheBatchIsRefused() {
        val u = t0 + 100 * hour
        val r = DaysDoneRecord("u1", "p28", unansweredMs = u, sendingMs = u + hour)
        var s = DaysDone.clearAll(DaysDoneState(records = listOf(r)), "u1", mapOf("p28" to "p28"), t0)
        val req = DaysDoneRequest.Changes("p28", ProgressExport.stamped(listOf(ProgressExport.Stamped(1, true, u + hour))).single())
        s = DaysDone.dropped(s, "u1", req, t0)
        val c = s.records.single().clears.single()
        assertNull(c.sendingFloorMs)
        assertEquals(t0 + capped, c.unansweredFloorMs) // U itself capped
        val server = t0 - 2 * hour
        assertEquals(minOf(u, server + capped), DaysDone.restampAt(s, "u1", "p28", "p28", server))
    }

    // ---- 2. caps are server time + 24 h - 1 s

    @Test fun unansweredStampsAreCappedOneSecondUnderTwentyFourHoursAhead() {
        val r = DaysDoneRecord("u1", "p28", unansweredMs = t0 + 90 * hour, sendingMs = t0 + 100 * hour)
        val c = DaysDone.clearAll(DaysDoneState(records = listOf(r)), "u1", mapOf("p28" to "p28"), t0).records.single().clears.single()
        assertEquals(t0 + day - 1000, c.unansweredFloorMs)
        assertEquals(t0 + day - 1000, c.sendingFloorMs)
        assertEquals(t0 + day - 1000, c.clearedAtEpochMs)
        assertEquals(1000L, DaysDone.CAP_ROOM_MS)
    }

    @Test fun aRestampKeepsChangesMovedToSPlusOneWithinServerPlusTwentyFourHours() {
        val server = t0 - 2 * hour
        var s = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sendingMs = t0 + 100 * hour)))
        s = DaysDone.clearAll(s, "u1", mapOf("p28" to "p28"), t0)
        s = DaysDone.noticed(s, "u1", "p28", setOf(1, 2), t0)
        s = DaysDone.restampClear(s, "u1", "p28", "p28", DaysDone.CLOCK_CODE, server)
        val r = s.records.single()
        assertEquals(server + capped, r.clears.single().clearedAtEpochMs)
        assertTrue(r.pending.isNotEmpty())
        assertTrue(r.pending.all { it.changedAtEpochMs == server + capped + 1 && it.changedAtEpochMs <= server + day })
    }

    // ---- 3. an accepted clear caps the earlier unanswered stamps it settles

    private fun accepted(c: PendingClear, serverSeen: Long?): DaysDoneRecord {
        val s = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", clears = listOf(c))), serverSeenMs = serverSeen)
        return DaysDone.sent(s, "u1", DaysDoneRequest.Clear("p28", c), t0).records.single()
    }

    @Test fun anAcceptedClearCapsTheEarlierUnansweredStampOfTheClearsItSettles() {
        val r = accepted(PendingClear("p28", t0, sentMs = t0 + 100 * hour), serverSeen = t0)
        assertEquals(t0 + capped, r.clearedMs)
        assertEquals(t0 + capped, r.sentMaxMs)
    }

    @Test fun theAcceptedStampItselfIsNeverCapped() {
        val r = accepted(PendingClear("p28", t0 + 100 * hour, sentMs = t0 + 50 * hour), serverSeen = t0)
        assertEquals(t0 + 100 * hour, r.clearedMs)
        assertEquals(t0 + 100 * hour, r.sentMaxMs)
    }

    @Test fun anEarlierStampBelowTheCapIsKeptUnchanged() {
        val r = accepted(PendingClear("p28", t0, sentMs = t0 + 2 * hour), serverSeen = t0)
        assertEquals(t0 + 2 * hour, r.clearedMs)
    }

    // ---- 4. server Date bounding

    private val ref = t0
    private val five = DaysDone.SERVER_RISE_MARGIN_MS

    @Test fun boundedFirstDateIsTakenAsIsAndWithoutAReference() {
        assertEquals(ref + 100 * day, DaysDone.boundedServerMs(null, null, ref + 100 * day, t0))
        assertEquals(ref + 100 * day, DaysDone.boundedServerMs(ref, null, ref + 100 * day, t0)) // old saved state
    }

    @Test fun boundedDateAboveReferencePlusElapsedPlusFiveMinutesIsClamped() {
        val at = t0; val nowMs = t0 + hour
        val limit = ref + hour + five
        assertEquals(limit, DaysDone.boundedServerMs(ref, at, limit, nowMs))
        assertEquals(limit, DaysDone.boundedServerMs(ref, at, limit + 1, nowMs))
        assertEquals(limit, DaysDone.boundedServerMs(ref, at, ref + 50 * hour, nowMs))
    }

    @Test fun boundedLaterLowerDateIsUsed() {
        assertEquals(ref - hour, DaysDone.boundedServerMs(ref, t0, ref - hour, t0 + 10 * 60_000))
    }

    @Test fun boundedRecoversAfterTwentyFourHoursOfPhoneTimeOrAPhoneClockMovedBack() {
        val high = ref + 500 * hour
        assertEquals(ref + hour + five, DaysDone.boundedServerMs(ref, t0, high, t0 + hour)) // control: still clamped
        assertEquals(high, DaysDone.boundedServerMs(ref, t0, high, t0 + DaysDone.SERVER_RECHECK_MS + 1))
        assertEquals(ref + DaysDone.SERVER_RECHECK_MS + five, DaysDone.boundedServerMs(ref, t0, high, t0 + DaysDone.SERVER_RECHECK_MS))
        assertEquals(high, DaysDone.boundedServerMs(ref, t0 + 10 * hour, high, t0)) // phone clock moved back
    }

    @Test fun theFirstDateOfARunIsSavedWithTheTimeOnThePhone() = runBlocking {
        agree()
        now = t0 + 10 * hour // a fast phone
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + 10 * hour, t0), stamps("clear"))
        assertEquals(t0, store.state()!!.serverSeenMs)
        assertEquals(t0 + 10 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aDateAboveTheBoundDecidesAtTheBoundAndIsNotSavedAsTheReference() = runBlocking {
        agree()
        now = t0 + 10 * hour
        seed(t0, now)
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0 + 100 * hour)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + 10 * hour, t0 + five), stamps("clear")) // re-stamped to the clamped Date
        assertEquals(t0, store.state()!!.serverSeenMs)
        assertEquals(t0 + 10 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aLowerDateLaterInTheRunIsNotSavedAsTheReference() = runBlocking {
        agree()
        queue(1, p = "p28"); queue(1, p = "p29")
        replies += UploadHttpReply(200, "{}", null, t0 + 2 * hour)
        replies += UploadHttpReply(200, "{}", null, t0 + hour)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(2, sent.size)
        assertEquals(t0 + 2 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0, store.state()!!.serverSeenAtMs)
    }

    @Test fun onlyADateWithinTheWindowReplacesTheReference() {
        val nowMs = t0 + hour
        val expected = ref + hour
        assertTrue(DaysDone.newServerReference(ref, t0, expected, nowMs))
        assertTrue(DaysDone.newServerReference(ref, t0, expected - five, nowMs))
        assertTrue(DaysDone.newServerReference(ref, t0, expected + five, nowMs))
        assertFalse(DaysDone.newServerReference(ref, t0, expected - five - 1, nowMs)) // low: used, not saved
        assertFalse(DaysDone.newServerReference(ref, t0, expected + five + 1, nowMs)) // high: clamped, not saved
        assertTrue(DaysDone.newServerReference(null, null, ref - day, nowMs))
        assertTrue(DaysDone.newServerReference(ref, t0, ref - day, t0 + DaysDone.SERVER_RECHECK_MS + 1))
        assertTrue(DaysDone.newServerReference(ref, nowMs + 1, ref - day, nowMs)) // phone clock moved back
    }

    @Test fun aLowDateThenACorrectOneInOneRunUsesTheCorrectOneUnclamped() = runBlocking {
        agree()
        seed(t0, t0)
        queue(1, p = "p28"); queue(1, p = "p29"); queue(1, p = "p30")
        duringSend = { now += hour }
        replies += UploadHttpReply(200, "{}", null, t0 + hour) // as expected
        replies += UploadHttpReply(200, "{}", null, t0 - hour) // low (stale cached Date)
        replies += UploadHttpReply(200, "{}", null, t0 + 3 * hour) // correct again
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(3, sent.size)
        // Had the low one become the reference, this one would be clamped to t0 - hour + 1 h + 5 min and not saved.
        assertEquals(t0 + 3 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0 + 3 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aLowDateDecidesItsRunsRestampButDoesNotLowerTheReference() = runBlocking {
        agree()
        now = t0 + 10 * hour
        seed(t0 + 10 * hour, now)
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0) // the server's clock is 10 h behind the saved reference
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf(t0 + 10 * hour, t0), stamps("clear")) // the in_future refusal resolves at the low Date
        assertEquals(t0 + 10 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0 + 10 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aLowDateInOneRunDoesNotClampACorrectOneInTheNext() = runBlocking {
        agree()
        seed(t0, t0)
        now = t0 + hour
        queue(1)
        replies += UploadHttpReply(200, "{}", null, t0 - 5 * hour)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(t0, store.state()!!.serverSeenMs)
        assertEquals(t0, store.state()!!.serverSeenAtMs)
        now = t0 + 2 * hour
        queue(1, 2)
        replies += UploadHttpReply(200, "{}", null, t0 + 2 * hour)
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(t0 + 2 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0 + 2 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aHighDateIsTakenAsIsAfterTwentyFourHoursOfPhoneTime() = runBlocking {
        agree()
        seed(t0, t0)
        now = t0 + 25 * hour
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0 + 30 * hour)
        run()
        assertEquals(t0 + 30 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0 + 25 * hour, store.state()!!.serverSeenAtMs)
    }

    @Test fun aHighDateIsTakenAsIsAfterThePhoneClockMovedBack() = runBlocking {
        agree()
        seed(t0, t0 + 10 * hour)
        now = t0
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0 + 80 * hour)
        run()
        assertEquals(t0 + 80 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0, store.state()!!.serverSeenAtMs)
    }

    @Test fun oldSavedStateWithoutAPhoneTimeTakesTheDateAsIs() = runBlocking {
        agree()
        now = t0 + 10 * hour
        seed(t0, null)
        clearAll()
        replies += err(DaysDone.CLOCK_CODE, t0 + 100 * hour)
        run()
        assertEquals(t0 + 100 * hour, store.state()!!.serverSeenMs)
        assertEquals(t0 + 10 * hour, store.state()!!.serverSeenAtMs)
    }

    // ---- 7. stamps strictly increase after an accepted clear ahead of the phone clock

    @Test fun severalChangesLiftedInOneSaveStrictlyIncreaseInQueueOrder() {
        val s0 = t0 + 24 * hour
        val state = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", sentMaxMs = s0, clearedMs = s0)))
        val pending = DaysDone.noticed(state, "u1", "p28", setOf(1, 2, 3), t0).records.single().pending
        assertEquals(3, pending.size)
        assertEquals(listOf(s0 + 1, s0 + 2, s0 + 3), pending.map { it.changedAtEpochMs })
    }

    @Test fun aDayChangedAgainAfterBeingSentAtSPlusOneGoesAtSPlusTwo() = runBlocking {
        agree()
        now = t0 + 24 * hour
        queue(1); run()
        now = t0
        clearAll(); run()
        val s = t0 + 24 * hour
        sent.clear()
        queue(2)
        assertEquals(listOf(PendingDay(2, true, s + 1)), rec()!!.pending)
        run()
        assertEquals(listOf(s + 1), stamps("changes"))
        queue() // day 2 no longer done, noticed at t0
        assertEquals(listOf(PendingDay(2, false, s + 2)), rec()!!.pending)
        run()
        assertEquals(listOf(s + 1, s + 2), stamps("changes"))
    }

    @Test fun aDayChangedAgainAfterAnUnansweredSendAtSPlusOneGoesAtSPlusTwo() = runBlocking {
        agree()
        now = t0 + 24 * hour
        queue(1); run()
        now = t0
        clearAll(); run()
        val s = t0 + 24 * hour
        sent.clear()
        queue(2)
        duringSend = { duringSend = {}; throw IOException("no reply") }
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(s + 1, rec()!!.sendingMs)
        queue() // day 2 no longer done, before the phone clock reaches S
        assertEquals(listOf(PendingDay(2, false, s + 2)), rec()!!.pending)
        store.apply { DaysDone.clearWait(it, "u1") }
        run()
        assertEquals(listOf(s + 1, s + 2), stamps("changes"))
    }

    @Test fun aLostBatchFarAheadLiftsNewChangesOnlyToTheCap() {
        val s0 = t0 + hour
        val r = DaysDoneRecord("u1", "p28", sentMaxMs = s0, clearedMs = s0, unansweredMs = s0 + 100 * hour, sendingMs = s0 + 90 * hour)
        val pending = DaysDone.noticed(DaysDoneState(records = listOf(r), serverSeenMs = t0), "u1", "p28", setOf(1, 2), t0).records.single().pending
        assertEquals(listOf(s0 + capped + 1, s0 + capped + 2), pending.map { it.changedAtEpochMs })
        assertTrue(pending.all { it.changedAtEpochMs <= s0 + day })
    }

    // ---- format

    @Test fun anOldFileWithoutTheNewFieldsDecodes() {
        val old = """{"records":[{"userId":"u1","programmeId":"p28","clears":[{"pathId":"p28","clearedAtEpochMs":5,"unansweredFloorMs":7}]}],"serverSeenMs":1767000000000}"""
        File(dir, DaysDoneStore.FILE).writeText(old)
        val s = runBlocking { DaysDoneStore(dir, nowMs = { now }).state() }!!
        assertNull(s.serverSeenAtMs)
        assertEquals(1_767_000_000_000L, s.serverSeenMs)
        val c = s.records.single().clears.single()
        assertNull(c.sendingFloorMs)
        assertEquals(7L, c.unansweredFloorMs)
    }

    @Test fun theNewFieldsRoundTripThroughTheStore() = runBlocking {
        val c = PendingClear("p28", 5, unansweredFloorMs = 7, sendingFloorMs = 9)
        val state = DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", clears = listOf(c))), serverSeenMs = t0, serverSeenAtMs = t0 + 3)
        assertNotNull(store.apply { state })
        val back = DaysDoneStore(dir, nowMs = { now }).state()
        assertEquals(state, back)
        assertTrue(File(dir, DaysDoneStore.FILE).readText().contains("sendingFloorMs"))
    }
}
