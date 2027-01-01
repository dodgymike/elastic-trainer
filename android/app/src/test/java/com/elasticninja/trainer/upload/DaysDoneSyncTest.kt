package com.elasticninja.trainer.upload

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** The days-done sync job (D46) over real stores in a temp folder, with a fake sender. Synthetic ids only. */
class DaysDoneSyncTest {
    private val dir = Files.createTempDirectory("daysdone").toFile()
    private var now = 1_767_000_000_000L
    private val outbox = OutboxStore(File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(File(dir, "upload"), nowMs = { now })
    private val store = DaysDoneStore(File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    /** Runs on each signed-in check (once, then cleared): a stand-in for a save landing at that moment. */
    @Volatile private var onUser: (suspend () -> Unit)? = null
    private val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var resultsReply: UploadHttpReply? = null
    private var refresh = RefreshOutcome.Unavailable
    private var refreshes = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = mutableListOf<String>()
    /** Indexes in [sent] the fake server did not apply. */
    private val refused = mutableSetOf<Int>()
    @Volatile private var reply: (String) -> UploadHttpReply = { UploadHttpReply(200, """{"applied":1,"ignored":0}""") }
    private var done = mapOf("p28" to setOf(0, 1))

    private class Jobs : UploadScheduler {
        val seen = mutableListOf<String>()
        override fun schedule(delayMs: Long, mode: ScheduleMode) { seen += "schedule $delayMs" }
        override fun cancel() { seen += "cancel" }
    }

    private val jobs = Jobs()
    private val tokens = object : UploadTokens {
        override suspend fun accessToken() = user?.let { AccountToken(it, "t-$it") }
        override suspend fun refreshAfter401(): RefreshOutcome { refreshes++; return refresh }
    }
    private val sender = object : ProgressSender {
        override suspend fun changes(pathId: String, body: String, accessToken: String) = record("changes $pathId $body")
        override suspend fun clear(pathId: String, body: String, accessToken: String) = record("clear $pathId $body")
        private fun record(s: String): UploadHttpReply {
            sent += s
            return reply(s).also { if (it.status !in 200..299) refused += sent.size - 1 }
        }
    }

    private val stored = HashMap<String, SessionResult>()
    private val results = UploadRunner(
        { now }, Random(1), { ids -> ids.mapNotNull { stored[it] } },
        { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
        { body, _ ->
            sent += "results"
            resultsReply ?: run {
                val ids = Regex("\"resultId\":\"([^\"]+)\"").findAll(body).map { "\"${it.groupValues[1]}\"" }.joinToString(",")
                UploadHttpReply(200, """{"accepted":[$ids],"duplicate":[],"rejected":[]}""")
            }
        },
        tokens, StoreOutboxSaver(outbox),
    )

    private var existingPath: suspend (String) -> String? = { it }

    private fun coordinator(flag: Boolean): UploadCoordinator {
        val sync = DaysDoneSync(
            store, DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { it }, log = { logs += it }, sendDaysDone = flag),
            doneDays = { done }, existingPathId = { existingPath(it) },
        )
        val signedIn: suspend () -> String? = { onUser?.let { onUser = null; it() }; user }
        return UploadCoordinator(outbox, settings, signedIn, results, jobs, scope, { now }, sendActivity = false, daysDone = sync, sendDaysDone = flag)
    }

    private suspend fun agree() {
        settings.enable("u1", afterRun = false)
        assertTrue(settings.acceptDaysDone("u1"))
    }

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun flagOffQueuesAndSendsNothing() = runBlocking {
        agree()
        val c = coordinator(flag = false)
        c.answerDaysDone(keep = true)
        c.onDaysDoneChanged("p28", setOf(0, 1, 2))
        c.clearingDaysDone(listOf("p28"))
        c.signedIn("u1"); c.flush()
        c.runNow()
        assertEquals(DaysDoneState(), store.state())
        assertFalse(File(dir, "upload/${DaysDoneStore.FILE}").exists())
        assertEquals(emptyList<String>(), sent)
        // The runner checks the flag itself too.
        store.apply { DaysDone.noticed(it, "u1", "p28", setOf(3), now) }
        val r = DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { it }, sendDaysDone = false).runOnce("u1") { settings.get() }
        assertEquals(DaysDoneStop.NotAllowed, r.stop)
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun notAgreedQueuesNothing() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(0)); c.flush()
        c.runNow()
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        assertEquals(SeenDays(done = mapOf(0 to now)), store.state()!!.seen["p28"]) // only the phone's own seen time
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun queuesChangesStampedWhenNoticedAndSendsAfterResults() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        val noticedAt = now
        c.onDaysDoneChanged("p28", setOf(0, 2)); c.flush()
        now += 5_000
        c.runNow()
        assertEquals(listOf("""changes p28 {"changes":[{"day":0,"done":true,"changedAtEpochMs":$noticedAt},{"day":2,"done":true,"changedAtEpochMs":$noticedAt}]}"""), sent)
        assertEquals(setOf(0, 2), store.state()!!.records.single().sent)
        assertTrue(store.state()!!.records.single().pending.isEmpty())
        // Only the change goes next time.
        c.onDaysDoneChanged("p28", setOf(2)); c.flush()
        c.runNow()
        assertEquals("""changes p28 {"changes":[{"day":0,"done":false,"changedAtEpochMs":$now}]}""", sent.last())
    }

