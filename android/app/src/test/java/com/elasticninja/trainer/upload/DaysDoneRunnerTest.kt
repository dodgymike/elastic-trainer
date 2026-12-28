package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.HttpRequest
import com.elasticninja.trainer.account.HttpResponse
import com.elasticninja.trainer.account.HttpTransport
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.ProgressExport
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.ResultExport
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The days-done store, sender and runner (D46) with injected time, a fake sender and scripted tokens. Synthetic ids only. */
class DaysDoneRunnerTest {
    private val dir = Files.createTempDirectory("ddrunner").toFile()
    private var now = 1_767_000_000_000L
    private val store = DaysDoneStore(dir, nowMs = { now })
    private val settings = UploadSettingsStore(File(dir, "settings"), nowMs = { now })
    private var tokenUser: String? = "u1"
    private var refresh = RefreshOutcome.Unavailable
    private var refreshes = 0
    private val sent = mutableListOf<String>()
    private val logs = mutableListOf<String>()
    private var replies = ArrayDeque<UploadHttpReply>()
    private var default = UploadHttpReply(200, """{"applied":1,"ignored":0}""")
    private var duringSend: suspend () -> Unit = {}
    private var path: (String) -> String? = { it }

    private val tokens = object : UploadTokens {
        override suspend fun accessToken() = tokenUser?.let { AccountToken(it, "t-$it") }
        override suspend fun refreshAfter401(): RefreshOutcome { refreshes++; return refresh }
    }
    private val sender = object : ProgressSender {
        override suspend fun changes(pathId: String, body: String, accessToken: String) = record("changes $pathId $accessToken $body")
        override suspend fun clear(pathId: String, body: String, accessToken: String) = record("clear $pathId $accessToken $body")
        private suspend fun record(s: String): UploadHttpReply { sent += s; duringSend(); return replies.removeFirstOrNull() ?: default }
    }
    private val runner = DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { path(it) }, log = { logs += it }, sendDaysDone = true)

    @After fun tearDown() { dir.deleteRecursively() }

    private suspend fun agree() { settings.enable("u1", afterRun = false); settings.acceptDaysDone("u1") }
    private suspend fun queue(p: String, vararg days: Int, user: String = "u1") { store.apply { DaysDone.noticed(it, user, p, days.toSet(), now) } }
    private suspend fun run(user: String? = "u1") = runner.runOnce(user) { settings.get() }
    private suspend fun rec(p: String = "p28") = store.state()!!.records.singleOrNull { it.userId == "u1" && it.programmeId == p }

    // ---- Rule 2: the store

    @Test fun oneAtomicFileUnderTheGivenFolder() = runBlocking {
        queue("p28", 1)
        assertEquals(listOf(DaysDoneStore.FILE), dir.listFiles { f -> f.isFile }!!.map { it.name })
        assertEquals(emptyList<String>(), File(dir, DaysDoneStore.TMP_DIR).list()!!.toList()) // no temp left behind
        assertEquals(store.state(), DaysDoneStore(dir).state()) // a new instance reads it back
    }

    @Test fun oversizeFileOnReadCountsAsEmpty() = runBlocking {
        File(dir, DaysDoneStore.FILE).writeText("""{"records":[], "pad":"${"x".repeat(DaysDoneStore.MAX_FILE_BYTES.toInt())}"}""")
        assertEquals(DaysDoneState(), DaysDoneStore(dir).state())
    }

    @Test fun corruptFileCountsAsEmptyAndIsReplacedByTheNextSave() = runBlocking {
        File(dir, DaysDoneStore.FILE).writeText("""{"records":[{"userId":"u1" """)
        val s = DaysDoneStore(dir)
        assertEquals(DaysDoneState(), s.state())
        assertNotNull(s.apply { DaysDone.noticed(it, "u1", "p28", setOf(1), now) })
        assertEquals(1, DaysDoneStore(dir).state()!!.records.size)
    }

    @Test fun unreadableFileIsNullNotEmpty() = runBlocking {
        File(dir, DaysDoneStore.FILE).writeText("{}")
        val failing = object : FileOps by RealFileOps {
            override fun readText(file: File): String = throw IOException("read failed")
        }
        val s = DaysDoneStore(dir, fileOps = failing)
        assertNull(s.state())
        assertNull(s.apply { it })
    }

    @Test fun writeOverTheCapIsRefusedAndLeavesTheFileAlone() = runBlocking {
        queue("p28", 1)
        val before = File(dir, DaysDoneStore.FILE).readText()
        val big = "p".repeat(DaysDoneStore.MAX_FILE_BYTES.toInt() + 1)
        assertNull(store.apply { DaysDone.noticed(it, "u1", big, setOf(1), now) })
        assertEquals(before, File(dir, DaysDoneStore.FILE).readText())
        assertEquals(1, store.state()!!.records.size) // memory agrees with disk
    }

    @Test fun locationRefusesFilesDir() {
        val files = File(dir, "files")
        assertEquals(File(dir, "nb/${UploadSettingsStore.DIR}").canonicalFile, DaysDoneStore.location(File(dir, "nb"), files))
        assertThrows(IllegalArgumentException::class.java) { DaysDoneStore.location(File(files, "nb"), files) }
    }

    // ---- Pure rules

    @Test fun noticedWithTheSameSetIsTheSameState() {
        val s = DaysDone.noticed(DaysDoneState(), "u1", "p28", setOf(1, 2), now)
        assertSame(s, DaysDone.noticed(s, "u1", "p28", setOf(1, 2), now + 5))
        val back = DaysDone.noticed(s, "u1", "p28", setOf(1), now + 9)
        assertEquals(listOf(PendingDay(1, true, now), PendingDay(2, false, now + 9)), back.records.single().pending.sortedBy { it.day })
    }

    // ---- Rule 7: consent and account re-checked before each send

    @Test fun consentIsCheckedBeforeEveryRequest() = runBlocking {
        agree()
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }
        queue("p28", 1)
        var asked = 0
        val r = runner.runOnce("u1") { asked++; if (asked <= 1) settings.get() else UploadSettings.OFF } // the switch goes off mid-run
        assertEquals(DaysDoneStop.NotAllowed, r.stop)
        assertEquals(1, sent.size) // the clear went, the changes did not
        assertTrue(sent.single().startsWith("clear "))
    }

    @Test fun notAgreedOffOrBlankUserSendsNothing() = runBlocking {
        queue("p28", 1)
        assertEquals(DaysDoneStop.NotAllowed, run().stop) // switch off
        settings.enable("u1", afterRun = false)
        assertEquals(DaysDoneStop.NotAllowed, run().stop) // not agreed
        agree()
        assertEquals(DaysDoneStop.NotAllowed, run("u2").stop)
        assertEquals(DaysDoneStop.NotAllowed, run(null).stop)
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun aTokenForAnotherAccountIsNeverUsed() = runBlocking {
        agree(); queue("p28", 1)
        tokenUser = "u2"
        assertEquals(DaysDoneStop.NotAllowed, run().stop)
        assertEquals(emptyList<String>(), sent)
        tokenUser = null
        val r = run()
        assertEquals(DaysDoneStop.NoToken, r.stop)
        assertEquals(now + UploadSchedule.NO_TOKEN_WAIT_MS, r.nextRunAtEpochMs)
        assertEquals(1, rec()!!.pending.size)
    }

    // ---- Rule 10: replies

    @Test fun successUpdatesLastSentAndKeepsChangesMadeDuringTheSend() = runBlocking {
        agree(); queue("p28", 1, 2)
        val t0 = now
        duringSend = { now += 10; queue("p28", 1, 3) /* day 2 undone, 3 done while sending */ ; duringSend = {} }
        val r = run()
        assertEquals(DaysDoneStop.Drained, r.stop)
        val rec = rec()!!
        // Day 1 was still pending as sent, so it counts; day 2's change was replaced meanwhile, so it waits.
        assertEquals(setOf(1), rec.sent)
        assertEquals(listOf(PendingDay(2, false, t0 + 10), PendingDay(3, true, t0 + 10)), rec.pending.sortedBy { it.day })
        assertEquals(setOf(1, 3), DaysDone.effective(rec)) // what the phone shows
        assertEquals(t0 + 10, r.nextRunAtEpochMs) // still due, never in the past
    }

    @Test fun aClearAllDuringTheSendLeavesNothingMarkedSent() = runBlocking {
        agree(); queue("p28", 1)
        duringSend = { store.apply { DaysDone.clearAll(it, "u1", emptyMap(), now) }; duringSend = {} }
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertNull(rec())
        // With a clear queued, the record keeps only the clear.
        queue("p28", 1)
        duringSend = { store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }; duringSend = {} }
        run()
        assertEquals(emptySet<Int>(), rec()!!.sent)
        assertEquals(emptyList<PendingDay>(), rec()!!.pending)
        assertEquals(listOf(PendingClear("p28", now)), rec()!!.clears)
    }

    @Test fun aBackfillDuringTheSendLeavesOnlyTheBackfillPending() = runBlocking {
        agree(); queue("p28", 1)
        duringSend = { now += 5; store.apply { DaysDone.backfill(it, "u1", mapOf("p28" to setOf(2)), now) }; duringSend = {} }
        run()
        assertEquals(emptySet<Int>(), rec()!!.sent)
        assertEquals(listOf(PendingDay(1, false, now), PendingDay(2, true, now)), rec()!!.pending)
    }

    @Test fun aRunThatOnlyDropsRequestsResetsTheBackoff() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(503)
        run()
        assertEquals(1, store.state()!!.waits.getValue("u1").attempts)
        now += Outbox.MAX_RETRY_AFTER_MS
        replies += UploadHttpReply(400, """{"error":"invalid_request"}""")
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(emptyMap<String, DaysDoneWait>(), store.state()!!.waits)
        // An unusable id alone does the same.
        queue("p29", 2)
        store.apply { DaysDone.waitUntil(it, "u1", now - 1, 4) }
        path = { "../x" }
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(emptyMap<String, DaysDoneWait>(), store.state()!!.waits)
    }

    @Test fun aRefusedClearLogsItsOwnCodeAndIsDropped() = runBlocking {
        agree()
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }
        replies += UploadHttpReply(400, """{"error":"stamp_too_far","message":"p28 t-u1"}""")
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(listOf("upload: days_done_clear_refused stamp_too_far"), logs)
        assertNull(rec())
        run()
        assertEquals(1, sent.size) // never retried by itself
    }

    @Test fun backfillSendsNoClearAndStampsEachDayWithItsSeenTime() {
        val t1 = now
        var s = DaysDone.see(DaysDoneState(), "p28", setOf(3, 4), t1)
        s = DaysDone.see(s, "p28", setOf(3), t1 + 10) // day 4 seen becoming not done
        val b = DaysDone.backfill(s, "u1", mapOf("p28" to setOf(3, 5), "p29" to emptySet()), t1 + 99)
        val reqs = DaysDone.requests(b, "u1")
        assertTrue(reqs.none { it is DaysDoneRequest.Clear })
        assertEquals(
            listOf(PendingDay(3, true, t1), PendingDay(4, false, t1 + 10), PendingDay(5, true, t1 + 99)), // no seen time: the sign-in time
            b.records.single().pending,
        )
        assertNull(b.records.singleOrNull { it.programmeId == "p29" }) // nothing done or seen: nothing sent
    }

    @Test fun seenTimesKeepTheFirstTimeAndAreCapped() {
        var s = DaysDone.see(DaysDoneState(), "p28", setOf(1), now)
        assertSame(s, DaysDone.see(s, "p28", setOf(1), now + 5))
        s = DaysDone.see(s, "p28", setOf(1, 2), now + 7)
        assertEquals(SeenDays(done = mapOf(1 to now, 2 to now + 7)), s.seen["p28"])
        s = DaysDone.see(s, "p28", setOf(2, 1000, -1), now + 9) // out of range days are never kept
        assertEquals(SeenDays(done = mapOf(2 to now + 7), notDone = mapOf(1 to now + 9)), s.seen["p28"])
        s = DaysDone.see(s, "p28", setOf(1, 2), now + 11) // done again: a new time
        assertEquals(SeenDays(done = mapOf(1 to now + 11, 2 to now + 7)), s.seen["p28"])
        for (i in 0..DaysDone.MAX_SEEN_PROGRAMMES) s = DaysDone.see(s, "q$i", setOf(1), now + 100 + i)
        assertEquals(DaysDone.MAX_SEEN_PROGRAMMES, s.seen.size)
        assertFalse("p28" in s.seen) // the least recently changed went
        // Changes are queued stamped with the seen time.
        val q = DaysDone.noticed(DaysDoneState(), "u1", "p28", setOf(4), now)
        assertEquals(listOf(PendingDay(4, true, now)), q.records.single().pending)
        assertEquals(SeenDays(done = mapOf(4 to now)), q.seen["p28"])
    }

    @Test fun seenTimesRoundTripThroughTheFile() = runBlocking {
        store.apply { DaysDone.see(it, "p28", setOf(3), now) }
        assertEquals(SeenDays(done = mapOf(3 to now)), DaysDoneStore(dir).state()!!.seen["p28"])
    }

    @Test fun clearAllResetsSeenTimes() {
        val s = DaysDone.see(DaysDone.see(DaysDoneState(), "p28", setOf(3), now), "p29", setOf(1), now)
        assertEquals(emptyMap<String, SeenDays>(), DaysDone.clearAll(s, null, emptyMap(), now).seen)
    }

    @Test fun dropAccountKeepsSeenTimes() {
        val s = DaysDone.noticed(DaysDoneState(), "u1", "p28", setOf(3), now)
        assertEquals(s.seen, DaysDone.dropAccount(s, "u1").seen)
    }

    @Test fun withoutTheAgreementOnlyClearsAreSent() = runBlocking {
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }
        queue("p28", 1)
        assertEquals(DaysDoneStop.Drained, run().stop) // switch off: the clear still goes
        assertEquals(listOf("clear p28 t-u1 {\"clearedAtEpochMs\":$now}"), sent)
        assertEquals(listOf(PendingDay(1, true, now)), rec()!!.pending) // the change waits, unsent
        assertEquals(DaysDoneStop.NotAllowed, run().stop)
        assertEquals(1, sent.size)
    }

    @Test fun aClearNeedsTheFlagAndATokenForTheSameAccount() = runBlocking {
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }
        tokenUser = "u2"
        assertEquals(DaysDoneStop.NotAllowed, run().stop)
        tokenUser = null
        assertEquals(DaysDoneStop.NoToken, run().stop)
        tokenUser = "u1"
        val off = DaysDoneRunner({ now }, Random(1), store, sender, tokens, { it }, sendDaysDone = false).runOnce("u1") { settings.get() }
        assertEquals(DaysDoneStop.NotAllowed, off.stop)
        assertEquals(emptyList<String>(), sent)
        assertEquals(1, rec()!!.clears.size)
    }

    @Test fun aClearIsRetriedAfter503AndNoReply() = runBlocking {
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "p28"), now) }
        replies += UploadHttpReply(503, null, 5)
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(1, rec()!!.clears.size)
        now += 5_000
        duringSend = { duringSend = {}; throw IOException("no reply") }
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(1, rec()!!.clears.size)
        now += Outbox.MAX_RETRY_AFTER_MS
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(3, sent.size)
        assertNull(rec())
    }

    @Test fun tooManyProgrammesDropsOnlyThatProgrammeAndIsNeverLooped() = runBlocking {
        agree()
        store.apply { DaysDone.clearAll(it, "u1", mapOf("pA" to "pA"), now) }
        queue("pA", 3); queue("pB", 2)
        // pA: give it a last-sent record first, so it can be seen to stay.
        store.apply { s -> s.copy(records = s.records.map { if (it.programmeId == "pA") it.copy(sent = setOf(9)) else it }) }
        default = UploadHttpReply(200, "{}")
        val tooMany = UploadHttpReply(403, """{"error":"too_many_programmes"}""")
        replies += tooMany // the clear of pA
        val r = run()
        assertEquals(DaysDoneStop.Drained, r.stop)
        assertEquals(listOf("clear pA", "changes pB"), sent.map { it.split(" ").take(2).joinToString(" ") }) // pA's changes never went
        assertEquals(listOf("upload: days_done_too_many_programmes"), logs)
        val a = rec("pA")!!
        assertEquals(setOf(9), a.sent)
        assertTrue(a.pending.isEmpty() && a.clears.isEmpty())
        assertEquals(setOf(2), rec("pB")!!.sent)
        assertNull(r.nextRunAtEpochMs)
        assertEquals(emptyMap<String, DaysDoneWait>(), store.state()!!.waits)
        assertEquals(DaysDoneStop.NothingDue, run().stop) // no retry by itself
        assertEquals(2, sent.size)
        // On changes too, and a later new change tries once more.
        queue("pA", 3, 4)
        replies += tooMany
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(3, sent.size)
        assertTrue(rec("pA")!!.pending.isEmpty())
    }

    @Test fun a403WithAnotherCodeOrNoneWaitsAnHour() = runBlocking {
        agree()
        for (body in listOf("""{"error":"forbidden"}""", null)) {
            queue("p28", 1)
            replies += UploadHttpReply(403, body)
            val r = run()
            assertEquals(DaysDoneStop.ClientError, r.stop)
            assertEquals(now + UploadRunner.CLIENT_ERROR_WAIT_MS, r.nextRunAtEpochMs)
            assertEquals(1, rec()!!.pending.size)
            now += UploadRunner.CLIENT_ERROR_WAIT_MS
            assertEquals(DaysDoneStop.Drained, run().stop)
            store.apply { DaysDone.clearAll(it, null, emptyMap(), now) }
        }
        assertTrue(logs.isEmpty())
    }

    @Test fun inheritWaitOnlyLengthensAndOnlyWithSomethingToSend() {
        assertEquals(DaysDoneState(), DaysDone.inheritWait(DaysDoneState(), "u1", now + 10))
        val s = DaysDone.noticed(DaysDoneState(), "u1", "p28", setOf(1), now)
        assertEquals(DaysDoneWait(now + 10, 0), DaysDone.inheritWait(s, "u1", now + 10).waits["u1"])
        val longer = DaysDone.waitUntil(s, "u1", now + 99, 2)
        assertSame(longer, DaysDone.inheritWait(longer, "u1", now + 10))
        assertEquals(DaysDoneWait(now + 200, 2), DaysDone.inheritWait(longer, "u1", now + 200).waits["u1"])
    }

    @Test fun deleteAllRemovesTheFileAndOnlyItsOwnTemps() = runBlocking {
        queue("p28", 1)
        val tmp = File(dir, DaysDoneStore.TMP_DIR).apply { mkdirs() }
        File(tmp, DaysDoneStore.FILE + "123.tmp").writeText("x")
        File(tmp, UploadSettingsStore.FILE + "456.tmp").writeText("y")
        File(dir, UploadSettingsStore.FILE).writeText("{}")
        assertTrue(store.deleteAll())
        assertFalse(File(dir, DaysDoneStore.FILE).exists())
        assertEquals(listOf(UploadSettingsStore.FILE + "456.tmp"), tmp.list()!!.toList())
        assertTrue(File(dir, UploadSettingsStore.FILE).exists())
        assertEquals(DaysDoneState(), store.state()) // memory agrees with disk
        // Nothing there: still true, and nothing is made.
        val empty = File(dir, "none")
        assertTrue(DaysDoneStore(empty).deleteAll())
        assertFalse(empty.exists())
    }

    @Test fun clearsGoBeforeChangesAndUseTheStoredPathId() = runBlocking {
        agree()
        store.apply { DaysDone.clearAll(it, "u1", mapOf("p28" to "swap-1"), now) }
        queue("p28", 4)
        path = { "swap-2" }
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(
            listOf("clear swap-1 t-u1 {\"clearedAtEpochMs\":$now}", "changes swap-2 t-u1 {\"changes\":[{\"day\":4,\"done\":true,\"changedAtEpochMs\":$now}]}"),
            sent,
        )
        assertEquals(setOf(4), store.state()!!.records.single().sent)
    }

    @Test fun a401IsRefreshedOnceThenRetried() = runBlocking {
        agree(); queue("p28", 1)
        refresh = RefreshOutcome.Refreshed
        replies += UploadHttpReply(401, """{"error":"unauthorized"}""")
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(2, sent.size)
        assertEquals(1, refreshes)
        assertEquals(setOf(1), rec()!!.sent)
    }

    @Test fun aSecond401AfterTheRefreshBacksOffAndKeepsTheChange() = runBlocking {
        agree(); queue("p28", 1)
        refresh = RefreshOutcome.Refreshed
        replies += UploadHttpReply(401); replies += UploadHttpReply(401)
        val r = run()
        assertEquals(DaysDoneStop.Unauthorized, r.stop)
        assertEquals(1, refreshes)
        assertEquals(2, sent.size)
        assertTrue(r.nextRunAtEpochMs!! > now)
        assertEquals(1, rec()!!.pending.size)
        assertEquals(DaysDoneStop.Waiting, run().stop) // not before the wait ends
        assertEquals(2, sent.size)
    }

    @Test fun unavailableRefreshWaitsAndSignedOutDropsTheAccount() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(401)
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(1, rec()!!.pending.size)
        now += 30L * 24 * 3_600_000
        refresh = RefreshOutcome.SignedOut
        replies += UploadHttpReply(401)
        assertEquals(DaysDoneStop.SignedOut, run().stop)
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
    }

    @Test fun accountGoneBodyPurgesWithoutRefreshing() = runBlocking {
        agree(); queue("p28", 1); queue("p29", 2); queue("p28", 9, user = "u2")
        replies += UploadHttpReply(401, """{"error":"account_gone"}""")
        val r = run()
        assertEquals(DaysDoneStop.AccountGone, r.stop)
        assertNull(r.nextRunAtEpochMs)
        assertEquals(0, refreshes)
        assertEquals(1, sent.size)
        assertEquals(listOf("u2"), store.state()!!.records.map { it.userId })
    }

    @Test fun accountGoneFromTheRefreshPurgesToo() = runBlocking {
        agree(); queue("p28", 1)
        refresh = RefreshOutcome.AccountGone
        replies += UploadHttpReply(401)
        assertEquals(DaysDoneStop.AccountGone, run().stop)
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
    }

    @Test fun a429HonoursRetryAfterAndNothingGoesBeforeIt() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(429, null, 120)
        val r = run()
        assertEquals(DaysDoneStop.Waiting, r.stop)
        assertEquals(now + 120_000, r.nextRunAtEpochMs)
        now += 119_999
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(1, sent.size)
        now += 1
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(2, sent.size)
    }

    @Test fun a503HonoursRetryAfterAndItIsCappedAtADay() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(503, null, 45)
        assertEquals(now + 45_000, run().nextRunAtEpochMs)
        now += 45_000
        replies += UploadHttpReply(503, null, 10L * 24 * 3600)
        assertEquals(now + Outbox.MAX_RETRY_AFTER_MS, run().nextRunAtEpochMs)
        assertEquals(1, rec()!!.pending.size)
    }

    @Test fun a503WithoutRetryAfterUsesTheSharedBackoff() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(503)
        val wait = run().nextRunAtEpochMs!! - now // first failure: jitter in [15 s, 30 s], as for results
        assertTrue(wait in Outbox.BASE_BACKOFF_MS / 2..Outbox.BASE_BACKOFF_MS)
    }

    @Test fun noReplyBacksOffAndKeepsEverything() = runBlocking {
        agree(); queue("p28", 1)
        val throwing = object : ProgressSender {
            override suspend fun changes(pathId: String, body: String, accessToken: String): UploadHttpReply = throw IOException("secret-detail")
            override suspend fun clear(pathId: String, body: String, accessToken: String): UploadHttpReply = throw IOException("x")
        }
        val r = DaysDoneRunner({ now }, Random(1), store, throwing, tokens, { it }, { logs += it }, true).runOnce("u1") { settings.get() }
        assertEquals(DaysDoneStop.Waiting, r.stop)
        assertEquals(1, rec()!!.pending.size)
        assertEquals(emptyList<String>(), logs)
    }

    @Test fun a400IsPermanentDropsOnlyThatRequestAndLogsOnlyACode() = runBlocking {
        agree(); queue("p-secret-prog", 7); queue("p29", 8)
        replies += UploadHttpReply(400, """{"error":"stamp_too_far","message":"day 7 of p-secret-prog at t-u1"}""")
        val r = run()
        assertEquals(DaysDoneStop.Drained, r.stop) // the next request still went
        assertEquals(2, sent.size)
        assertNull(rec("p-secret-prog"))
        assertEquals(setOf(8), rec("p29")!!.sent)
        assertEquals(listOf("upload: days done refused (400 stamp_too_far)"), logs)
        assertTrue(logs.none { "secret" in it || "t-u1" in it || "7" in it })
        now += 7L * 24 * 3_600_000
        run()
        assertEquals(2, sent.size) // never retried
    }

    @Test fun a400WithAnOddCodeLogsAGenericOne() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(400, """{"error":"Day 1: p28 !!"}""")
        run()
        assertEquals(listOf("upload: days done refused (400 bad_request)"), logs)
        assertNull(rec())
    }

    @Test fun otherClientErrorsStopForAtLeastAnHour() = runBlocking {
        agree(); queue("p28", 1)
        replies += UploadHttpReply(404)
        val r = run()
        assertEquals(DaysDoneStop.ClientError, r.stop)
        assertEquals(now + UploadRunner.CLIENT_ERROR_WAIT_MS, r.nextRunAtEpochMs)
        assertEquals(60L * 60 * 1000, UploadRunner.CLIENT_ERROR_WAIT_MS)
        now += UploadRunner.CLIENT_ERROR_WAIT_MS - 1
        assertEquals(DaysDoneStop.Waiting, run().stop)
        assertEquals(1, sent.size)
        now += 1
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(setOf(1), rec()!!.sent)
    }

    @Test fun anUnusablePathIdDropsTheChangesAndSendsNothing() = runBlocking {
        agree(); queue("p28", 1)
        path = { "../x" }
        assertEquals(DaysDoneStop.Drained, run().stop)
        assertEquals(emptyList<String>(), sent)
        assertNull(rec())
        assertEquals(listOf("upload: days done not sent (bad_programme_id)"), logs)
    }

    @Test fun aFailedIdTableReadStopsWithABackoffAndKeepsTheChange() = runBlocking {
        agree(); queue("p28", 1)
        val r = DaysDoneRunner({ now }, Random(1), store, sender, tokens, { throw IOException("no table") }, { logs += it }, true).runOnce("u1") { settings.get() }
        assertEquals(DaysDoneStop.PrepareFailed, r.stop)
        assertEquals(now + Outbox.BASE_BACKOFF_MS, r.nextRunAtEpochMs)
        assertEquals(1, rec()!!.pending.size)
    }

    // ---- Rule 8: the HTTP sender

    private fun httpSender(reply: () -> HttpResponse = { HttpResponse(200, "{}") }, seen: MutableList<HttpRequest> = mutableListOf()) =
        HttpProgressSender({ r -> seen += r; reply() }, { now })

    @Test fun postsChangesAndClearWithBearerAndJson() = runBlocking {
        val seen = mutableListOf<HttpRequest>()
        val s = httpSender(seen = seen)
        s.changes("prog-1", """{"changes":[]}""", "tok")
        s.clear("prog-1", """{"clearedAtEpochMs":5}""", "tok")
        assertEquals(listOf("POST", "POST"), seen.map { it.method })
        assertEquals(listOf("/v1/progress/prog-1/changes", "/v1/progress/prog-1/clear"), seen.map { it.path })
        assertTrue(seen.all { it.bearer == "tok" })
        assertEquals(listOf("""{"changes":[]}""", """{"clearedAtEpochMs":5}"""), seen.map { it.body })
    }

    @Test fun badProgrammeIdsAreRefusedWithoutAnyRequest() = runBlocking {
        val seen = mutableListOf<HttpRequest>()
        val s = httpSender(seen = seen)
        for (bad in listOf("", "..", ".", "a/b", "a b", "a?x=1", "a#b", "é", "x".repeat(ResultExport.MAX_ID_LENGTH + 1))) {
            assertThrows("[$bad]", IOException::class.java) { runBlocking { s.changes(bad, "{}", "tok") } }
            assertThrows("[$bad]", IOException::class.java) { runBlocking { s.clear(bad, "{}", "tok") } }
        }
        assertEquals(emptyList<HttpRequest>(), seen)
    }

    @Test fun retryAfterIsRoundedUpAndABigReplyIsNoReply() = runBlocking {
        assertEquals(UploadHttpReply(429, null, 7), httpSender({ HttpResponse(429, "", "7") }).changes("p", "{}", "t"))
        assertEquals(UploadHttpReply(503, null, null), httpSender({ HttpResponse(503, "") }).clear("p", "{}", "t"))
        assertThrows(IOException::class.java) {
            runBlocking { httpSender({ HttpResponse(200, "x".repeat(ResultsReply.MAX_BODY_CHARS + 1)) }).changes("p", "{}", "t") }
        }
        Unit
    }

    @Test fun bodiesCarryOnlyKeepListFields() {
        val batch = ProgressExport.stamped(listOf(ProgressExport.Stamped(3, true, 11), ProgressExport.Stamped(1, false, 12))).single()
        val root = Json.parseToJsonElement(batch.body).jsonObject
        assertEquals(setOf("changes"), root.keys)
        val items = root["changes"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(1, 3), items.map { it["day"].toString().toInt() }) // day order
        items.forEach { assertEquals(ResultExport.PROGRESS_CHANGE_FIELDS, it.keys) }
        assertEquals(setOf("clearedAtEpochMs"), Json.parseToJsonElement(ProgressExport.clearBody(5)).jsonObject.keys)
        // No programme id, account id or token in what the runner sends.
        runBlocking {
            agree(); queue("prog-demo", 1)
            run()
            assertFalse(sent.single().substringAfter("{").contains("prog-demo"))
            assertFalse(sent.single().substringAfter("{").contains("u1"))
        }
    }

    @Test fun nothingDueMeansNoRequests() = runBlocking {
        agree()
        assertEquals(DaysDoneStop.NothingDue, run().stop)
        assertEquals(emptyList<String>(), sent)
    }
}
