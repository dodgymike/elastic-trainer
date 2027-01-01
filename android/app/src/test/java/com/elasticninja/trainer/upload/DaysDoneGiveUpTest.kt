package com.elasticninja.trainer.upload

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ET-95: a days-done clear the server keeps refusing is given up after 7 days and 8 holds. Injected time, synthetic ids. */
class DaysDoneGiveUpTest {
    private val dir = Files.createTempDirectory("ddgiveup").toFile()
    private var now = 1_767_000_000_000L
    private val day = 24 * 3_600_000L
    private val store = DaysDoneStore(dir, nowMs = { now })
    private val settings = UploadSettingsStore(File(dir, "settings"), nowMs = { now })
    private var refresh = RefreshOutcome.Unavailable
    private val sent = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private val replies = ArrayDeque<UploadHttpReply>()
    private var onRefused: (suspend () -> Unit)? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val tokens = object : UploadTokens {
        override suspend fun accessToken() = AccountToken("u1", "t-u1")
        override suspend fun refreshAfter401(): RefreshOutcome = refresh
    }
    private val sender = object : ProgressSender {
        override suspend fun changes(pathId: String, body: String, accessToken: String) = record("changes $pathId $body")
        override suspend fun clear(pathId: String, body: String, accessToken: String) = record("clear $pathId $body")
        private fun record(s: String): UploadHttpReply {
            sent += s
            val r = replies.removeFirstOrNull() ?: UploadHttpReply(200, """{"applied":1,"ignored":0}""")
            if (r.status == 400) onRefused?.let { h -> onRefused = null; runBlocking { h() } }
            return r
        }
    }
    private fun runnerWith(flag: Boolean) = DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { pathOf(it) }, log = { logs += it }, sendDaysDone = flag)
    private var pathOf: (String) -> String = { it }
    private val runner = runnerWith(true)

    @After fun tearDown() { scope.cancel(); dir.deleteRecursively() }

    private suspend fun agree() { settings.enable("u1", afterRun = false); settings.acceptDaysDone("u1") }
    private suspend fun clearAll(vararg ids: String) { store.apply { DaysDone.clearAll(it, "u1", ids.associateWith { id -> id }, now) } }
    private suspend fun queue(p: String, vararg days: Int) { store.apply { DaysDone.noticed(it, "u1", p, days.toSet(), now) } }
    private suspend fun run(r: DaysDoneRunner = runner) = r.runOnce("u1") { settings.get() }
    private suspend fun rec(p: String = "p28") = store.state()!!.records.singleOrNull { it.userId == "u1" && it.programmeId == p }
    private suspend fun clear(p: String = "p28") = rec(p)!!.clears.single()
    private fun err(code: String = "stamp_too_far") = UploadHttpReply(400, """{"error":"$code"}""")
    private suspend fun edit(p: String = "p28", f: (PendingClear) -> PendingClear) {
        store.apply { st -> st.copy(records = st.records.map { r -> if (r.programmeId != p) r else r.copy(clears = r.clears.map(f)) }) }
    }
    /** A clear already stamped for the code, refused [refusals] times, first refused [age] ago: its next 400 holds or gives up. */
    private suspend fun seed(refusals: Int, age: Long, p: String = "p28") =
        edit(p) { it.copy(clearedAtEpochMs = now - 72 * 3_600_000L, restampedFor = "stamp_too_far", refusals = refusals, firstRefusedMs = now - age, notBeforeEpochMs = null) }
    private suspend fun givenUp() = store.state()!!.clearGivenUp.keys

    // ---- the thresholds

    @Test fun noGiveUpBeforeSevenDaysHoweverManyRefusals() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 40, age = 7 * day - 1)
        replies += err()
        run()
        assertEquals(41, clear().refusals)
        assertEquals(emptySet<String>(), givenUp())
        assertEquals("upload: days_done_clear_held stamp_too_far", logs.last())
    }

    @Test fun noGiveUpBeforeEightHoldsEvenAfterSevenDays() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 6, age = 30 * day) // this refusal would be the 7th
        replies += err()
        run()
        assertEquals(7, clear().refusals)
        assertEquals(emptySet<String>(), givenUp())
        assertTrue(logs.none { it.contains("given_up") })
    }

    @Test fun givesUpAtExactlySevenDaysAndEightHolds() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 7 * day)
        replies += err()
        run()
        assertNull(rec())
        assertEquals(setOf("u1"), givenUp())
        assertEquals(listOf("upload: days_done_clear_refused stamp_too_far", "upload: days_done_clear_given_up stamp_too_far"), logs)
    }

    @Test fun givesUpAfterMoreThanSevenDays() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 12, age = 20 * day)
        replies += err()
        run()
        assertNull(rec())
        assertEquals(setOf("u1"), givenUp())
        assertEquals("upload: days_done_clear_given_up stamp_too_far", logs.last())
    }

    @Test fun oneMillisecondShortOfSevenDaysHolds() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 7 * day - 1)
        replies += err()
        run()
        assertEquals(8, clear().refusals)
        assertEquals(emptySet<String>(), givenUp())
    }

    @Test fun naturalRunsReachTheGiveUpOnlyAfterSevenDays() = runBlocking {
        agree(); clearAll("p28")
        val t0 = now
        replies += err(); replies += err() // restamped, retried, held
        run()
        assertEquals(t0, clear().firstRefusedMs)
        repeat(6) { now = clear().notBeforeEpochMs!!; replies += err(); run() }
        assertEquals(7, clear().refusals)
        assertTrue(now < t0 + 7 * day) // 8 holds are not enough without the 7 days
        assertEquals(t0, clear().firstRefusedMs) // kept by the later refusals
        now = t0 + 7 * day
        replies += err(); run()
        assertNull(rec())
        assertEquals(setOf("u1"), givenUp())
    }

    // ---- logs

    @Test fun theGiveUpLogsOnlyTheCode() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        replies += err()
        run()
        assertTrue(logs.contains("upload: days_done_clear_given_up stamp_too_far"))
        for (l in logs) {
            assertFalse(l, l.contains("p28") || l.contains("u1") || l.contains("t-u1"))
            assertFalse(l, Regex("\\d{6,}").containsMatchIn(l))
        }
    }

    // ---- what the give-up releases

    @Test fun changesHeldBehindTheClearGoInTheSameRunAndOtherProgrammesAreUntouched() = runBlocking {
        agree(); clearAll("p28", "p29")
        queue("p28", 3)
        seed(refusals = 7, age = 8 * day)
        edit("p29") { it.copy(refusals = 3, firstRefusedMs = now - day, notBeforeEpochMs = now + 3 * 3_600_000L) }
        val other = clear("p29")
        replies += err()
        run()
        assertNull(rec("p28")?.clears?.firstOrNull())
        assertEquals(other, clear("p29")) // still held, unchanged
        assertEquals(listOf("clear p28", "changes p28"), sent.map { it.split(" ").take(2).joinToString(" ") })
        assertEquals(setOf(3), rec("p28")?.sent)
        assertTrue(rec("p28")!!.pending.isEmpty())
        assertEquals(setOf("u1"), givenUp())
    }

    // ---- persistence

    @Test fun firstRefusedAndTheGivenUpSetSurviveAReload() = runBlocking {
        agree(); clearAll("p28")
        replies += err(); replies += err()
        run()
        val first = clear().firstRefusedMs
        assertNotNull(first)
        assertEquals(clear(), DaysDoneStore(dir).state()!!.records.single().clears.single())
        seed(refusals = 7, age = 8 * day)
        replies += err(); run()
        assertEquals(setOf("u1"), DaysDoneStore(dir).state()!!.clearGivenUp.keys)
        assertEquals(store.state(), DaysDoneStore(dir).state())
    }

    @Test fun anOldFileWithoutTheNewFieldsLoads() = runBlocking {
        File(dir, DaysDoneStore.FILE).writeText(
            """{"records":[{"userId":"u1","programmeId":"p28","clears":[{"pathId":"p28","clearedAtEpochMs":5,"refusals":2}]}]}""",
        )
        val s = DaysDoneStore(dir).state()!!
        assertNull(s.records.single().clears.single().firstRefusedMs)
        assertEquals(2, s.records.single().clears.single().refusals)
        assertEquals(emptyMap<String, Set<String>>(), s.clearGivenUp)
    }

    // ---- the clock

    @Test fun aClockMovedBackReAnchorsAndThenNeedsSevenDaysFromThere() = runBlocking {
        agree(); clearAll("p28")
        now -= 10 * day // the phone clock went back...
        seed(refusals = 7, age = -9 * day) // ...to before the clear was first refused
        replies += err(); run()
        val anchor = now
        assertEquals(anchor, clear().firstRefusedMs)
        assertEquals(emptySet<String>(), givenUp())
        edit { it.copy(notBeforeEpochMs = null, clearedAtEpochMs = now - 72 * 3_600_000L, restampedFor = "stamp_too_far") }
        now = anchor + 7 * day - 1
        replies += err(); run()
        assertEquals(anchor, clear().firstRefusedMs) // kept, not moved
        assertEquals(emptySet<String>(), givenUp())
        edit { it.copy(notBeforeEpochMs = null, clearedAtEpochMs = now - 72 * 3_600_000L, restampedFor = "stamp_too_far") }
        now = anchor + 7 * day
        replies += err(); run()
        assertEquals(setOf("u1"), givenUp())
    }

    @Test fun aClockJumpedForwardAloneDoesNotGiveUpBeforeEightHolds() = runBlocking {
        agree(); clearAll("p28")
        replies += err(); replies += err()
        run()
        now += 400 * day
        replies += err(); run()
        assertEquals(2, clear().refusals)
        assertEquals(emptySet<String>(), givenUp())
    }

    // ---- the notice flag

    @Test fun aNewDeleteAllAfterAGiveUpStartsAFreshClearAndTheFlagStaysUntilA2xx() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        replies += err(); run()
        assertEquals(setOf("u1"), givenUp())
        now += 1000
        clearAll("p28")
        val c = clear()
        assertEquals(0, c.refusals); assertNull(c.firstRefusedMs); assertNull(c.notBeforeEpochMs)
        assertEquals(setOf("u1"), givenUp()) // the notice stays while nothing is answered
        run() // the fake server now accepts it
        assertEquals(emptyList<PendingClear>(), rec()?.clears.orEmpty()) // only the floor of the next clear stays
        assertEquals(emptySet<String>(), givenUp())
    }

    @Test fun aRefusedChangeOrAHeldClearDoesNotClearTheFlag() = runBlocking {
        agree()
        store.apply { it.copy(clearGivenUp = mapOf("u1" to setOf("p28"))) }
        clearAll("p28")
        replies += err(); replies += err()
        run()
        assertEquals(setOf("u1"), givenUp())
    }

    @Test fun signOutClearsTheFlag() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        replies += err(); run()
        assertEquals(setOf("u1"), givenUp())
        queue("p28", 4)
        refresh = RefreshOutcome.SignedOut
        replies += UploadHttpReply(401)
        assertEquals(DaysDoneStop.SignedOut, run().stop)
        assertEquals(emptySet<String>(), givenUp())
    }

    @Test fun accountGoneClearsTheFlag() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        replies += err(); run()
        queue("p28", 4)
        replies += UploadHttpReply(401, """{"error":"account_gone"}""")
        assertEquals(DaysDoneStop.AccountGone, run().stop)
        assertEquals(emptySet<String>(), givenUp())
    }

    @Test fun dropAccountRemovesOnlyThatAccountsFlag() {
        val s = DaysDoneState(clearGivenUp = mapOf("u1" to setOf("p28"), "u2" to setOf("p28")))
        assertEquals(setOf("u2"), DaysDone.dropAccount(s, "u1").clearGivenUp.keys)
    }

    // ---- the flag off

    @Test fun withTheFlagOffNothingIsSentAndNothingIsGivenUp() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        val off = runnerWith(false)
        assertEquals(DaysDoneStop.NotAllowed, run(off).stop)
        assertEquals(emptyList<String>(), sent)
        assertEquals(8 * day, now - clear().firstRefusedMs!!)
        assertEquals(emptySet<String>(), givenUp())
    }

    // ---- the status line

    private object NoJobs : UploadScheduler {
        override fun schedule(delayMs: Long, mode: ScheduleMode) = Unit
        override fun cancel() = Unit
    }
    private var user: String? = "u1"
    private fun coordinator(flag: Boolean): UploadCoordinator {
        val outbox = OutboxStore(File(dir, "outbox"), nowMs = { now })
        val results = UploadRunner(
            { now }, Random(1), { emptyList() },
            { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
            { _, _ -> UploadHttpReply(200, """{"accepted":[],"duplicate":[],"rejected":[]}""") },
            tokens, StoreOutboxSaver(outbox),
        )
        val sync = DaysDoneSync(store, runnerWith(flag), { emptyMap() }, { it })
        return UploadCoordinator(outbox, settings, { user }, results, NoJobs, scope, { now }, sendActivity = false, daysDone = sync, sendDaysDone = flag)
    }

    @Test fun theStatusFlagFollowsTheSignedInAccountsGivenUpState() = runBlocking {
        store.apply { it.copy(clearGivenUp = mapOf("u1" to setOf("p28"))) }
        val c = coordinator(flag = true)
        c.refresh(); c.flush()
        assertTrue(c.status.value.daysDoneClearGivenUp)
        user = "u2"; c.refresh(); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
        user = null; c.refresh(); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
        user = "u1"; c.refresh(); c.flush()
        assertTrue(c.status.value.daysDoneClearGivenUp)
        store.apply { DaysDone.dropAccount(it, "u1") }
        c.refresh(); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
    }

    @Test fun theStatusFlagIsFalseWithTheFeatureFlagOffAndByDefault() = runBlocking {
        store.apply { it.copy(clearGivenUp = mapOf("u1" to setOf("p28"))) }
        val off = coordinator(flag = false)
        off.refresh(); off.flush()
        assertFalse(off.status.value.daysDoneClearGivenUp)
        assertFalse(UploadStatus().daysDoneClearGivenUp)
    }

    // ---- documents today's behaviour, not a rule

    @Test fun aClearRefusedWithADifferentCodeEveryTimeIsStillHeldEachRunAndSoCanBeGivenUp() = runBlocking {
        agree(); clearAll("p28")
        val t0 = now
        var n = 0
        fun next() = err("code_${n++}")
        replies += next(); replies += next() // run 1: a new code re-stamps, the retry's refusal holds
        run()
        assertEquals(1, clear().refusals)
        repeat(6) { now = clear().notBeforeEpochMs!!; replies += next(); replies += next(); run() }
        assertEquals(7, clear().refusals) // a hold every run, although every code was new
        now = t0 + 7 * day
        replies += next(); replies += next(); run()
        assertNull(rec())
        assertEquals(setOf("u1"), givenUp())
    }

    // ---- ET-95 round 2

    @Test fun anotherProgrammesClearAnswered2xxKeepsTheFlagAndItsOwnClears() = runBlocking {
        agree(); clearAll("p28", "p29")
        seed(refusals = 7, age = 8 * day)
        edit("p29") { it.copy(refusals = 3, firstRefusedMs = now - day, notBeforeEpochMs = now + 3 * 3_600_000L) }
        replies += err(); run()
        assertEquals(mapOf("u1" to setOf("p28")), store.state()!!.clearGivenUp)
        now += 3 * 3_600_000L
        run() // p29's held clear goes out and is answered 2xx
        assertEquals(emptyList<PendingClear>(), rec("p29")?.clears.orEmpty()) // only the floor of the next clear stays
        assertEquals(mapOf("u1" to setOf("p28")), store.state()!!.clearGivenUp)
        val c = coordinator(flag = true)
        c.refresh(); c.flush()
        assertTrue(c.status.value.daysDoneClearGivenUp)
        clearAll("p28")
        run()
        assertEquals(emptyList<PendingClear>(), rec("p28")?.clears.orEmpty()) // only the floor of the next clear stays
        assertEquals(emptyMap<String, Set<String>>(), store.state()!!.clearGivenUp)
        c.refresh(); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
    }

    @Test fun inFutureRefusalsNeverGiveUp() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 19, age = 30 * day)
        edit { it.copy(restampedFor = "in_future") }
        replies += err("in_future")
        run()
        assertEquals(20, clear().refusals)
        assertNotNull(clear().firstRefusedMs)
        assertEquals(emptySet<String>(), givenUp())
        assertEquals("upload: days_done_clear_held in_future", logs.last())
        assertTrue(logs.none { it.contains("given_up") })
    }

    @Test fun aNonClockCodeAfterInFutureGivesUpCountedFromTheFirstInFuture() = runBlocking {
        agree(); clearAll("p28")
        val t0 = now
        replies += err("in_future"); replies += err("in_future")
        run()
        assertEquals(t0, clear().firstRefusedMs)
        assertEquals(1, clear().refusals)
        edit { it.copy(refusals = 7, notBeforeEpochMs = null) }
        now = t0 + 7 * day
        replies += err("stamp_too_far"); replies += err("stamp_too_far")
        run()
        assertNull(rec())
        assertEquals(setOf("u1"), givenUp())
        assertEquals("upload: days_done_clear_given_up stamp_too_far", logs.last())
    }

    @Test fun aClearReplacedBetweenJudgementAndGiveUpIsNotDropped() = runBlocking {
        agree(); clearAll("p28")
        seed(refusals = 7, age = 8 * day)
        onRefused = { now += 1000; clearAll("p28") }
        replies += err()
        run()
        // Not dropped unsent: the replacement (new stamp) went out in the same run and was answered 2xx.
        assertEquals(listOf("clear", "clear"), sent.map { it.split(" ")[0] })
        assertEquals(emptyList<PendingClear>(), rec()?.clears.orEmpty()) // only the floor of the next clear stays
        assertEquals(emptySet<String>(), givenUp())
        assertTrue(logs.none { it.contains("given_up") })
    }

    @Test fun anOldFileWithoutClearGivenUpLoadsAndTheMapRoundTrips() = runBlocking {
        File(dir, DaysDoneStore.FILE).writeText("""{"records":[]}""")
        assertEquals(emptyMap<String, Set<String>>(), DaysDoneStore(dir).state()!!.clearGivenUp)
        store.apply { it.copy(clearGivenUp = mapOf("u1" to setOf("p28", "p29"), "u2" to setOf("p28"))) }
        assertEquals(mapOf("u1" to setOf("p28", "p29"), "u2" to setOf("p28")), DaysDoneStore(dir).state()!!.clearGivenUp)
    }

    // ---- ET-95 round 3

    @Test fun aPathSwapAfterDeleteAllKeepsTheGivenUpPathUntilThatPathIsCleared() = runBlocking {
        agree()
        suspend fun clearP1(path: String) { pathOf = { path }; store.apply { DaysDone.clearAll(it, "u1", mapOf("p1" to path), now) } }
        clearP1("A")
        seed(refusals = 7, age = 8 * day, p = "p1")
        replies += err(); run()
        assertEquals(mapOf("u1" to setOf("A")), store.state()!!.clearGivenUp)
        val c = coordinator(flag = true)
        c.refresh(); c.flush()
        assertTrue(c.status.value.daysDoneClearGivenUp)
        now += 1000
        clearP1("B") // a new Delete all: the same programme now maps to path B
        run() // the clear of B is answered 2xx
        assertEquals("clear B", sent.last().split(" ").take(2).joinToString(" "))
        assertEquals(emptyList<PendingClear>(), rec("p1")?.clears.orEmpty()) // only the floor of the next clear stays
        assertEquals(mapOf("u1" to setOf("A")), store.state()!!.clearGivenUp)
        c.refresh(); c.flush()
        assertTrue(c.status.value.daysDoneClearGivenUp)
        now += 1000
        clearP1("A") // a later 2xx clear of A removes it
        run()
        assertEquals("clear A", sent.last().split(" ").take(2).joinToString(" "))
        assertEquals(emptyMap<String, Set<String>>(), store.state()!!.clearGivenUp)
        c.refresh(); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
    }
}