    @Test fun badRequestDropsThatRequestOnly() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        reply = { UploadHttpReply(400, """{"error":"invalid_request"}""") }
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        assertEquals(1, sent.size)
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
        c.runNow()
        assertEquals(1, sent.size) // never retried
    }

    @Test fun clearAndSignOutResetTheRecord() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        c.clearingDaysDone(listOf("p28"))
        val rec = store.state()!!.records.single()
        assertEquals(emptySet<Int>(), rec.sent)
        assertEquals(listOf(PendingClear("p28", now, floorMs = now)), rec.clears) // floor: the change the server accepted
        c.signedOut("u1"); c.flush()
        // The records go; only the floor (timestamps and ids) stays, for the same account signing back in (ET-98).
        val after = store.state()!!
        assertEquals(emptyList<DaysDoneRecord>(), after.records)
        assertEquals(emptyMap<String, DaysDoneWait>(), after.waits)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = now)), after.keptFloors)
        assertEquals(mapOf("u1" to now), after.keptSignedOutAtMs)
    }

    private suspend fun rec(u: String = "u1", p: String = "p28") = store.state()!!.records.singleOrNull { it.userId == u && it.programmeId == p }

    @Test fun unchangedSetQueuesNothing() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        sent.clear()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        assertTrue(rec()!!.pending.isEmpty())
        c.runNow()
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun notQueuedWhenSwitchOffNotAgreedOrSignedOut() = runBlocking {
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush() // switch off
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        agree()
        user = null
        c.onDaysDoneChanged("p28", setOf(2)); c.flush() // signed out
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        user = "u2"
        c.onDaysDoneChanged("p28", setOf(3)); c.flush() // agreed by another account
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        user = "u1"
        settings.disable()
        c.onDaysDoneChanged("p28", setOf(4)); c.flush() // switched off again
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        assertEquals(setOf(4), store.state()!!.seen["p28"]!!.done.keys) // seen times still kept, phone-level
        assertTrue(jobs.seen.isEmpty())
    }

    @Test fun savedChangesAreStampedWhenNoticedNotWhenSent() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        val t0 = now
        c.onDaysDoneChanged("p28", setOf(0)); c.flush()
        now += 60_000
        val t1 = now
        c.onDaysDoneChanged("p28", setOf(0, 3)); c.flush()
        assertEquals(listOf(PendingDay(0, true, t0), PendingDay(3, true, t1)), rec()!!.pending.sortedBy { it.day })
    }

    @Test fun answeringTheNoticeBackfillsOnceStampedAtTheAgreementTime() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = true)
        val agreedAt = now
        c.answerDaysDone(keep = true); c.flush()
        assertEquals(agreedAt, settings.get().daysDoneAgreedAtEpochMs)
        assertEquals(listOf(PendingDay(0, true, agreedAt), PendingDay(1, true, agreedAt)), rec()!!.pending)
        c.runNow()
        assertEquals(1, sent.size)
        assertEquals(setOf(0, 1), serverDays())
        now += 60_000
        c.answerDaysDone(keep = true); c.flush() // already agreed: no second backfill
        c.runNow()
        assertEquals(1, sent.size)
    }

    @Test fun answeringTheNoticeWithTheFlagOffBackfillsNothing() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = false)
        c.answerDaysDone(keep = true); c.flush()
        assertFalse(settings.get().daysDoneEnabledFor("u1"))
        assertEquals(DaysDoneState(), store.state())
    }

    @Test fun agreementBackfillsOnceStampedAtTheAgreementTime() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = true)
        c.flush() // not agreed yet: nothing
        assertEquals(DaysDoneState(), store.state())
        val agreedAt = now
        c.answerDaysDone(keep = true); c.flush()
        assertTrue(settings.get().daysDoneEnabledFor("u1"))
        now += 3_600_000
        c.answerDaysDone(keep = true); c.flush() // already agreed: no second backfill
        assertEquals(listOf(PendingDay(0, true, agreedAt), PendingDay(1, true, agreedAt)), rec()!!.pending)
        c.runNow()
        assertEquals(1, sent.size) // no clear before a backfill
        assertEquals("""changes p28 {"changes":[{"day":0,"done":true,"changedAtEpochMs":$agreedAt},{"day":1,"done":true,"changedAtEpochMs":$agreedAt}]}""", sent[0])
        assertEquals(setOf(0, 1), serverDays())
        c.runNow()
        assertEquals(1, sent.size) // once
    }

    @Test fun clearIsQueuedUnderThePathIdAskedBeforeTheWipeAndResetsLastSent() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1, 2)); c.flush()
        c.runNow()
        sent.clear()
        var wiped = false
        existingPath = { p -> if (wiped) null else "swap-$p" }
        c.clearingDaysDone(listOf("p28"))
        wiped = true // what Clear all does to the id table afterwards
        val r = rec()!!
        assertEquals(emptySet<Int>(), r.sent)
        assertEquals(emptyList<PendingDay>(), r.pending)
        assertEquals(listOf(PendingClear("swap-p28", now, floorMs = now)), r.clears)
        c.runNow()
        assertEquals(listOf("""clear swap-p28 {"clearedAtEpochMs":$now}"""), sent)
        assertEquals(emptyList<PendingClear>(), rec()!!.clears) // the accepted clear stays as the floor of the next
        assertEquals(now, rec()!!.clearedMs)
    }

    @Test fun clearAllWithTheSwitchOffSendsTheClearButNoResultsOrChanges() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.setUploads(false); c.flush()
        assertEquals("cancel", jobs.seen.last())
        sent.clear()
        c.clearingDaysDone(listOf("p28"))
        assertEquals("schedule 0", jobs.seen.last()) // the job runs for the clear, switch off or not
        store.apply { DaysDone.noticed(it, "u1", "p28", setOf(2), now) } // a change that must not go while off
        reply = { UploadHttpReply(503, null, 30) }
        c.runNow()
        assertEquals(listOf("clear"), kinds())
        assertEquals("schedule 30000", jobs.seen.last()) // retried
        now += 30_000
        reply = { UploadHttpReply(204) }
        c.runNow()
        assertEquals(listOf("clear", "clear"), kinds()) // no results, no changes
        assertNull(rec()?.clears?.firstOrNull())
    }

    @Test fun clearAllWithoutTheAgreementStillSendsTheClear() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28"))
        assertEquals(listOf(PendingClear("p28", now)), rec()!!.clears)
        c.runNow()
        assertEquals(listOf("""clear p28 {"clearedAtEpochMs":$now}"""), sent)
        assertEquals(emptyList<PendingClear>(), rec()?.clears.orEmpty()) // the accepted clear stays only as the next floor
    }

    @Test fun clearAllSignedOutQueuesNoClear() = runBlocking {
        user = null
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28"))
        assertEquals(DaysDoneState(), store.state())
    }

    @Test fun aPendingClearSurvivesSwitchingOffButNotSignOutOrAccountGone() = runBlocking {
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28"))
        c.setUploads(false); c.flush()
        assertEquals("schedule 0", jobs.seen.last()) // switching off does not cancel a pending clear
        c.signedOut("u1"); c.flush()
        assertEquals(DaysDoneState(), store.state())
        assertEquals("cancel", jobs.seen.last())
        c.clearingDaysDone(listOf("p28"))
        reply = { UploadHttpReply(401, """{"error":"account_gone"}""") }
        c.runNow()
        assertEquals(DaysDoneState(), store.state())
        c.runNow()
        assertEquals(1, sent.size) // gone: never tried again
    }

    @Test fun aUserSignOutDropsAClearThatWasRestampedAndHeld() = runBlocking {
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28"))
        reply = { UploadHttpReply(400, """{"error":"stamp_too_far"}""") }
        c.runNow()
        assertEquals(2, sent.size) // posted, re-stamped, posted again
        val held = store.state()!!.records.single().clears.single()
        assertNotNull(held.restampedFor)
        assertNotNull(held.notBeforeEpochMs)
        c.signedOut("u1"); c.flush()
        assertEquals(DaysDoneState(), store.state())
        assertEquals("cancel", jobs.seen.last())
        c.runNow()
        assertEquals(2, sent.size) // never sent again
    }

    @Test fun tooManyProgrammesDropsThatProgrammeOnlyAndResultsStillGo() = runBlocking {
        agree()
        done = mapOf("pA" to setOf(1), "pB" to setOf(2))
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("pA", setOf(1)); c.onDaysDoneChanged("pB", setOf(2)); c.flush()
        reply = { s -> if (s.startsWith("changes pA")) UploadHttpReply(403, """{"error":"too_many_programmes"}""") else UploadHttpReply(200, "{}") }
        c.runNow()
        assertEquals(listOf("results", "changes pA", "changes pB"), sent.map { it.split(" ").take(2).joinToString(" ") })
        assertTrue(logs.contains("upload: days_done_too_many_programmes"))
        assertNull(rec(p = "pA"))
        assertEquals(setOf(2), rec(p = "pB")!!.sent)
        c.runNow()
        assertEquals(3, sent.size) // no retry
    }

    @Test fun clearAllProgressAsksForThePathIdBeforeWipingTheIdTable() {
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        val clear = app.substringAfter("suspend fun clearAllProgress(confirm: Boolean)").substringBefore("\n    }\n")
        val queued = clear.indexOf("uploads?.clearingDaysDone(")
        val wipe = clear.indexOf("clearAllProgress(programmeStore")
        assertTrue(queued in 0 until wipe)
        assertTrue(clear.contains("UploadFeatures.SEND_DAYS_DONE"))
        assertTrue(app.contains("progressPathId(it, save = false)")) // asking never makes a new swap
    }

    @Test fun appContainerGatesEveryDaysDoneEntryOnTheFlag() {
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(app.contains("if (UploadFeatures.SEND_DAYS_DONE) uploads?.onDaysDoneChanged(id, done)"))
        assertTrue(app.contains("val daysDone = if (!UploadFeatures.SEND_DAYS_DONE) null else DaysDoneSync("))
        assertTrue(UploadFeatures.SEND_DAYS_DONE) // on since ET-80, so in this build all of it is wired
    }

    @Test fun signOutDropsThatAccountAndAgreedSignInBackfills() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        val t0 = now
        store.apply { DaysDone.noticed(it, "u2", "p29", setOf(5), now) }
        c.onDaysDoneChanged("p28", setOf(1, 2)); c.flush()
        c.signedOut("u1"); c.flush()
        assertNull(rec())
        assertEquals(listOf("u2"), store.state()!!.records.map { it.userId }) // other accounts keep theirs
        assertEquals(mapOf(1 to t0, 2 to t0), store.state()!!.seen["p28"]!!.done) // seen times survive sign-out
        now += 1_000
        c.signedIn("u1"); c.flush() // done is {0, 1} now
        // Day 0 has no seen time: the sign-in time. Day 1 keeps its own. Day 2 is seen not done from now.
        assertEquals(listOf(PendingDay(0, true, now), PendingDay(1, true, t0), PendingDay(2, false, now)), rec()!!.pending)
        assertEquals(emptyList<PendingClear>(), rec()!!.clears)
        assertEquals(emptySet<Int>(), rec()!!.sent)
    }

    @Test fun accountRemovedOrGoneDropsItsRecords() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.accountDeleted("u1"); c.flush()
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
        agree()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.accountGone("u1"); c.flush()
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
    }

    @Test fun daysDoneGoAfterResults() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        assertEquals(listOf("results", "changes p28 {\"changes\":[{\"day\":1,\"done\":true,\"changedAtEpochMs\":$now}]}"), sent)
    }

    @Test fun accountGoneFromDaysDoneEndsTheSessionAndSwitchesOff() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        reply = { UploadHttpReply(401, """{"error":"account_gone"}""") }
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state()) // seen times are phone-level
        assertFalse(settings.get().uploadEnabledFor("u1"))
    }

    /** The server's section 5a rules over what was sent for [p]: each day's newest change after the newest clear. */
    private fun serverDays(p: String = "p28"): Set<Int> {
        var clearAt = Long.MIN_VALUE
        val days = HashMap<Int, Pair<Boolean, Long>>()
        for ((i, line) in sent.toList().withIndex()) {
            if (i in refused) continue
            val parts = line.split(" ", limit = 3)
            if (parts.size < 3 || parts[1] != p) continue
            val body = Json.parseToJsonElement(parts[2]).jsonObject
            if (parts[0] == "clear") {
                clearAt = maxOf(clearAt, body["clearedAtEpochMs"]!!.jsonPrimitive.long)
                days.entries.removeIf { it.value.second <= clearAt }
            } else for (c in body["changes"]!!.jsonArray.map { it.jsonObject }) {
                val day = c["day"]!!.jsonPrimitive.int
                val isDone = c["done"]!!.jsonPrimitive.boolean
                val at = c["changedAtEpochMs"]!!.jsonPrimitive.long
                val old = days[day]
                if (at > clearAt && (old == null || at > old.second || (at == old.second && !isDone))) days[day] = isDone to at
            }
        }
        return days.filterValues { it.first }.keys
    }

    private fun kinds() = sent.map { it.substringBefore(' ') }

    private suspend fun signOutAndBackIn(c: UploadCoordinator, whileOut: suspend () -> Unit = {}) {
        user = null
        c.signedOut("u1"); c.flush()
        whileOut()
        now += 1_000
        user = "u1"
        c.signedIn("u1"); c.flush()
    }

    @Test fun aClearDroppedBySignOutIsNotResentByTheBackfill() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(0, 1)); c.flush()
        c.runNow()
        assertEquals(setOf(0, 1), serverDays())
        c.clearingDaysDone(listOf("p28")) // never sent: sign-out drops it
        assertEquals(emptyMap<String, SeenDays>(), store.state()!!.seen) // Clear all resets seen times
        done = mapOf("p28" to setOf(2))
        signOutAndBackIn(c)
        c.runNow()
        assertEquals(listOf("changes"), kinds().drop(1))
        assertEquals("""changes p28 {"changes":[{"day":2,"done":true,"changedAtEpochMs":$now}]}""", sent.last())
        assertEquals(setOf(0, 1, 2), serverDays()) // no clear from a backfill (D46)
    }

    @Test fun aDayUntickedWhileSignedOutIsSentNotDoneWithItsSeenTime() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(0, 1)); c.flush()
        c.runNow()
        var untickedAt = 0L
        signOutAndBackIn(c) {
            now += 500
            untickedAt = now
            done = mapOf("p28" to setOf(0))
            c.onDaysDoneChanged("p28", setOf(0)); c.flush()
        }
        c.runNow()
        assertTrue(sent.last().contains("""{"day":1,"done":false,"changedAtEpochMs":$untickedAt}"""))
        assertEquals(setOf(0), serverDays())
    }

    @Test fun aDayUntickedWithoutANoticeEndsUpNotDone() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(0, 1)); c.flush()
        c.runNow()
        signOutAndBackIn(c) { done = mapOf("p28" to setOf(0)) }
        c.runNow()
        assertEquals(setOf(0), serverDays())
    }

    @Test fun anOldTickIsResentWithItsOwnTimeSoAnotherPhonesClearHolds() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        done = mapOf("p28" to setOf(3))
        val t1 = now
        c.onDaysDoneChanged("p28", setOf(3)); c.flush()
        c.runNow()
        signOutAndBackIn(c) {
            now += 60_000
            sent += """clear p28 {"clearedAtEpochMs":$now}""" // another phone's Delete all progress at T2
        }
        assertTrue(now > t1)
        c.runNow()
        assertEquals("""changes p28 {"changes":[{"day":3,"done":true,"changedAtEpochMs":$t1}]}""", sent.last())
        assertEquals(emptySet<Int>(), serverDays()) // stamped T1, before the clear: ignored
    }

    @Test fun aDayWithNoSeenTimeUsesTheSignInTime() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        done = mapOf("p28" to setOf(7))
        signOutAndBackIn(c)
        assertEquals(listOf(PendingDay(7, true, now)), rec()!!.pending)
    }

    @Test fun aRefusedClearIsRestampedThenHeldAndSentLaterNotDropped() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        c.clearingDaysDone(listOf("p28"))
        done = mapOf("p28" to emptySet())
        sent.clear()
        reply = { s -> if (s.startsWith("clear")) UploadHttpReply(400, """{"error":"stamp_too_far"}""") else UploadHttpReply(200, "{}") }
        c.runNow()
        assertTrue(logs.contains("upload: days_done_clear_refused stamp_too_far"))
        assertEquals(2, sent.count { it.startsWith("clear") }) // sent, re-stamped and sent again, then held
        val held = rec()!!.clears.single()
        assertEquals(now + DaysDone.HOLD_BASE_MS, held.notBeforeEpochMs)
        c.runNow()
        assertEquals(2, sent.count { it.startsWith("clear") }) // nothing before the hold ends
        reply = { UploadHttpReply(200, "{}") }
        now += DaysDone.HOLD_BASE_MS
        c.runNow()
        assertEquals(3, sent.count { it.startsWith("clear") })
        assertEquals(emptyList<PendingClear>(), store.state()!!.records.flatMap { it.clears })
    }

    @Test fun anEarlyDaysDoneWakeUpNeverSendsResultsBeforeTheirFloor() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        resultsReply = UploadHttpReply(404)
        reply = { UploadHttpReply(503, null, 45) }
        c.runNow()
        assertEquals(listOf("results", "changes"), kinds())
        assertEquals("schedule 45000", jobs.seen.last()) // woken early for days done
        now += 45_000
        reply = { UploadHttpReply(200, "{}") }
        c.runNow()
        assertEquals(listOf("results", "changes", "changes"), kinds()) // no results before the 1 h floor
        assertEquals("schedule ${UploadRunner.CLIENT_ERROR_WAIT_MS - 45_000}", jobs.seen.last())
        now += UploadRunner.CLIENT_ERROR_WAIT_MS - 45_000
        resultsReply = null
        c.runNow()
        assertEquals("results", kinds().last())
    }

    @Test fun aChangeSavedAfterTheDaysRunIsStillScheduled() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        // Lands after the runner's last save, while the job is still marked running.
        reply = { onUser = { store.apply { DaysDone.noticed(it, "u1", "p28", setOf(1, 2), now) } }; UploadHttpReply(200, "{}") }
        jobs.seen.clear()
        c.runNow()
        assertEquals(listOf(PendingDay(2, true, now)), rec()!!.pending)
        assertEquals("schedule 0", jobs.seen.last())
    }

    @Test fun aResultsRateLimitHoldsDaysDoneInTheSameJob() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        resultsReply = UploadHttpReply(429, null, 120)
        c.runNow()
        assertEquals(listOf("results"), kinds()) // days done not sent into a known limit
        assertEquals(now + 120_000, store.state()!!.waits.getValue("u1").untilEpochMs)
        assertEquals("schedule 120000", jobs.seen.last())
        now += 120_000
        resultsReply = null
        c.runNow()
        assertEquals(listOf("results", "results", "changes"), kinds())
    }

    @Test fun aSecondResults401NeverRefreshesAgainForDaysDone() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        refresh = RefreshOutcome.Refreshed
        resultsReply = UploadHttpReply(401)
        c.runNow()
        assertEquals(1, refreshes)
        assertEquals(listOf("results", "results"), kinds())
        assertTrue(store.state()!!.waits.getValue("u1").untilEpochMs > now)
    }

    @Test fun noTokenForResultsHoldsDaysDoneForTheSameWait() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        stored["r1"] = SessionResult("r1", "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        c.onResultSaved("r1"); c.flush()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        val tokensGone = UploadCoordinator(outbox, settings, { user }, UploadRunner(
            { now }, Random(1), { ids -> ids.mapNotNull { stored[it] } },
            { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
            { _, _ -> error("never sent") },
            object : UploadTokens {
                override suspend fun accessToken(): AccountToken? = null
                override suspend fun refreshAfter401() = RefreshOutcome.Unavailable
            }, StoreOutboxSaver(outbox),
        ), jobs, scope, { now }, sendActivity = false,
            daysDone = DaysDoneSync(store, DaysDoneRunner({ now }, Random(1), store, sender, tokens, { it }, sendDaysDone = true), { done }, { it }),
            sendDaysDone = true)
        tokensGone.runNow()
        assertEquals(emptyList<String>(), sent)
        assertEquals(now + UploadSchedule.NO_TOKEN_WAIT_MS, store.state()!!.waits.getValue("u1").untilEpochMs)
        c.flush()
    }

    @Test fun localDaysDoneGoOnSignOutAndClearAllEvenWithTheFlagOff() = runBlocking {
        store.apply { DaysDone.noticed(it, "u1", "p28", setOf(1), now) }
        store.apply { DaysDone.noticed(it, "u2", "p28", setOf(2), now) }
        val c = coordinator(flag = false)
        c.signedOut("u1"); c.flush()
        assertEquals(listOf("u2"), store.state()!!.records.map { it.userId })
        c.clearingDaysDone(listOf("p28"))
        assertEquals(DaysDoneState(), store.state())
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun appContainerDeletesDaysDoneAtStartWhileTheFlagIsOff() {
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        val start = app.substringAfter("fun ensureLoaded()")
        assertTrue(start.contains("if (!UploadFeatures.SEND_DAYS_DONE || !backendConfig.enabled) scope.launch {"))
        assertTrue(start.contains("daysDoneStore.deleteAll()"))
    }

    // ---- ET-80: flag-on paths through the coordinator

    @Test fun et80AnswerTurnOffRecordsNoAgreementAndSendsNothing() = runBlocking {
        settings.enable("u1", afterRun = false)
        val c = coordinator(flag = true)
        c.answerDaysDone(keep = false); c.flush()
        c.runNow()
        assertNull(settings.get().daysDoneForUserId)
        assertEquals(UploadSettings.OFF, settings.get())
        assertEquals(DaysDoneState(), store.state())
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun et80DeleteAllSendsAClearPerProgrammeThenTheHeldChangeFollows() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28", "p29"))
        store.apply { DaysDone.noticed(it, "u1", "p28", setOf(4), now + 1) } // noticed after the clear
        c.runNow()
        assertEquals(listOf("clear", "clear", "changes"), kinds())
        assertEquals(setOf("clear p28", "clear p29"), sent.take(2).map { it.substringBefore(" {") }.toSet())
        assertTrue(sent[2].startsWith("changes p28 "))
    }

    @Test fun et80ARefusedClearIsGivenUpAfterSevenDaysAndTheSettingsFlagGoesOn() = runBlocking {
        agree()
        val c = coordinator(flag = true)
        c.clearingDaysDone(listOf("p28")); c.flush()
        assertFalse(c.status.value.daysDoneClearGivenUp)
        reply = { if (it.startsWith("clear")) UploadHttpReply(400, """{"error":"bad_thing"}""") else UploadHttpReply(200, """{"applied":1,"ignored":0}""") }
        val start = now
        var runs = 0
        while (store.state()!!.clearGivenUp.isEmpty() && runs++ < 60) {
            c.runNow()
            now = maxOf(now + 3_600_000, rec()?.clears?.firstOrNull()?.notBeforeEpochMs ?: now)
        }
        c.refresh(); c.flush()
        assertEquals(setOf("p28"), store.state()!!.clearGivenUp["u1"])
        assertTrue(now - start >= 7 * 86_400_000L)
        assertTrue(c.status.value.daysDoneClearGivenUp)
        assertNull(rec())
    }
}
