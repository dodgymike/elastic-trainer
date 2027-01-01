package com.elasticninja.trainer.upload

import java.io.File
import java.nio.file.Files
import com.elasticninja.trainer.data.AppJson
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** ET-98: days-done floors kept through sign-out, their purge and removal, the bad saved server time, the notice text. */
class DaysDoneKeptFloorTest {
    private val t0 = 1_767_000_000_000L
    private val day = 24L * 3_600_000
    private val paths = mapOf("p28" to "p28")

    private fun rec(user: String = "u1", p: String = "p28", sent: Long? = null, cleared: Long? = null, unanswered: Long? = null, sending: Long? = null) =
        DaysDoneRecord(user, p, sentMaxMs = sent, clearedMs = cleared, unansweredMs = unanswered, sendingMs = sending)

    private fun stateOf(vararg r: DaysDoneRecord, serverMs: Long? = null) = DaysDoneState(records = r.toList(), serverSeenMs = serverMs)

    private fun stampAfterDeleteAll(s: DaysDoneState, at: Long) =
        DaysDone.pendingClear(DaysDone.clearAll(s, "u1", paths, at), "u1", "p28", "p28")!!.clearedAtEpochMs

    // ---- Pure rules

    @Test fun signOutKeepsOnlyTimestampsAndIdsThenSignInRestoresThem() {
        val s = stateOf(rec(sent = t0 + 5, cleared = t0 + 3, unanswered = t0 + 9, sending = t0 + 7))
        val out = DaysDone.signOut(s, "u1", paths, t0, resolved = true)
        assertEquals(emptyList<DaysDoneRecord>(), out.records)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 5, clearedMs = t0 + 3, unansweredMs = t0 + 9)), out.keptFloors)
        assertEquals(mapOf("u1" to t0), out.keptSignedOutAtMs)
        val back = DaysDone.signIn(out, "u1", paths, true)
        assertEquals(emptyList<KeptFloor>(), back.keptFloors)
        assertEquals(emptyMap<String, Long>(), back.keptSignedOutAtMs)
        assertEquals(rec(sent = t0 + 5, cleared = t0 + 3, unanswered = t0 + 9), back.records.single())
    }

    @Test fun deleteAllAfterSignInIsStampedAtOrAboveAnAnsweredFloorUncapped() {
        val s = stateOf(rec(sent = t0 + 5 * day))
        val back = DaysDone.signIn(DaysDone.signOut(s, "u1", paths, t0, true), "u1", paths, true)
        // Phone clock went back: the clear still goes above what the server holds, and the answered stamp is not capped.
        assertEquals(t0 + 5 * day, stampAfterDeleteAll(back, t0 - day))
        assertTrue(stampAfterDeleteAll(DaysDoneState(), t0 - day) < t0) // control: without the kept floor it would be low
    }

    @Test fun anUnansweredFloorIsCappedAtServerTimePlus24hMinus1sWhenUsed() {
        val s = stateOf(rec(unanswered = t0 + 10 * day, sending = t0 + 11 * day))
        val back = DaysDone.signIn(DaysDone.signOut(s, "u1", paths, t0, true), "u1", paths, true)
        assertEquals(t0 + day - 1000, stampAfterDeleteAll(back, t0))
        val withServer = back.copy(serverSeenMs = t0 + 3_600_000)
        assertEquals(t0 + 3_600_000 + day - 1000, stampAfterDeleteAll(withServer, t0))
    }

    @Test fun aDifferentAccountNeitherUsesNorRemovesTheKeptFloor() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", paths, t0, true)
        assertSame(out, DaysDone.signIn(out, "u2", paths, true))
        assertEquals(out, DaysDone.dropAccount(out, "u2"))
        val u2Out = DaysDone.signOut(DaysDone.signIn(out, "u2", paths, true).copy(records = listOf(rec("u2", sent = t0 + 6))), "u2", paths, t0 + 1, true)
        assertEquals(setOf("u1", "u2"), u2Out.keptFloors.map { it.userId }.toSet())
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 5)), DaysDone.signIn(u2Out, "u2", paths, true).keptFloors)
        assertEquals(t0, DaysDone.signIn(u2Out, "u2", paths, true).keptSignedOutAtMs["u1"])
        // Its Delete all never reaches the other account's kept floor.
        assertEquals(out.keptFloors, DaysDone.clearAll(out, "u2", paths, t0).keptFloors)
    }

    @Test fun keptFloorsGoAtThirtyDaysAndNotBefore() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", paths, t0, true)
        assertSame(out, DaysDone.purgeKept(out, t0 + Outbox.SIGNED_OUT_KEEP_MS - 1, null))
        val gone = DaysDone.purgeKept(out, t0 + Outbox.SIGNED_OUT_KEEP_MS, null)
        assertEquals(emptyList<KeptFloor>(), gone.keptFloors)
        assertEquals(emptyMap<String, Long>(), gone.keptSignedOutAtMs)
    }

    @Test fun aClockMovedBackCountsTheThirtyDaysFromNow() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", paths, t0, true)
        val back = t0 - 10 * day
        val moved = DaysDone.purgeKept(out, back, null)
        assertEquals(mapOf("u1" to back), moved.keptSignedOutAtMs)
        assertEquals(1, moved.keptFloors.size)
        assertEquals(1, DaysDone.purgeKept(moved, back + Outbox.SIGNED_OUT_KEEP_MS - 1, null).keptFloors.size)
        assertEquals(0, DaysDone.purgeKept(moved, back + Outbox.SIGNED_OUT_KEEP_MS, null).keptFloors.size)
        // A far-past mark (overflow on the difference) goes too.
        val odd = out.copy(keptSignedOutAtMs = mapOf("u1" to Long.MIN_VALUE))
        assertEquals(emptyList<KeptFloor>(), DaysDone.purgeKept(odd, t0, null).keptFloors)
    }

    @Test fun purgeAlsoRemovesFloorOnlyRecordsOfThatAccountOnly() {
        val left = DaysDone.signOut(stateOf(rec(sent = t0 + 5), rec("u2", sent = t0 + 6)), "u1", emptyMap(), t0, resolved = false)
        assertEquals(listOf(rec(sent = t0 + 5), rec("u2", sent = t0 + 6)).sortedBy { it.userId }, left.records.sortedBy { it.userId })
        val purged = DaysDone.purgeKept(left, t0 + Outbox.SIGNED_OUT_KEEP_MS, null)
        assertEquals(listOf("u2"), purged.records.map { it.userId })
    }

    @Test fun signingOutTwiceMergesAndKeepsTheFirstTime() {
        val first = DaysDone.signOut(stateOf(rec(sent = 100, unanswered = 300)), "u1", paths, t0, true)
        val again = DaysDone.signOut(first.copy(records = listOf(rec(sent = 200, cleared = 50, unanswered = 250))), "u1", paths, t0 + day, true)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = 200, clearedMs = 50, unansweredMs = 300)), again.keptFloors)
        assertEquals(mapOf("u1" to t0), again.keptSignedOutAtMs)
        // A first time later than now (clock moved back) is moved to now.
        val back = DaysDone.signOut(first.copy(records = listOf(rec(sent = 200))), "u1", paths, t0 - day, true)
        assertEquals(mapOf("u1" to t0 - day), back.keptSignedOutAtMs)
    }

    @Test fun aSignedOutDeleteAllKeepsTheKeptFloors() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", paths, t0, true)
        assertEquals(out.keptFloors, DaysDone.clearAll(out, null, emptyMap(), t0 + 1).keptFloors)
        assertEquals(out.keptSignedOutAtMs, DaysDone.clearAll(out, null, emptyMap(), t0 + 1).keptSignedOutAtMs)
        // A floor-only record left by the runner's sign-out survives it too, and another account's Delete all.
        val left = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", emptyMap(), t0, resolved = false)
        assertEquals(listOf(rec(sent = t0 + 5)), DaysDone.clearAll(left, null, emptyMap(), t0 + 1).records)
        assertEquals(listOf(rec(sent = t0 + 5)), DaysDone.clearAll(left, "u2", paths, t0 + 1).records.filter { it.userId == "u1" })
    }

    @Test fun backfillAfterSignInIsOnlyLiftedAsAfterFloorsWouldWhileSignedIn() {
        val answeredOnly = DaysDone.signIn(DaysDone.signOut(stateOf(rec(sent = t0 + 5000)), "u1", paths, t0, true), "u1", paths, true)
        val plain = DaysDone.backfill(answeredOnly, "u1", mapOf("p28" to setOf(1, 2)), t0)
        assertEquals(listOf(t0, t0), plain.records.single().pending.map { it.changedAtEpochMs }) // not lifted wholesale
        // With a cleared floor (a clear was accepted) the same days go just after it, in order.
        val cleared = DaysDone.signIn(DaysDone.signOut(stateOf(rec(sent = t0 + 5000, cleared = t0 + 5000)), "u1", paths, t0, true), "u1", paths, true)
        val lifted = DaysDone.backfill(cleared, "u1", mapOf("p28" to setOf(1, 2)), t0)
        assertEquals(listOf(t0 + 5001, t0 + 5002), lifted.records.single().pending.sortedBy { it.day }.map { it.changedAtEpochMs })
        // Same as it would have been without the sign-out.
        val never = DaysDone.backfill(stateOf(rec(sent = t0 + 5000, cleared = t0 + 5000)), "u1", mapOf("p28" to setOf(1, 2)), t0)
        assertEquals(never.records, lifted.records)
    }

    @Test fun floorsForProgrammesAbsentAtSignInAreDroppedThere() {
        // Documented limit: kept floors are matched only to programmes present at sign-in; the rest go with the mark.
        val out = DaysDone.signOut(stateOf(rec(p = "p29", sent = t0 + 5)), "u1", mapOf("p29" to "p29"), t0, true)
        val back = DaysDone.signIn(out, "u1", paths, true)
        assertEquals(emptyList<DaysDoneRecord>(), back.records)
        assertEquals(emptyList<KeptFloor>(), back.keptFloors)
        assertEquals(emptyMap<String, Long>(), back.keptSignedOutAtMs)
    }

    @Test fun recordsWithoutAResolvedPathAreDroppedWhenResolved() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", emptyMap(), t0, resolved = true)
        assertEquals(DaysDoneState(), out)
    }

    @Test fun aRunnerLeftFloorOnlyRecordBecomesAKeptFloorAtTheCoordinatorSignOut() {
        val left = DaysDone.signOut(stateOf(rec(sent = t0 + 5)), "u1", emptyMap(), t0, resolved = false)
        assertEquals(mapOf("u1" to t0), left.keptSignedOutAtMs)
        val out = DaysDone.signOut(left, "u1", paths, t0 + 1000, true)
        assertEquals(emptyList<DaysDoneRecord>(), out.records)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 5)), out.keptFloors)
        assertEquals(mapOf("u1" to t0), out.keptSignedOutAtMs)
        // And signing in with no coordinator sign-out in between leaves the floors on the record.
        val back = DaysDone.signIn(left, "u1", paths, true)
        assertEquals(listOf(rec(sent = t0 + 5)), back.records)
        assertEquals(emptyMap<String, Long>(), back.keptSignedOutAtMs)
    }

    @Test fun accountGoneOrDeletedRemovesKeptFloorsAndRecordsOfThatAccountOnly() {
        val s = DaysDone.signOut(DaysDone.signOut(stateOf(rec(sent = 1), rec("u2", sent = 2)), "u1", paths, t0, true), "u2", paths, t0, true)
        val d = DaysDone.dropAccount(s, "u1")
        assertEquals(listOf(KeptFloor("u2", "p28", sentMaxMs = 2)), d.keptFloors)
        assertEquals(mapOf("u2" to t0), d.keptSignedOutAtMs)
    }

    // ---- Saved server reference that is not plausible

    @Test fun implausibleSavedServerTimeIsIgnoredWithoutWrapping() {
        val unanswered = t0 + 10 * day
        for (bad in listOf(Long.MIN_VALUE, Long.MIN_VALUE + 1, -1L, 0L, Long.MAX_VALUE, Long.MAX_VALUE - 1, t0 + 2 * 365 * day)) {
            val s = DaysDoneState(records = listOf(rec(unanswered = unanswered)), serverSeenMs = bad, serverSeenAtMs = bad)
            assertNull("serverSeen $bad", DaysDone.serverSeen(s, t0))
            assertNull("serverSeenAt $bad", DaysDone.serverSeenAt(s, t0))
            // Used as no reference: the cap stays based on the clear's own stamp, not on a wrapped value.
            assertEquals("clear $bad", t0 + day - 1000, stampAfterDeleteAll(s, t0))
            assertTrue(DaysDone.newServerReference(bad, bad, t0, t0))
            assertEquals(t0, DaysDone.boundedServerMs(bad, bad, t0, t0))
            assertTrue(DaysDone.newServerReference(t0, bad, t0, t0))
            assertEquals(t0, DaysDone.boundedServerMs(t0, bad, t0, t0))
            val n = DaysDone.noticed(s, "u1", "p28", setOf(1), t0) // no throw
            assertEquals(1, n.records.single().pending.size)
        }
        // A plausible reference still works, and extreme Dates do not wrap.
        assertFalse(DaysDone.newServerReference(t0, t0, Long.MIN_VALUE, t0))
        assertFalse(DaysDone.newServerReference(t0, t0, Long.MAX_VALUE, t0))
        assertEquals(t0, DaysDone.serverSeen(DaysDoneState(serverSeenMs = t0), t0))
    }

    // ---- The store

    @Test fun keptStateRoundTripsThroughTheStoreAndAnOldFileStillLoads() = runBlocking {
        val dir = Files.createTempDirectory("kept-store").toFile()
        try {
            val store = DaysDoneStore(dir, nowMs = { t0 })
            store.apply { DaysDone.signOut(stateOf(rec(sent = 5, cleared = 4, unanswered = 6)), "u1", paths, t0, true) }
            val read = DaysDoneStore(dir).state()!!
            assertEquals(listOf(KeptFloor("u1", "p28", 5, 4, 6)), read.keptFloors)
            assertEquals(mapOf("u1" to t0), read.keptSignedOutAtMs)
            val text = File(dir, DaysDoneStore.FILE).readText()
            // Exactly the floors, the path id and the mark: no days, no pending changes, no records.
            val root = AppJson.parseToJsonElement(text).jsonObject
            assertTrue("records ${root["records"]}", root["records"]?.jsonArray.orEmpty().isEmpty())
            for (k in listOf("waits", "seen", "clearGivenUp")) assertEquals(k, 0, (root[k] as? kotlinx.serialization.json.JsonObject)?.size ?: 0)
            assertEquals(setOf("records", "waits", "seen", "serverSeenMs", "serverSeenAtMs", "clearGivenUp", "keptFloors", "keptSignedOutAtMs"), root.keys)
            val floor = root["keptFloors"]!!.jsonArray.single().jsonObject
            assertEquals(mapOf("userId" to "u1", "pathId" to "p28", "sentMaxMs" to "5", "clearedMs" to "4", "unansweredMs" to "6"), floor.mapValues { it.value.jsonPrimitive.content })
            assertEquals(mapOf("u1" to t0.toString()), root["keptSignedOutAtMs"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
            assertFalse(text.contains("pending"))
            assertFalse(text.contains("\"sent\""))
            File(dir, DaysDoneStore.FILE).writeText("""{"records":[{"userId":"u1","programmeId":"p28","sentMaxMs":7}],"serverSeenMs":$t0}""")
            val old = DaysDoneStore(dir).state()!!
            assertEquals(emptyList<KeptFloor>(), old.keptFloors)
            assertEquals(emptyMap<String, Long>(), old.keptSignedOutAtMs)
            assertEquals(7L, old.records.single().sentMaxMs)
        } finally { dir.deleteRecursively() }
    }

    // ---- The notice text

    @Test fun noticeBodyHasTheNewSentenceAndNotTheOld() {
        val xml = File("src/main/res/values/account_strings.xml").readText()
        val body = Regex("""<string name="upload_days_done_body">(.*?)</string>""").find(xml)!!.groupValues[1]
        assertTrue(body.contains("They stay on our server until you delete your online account. Delete all progress, while signed in, normally removes them too; signing out or turning uploads off doesn\\'t."))
        assertFalse(body.contains("or, while signed in, use Delete all progress"))
        assertFalse(body.contains("doesn\\'t remove them"))
        assertTrue(body.startsWith("With uploads on, your plan and which of its days you\\'ve marked done are sent too"))
        assertTrue(body.endsWith("Never your name, notes, pain scores, test scores or weights. Your results upload as before."))
    }

    // ---- Coordinator wiring

    private val dir = Files.createTempDirectory("kept-coord").toFile()
    private var now = t0
    private val outbox = OutboxStore(File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(File(dir, "upload"), nowMs = { now })
    private val store = DaysDoneStore(File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    private var refresh = RefreshOutcome.Unavailable
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sent = mutableListOf<String>()
    private var reply: (String) -> UploadHttpReply = { UploadHttpReply(200, """{"applied":1,"ignored":0}""") }
    private var existingPath: suspend (String) -> String? = { it }
    private var done = mapOf("p28" to setOf(0, 1))
    private var doneFails = false

    private object NoJobs : UploadScheduler {
        override fun schedule(delayMs: Long, mode: ScheduleMode) = Unit
        override fun cancel() = Unit
    }

    private val tokens = object : UploadTokens {
        override suspend fun accessToken() = user?.let { AccountToken(it, "t-$it") }
        override suspend fun refreshAfter401() = refresh
    }
    private val sender = object : ProgressSender {
        override suspend fun changes(pathId: String, body: String, accessToken: String) = reply("changes $pathId").also { sent += "changes $pathId" }
        override suspend fun clear(pathId: String, body: String, accessToken: String) = reply("clear $pathId").also { sent += "clear $pathId" }
    }
    private val results = UploadRunner(
        { now }, Random(1), { _ -> emptyList() },
        { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
        { _, _ -> UploadHttpReply(200, """{"accepted":[],"duplicate":[],"rejected":[]}""") },
        tokens, StoreOutboxSaver(outbox),
    )

    private fun coordinator(): UploadCoordinator {
        val sync = DaysDoneSync(
            store, DaysDoneRunner({ now }, Random(1), store, sender, tokens, pathId = { it }, sendDaysDone = true),
            doneDays = { if (doneFails) throw java.io.IOException("read") else done }, existingPathId = { existingPath(it) },
        )
        return UploadCoordinator(outbox, settings, { user }, results, NoJobs, scope, { now }, sendActivity = false, daysDone = sync, sendDaysDone = true)
    }

    private suspend fun agree() { settings.enable("u1", afterRun = false); assertTrue(settings.acceptDaysDone("u1")) }

    @After fun tearDown() { scope.cancel(); dir.deleteRecursively() }

    private suspend fun sentThenSignedOut(c: UploadCoordinator) {
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow()
        c.signedOut("u1"); c.flush()
        user = null
    }

    @Test fun signOutThenSameAccountBackInStampsDeleteAllAtOrAboveTheKeptFloor() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0)), store.state()!!.keptFloors)
        now = t0 - 5_000 // the phone clock moved back while signed out
        user = "u1"
        c.signedIn("u1"); c.flush()
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
        c.clearingDaysDone(listOf("p28"))
        val clear = store.state()!!.records.single { it.userId == "u1" }.clears.single()
        assertTrue("stamp ${clear.clearedAtEpochMs}", clear.clearedAtEpochMs >= t0)
    }

    @Test fun withoutTheKeptFloorTheSameSequenceStampsLow() = runBlocking {
        // Control: a deleted account's floor is gone, so the phone's own (earlier) clock is used.
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        c.accountDeleted("u1"); c.flush()
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
        now = t0 - 5_000
        user = "u1"
        c.signedIn("u1"); c.flush()
        c.clearingDaysDone(listOf("p28"))
        assertTrue(store.state()!!.records.single { it.userId == "u1" }.clears.single().clearedAtEpochMs < t0)
    }

    @Test fun aDifferentAccountSigningInKeepsTheFloor() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        user = "u2"
        c.signedIn("u2"); c.flush()
        c.signedOut("u2"); c.flush()
        c.accountDeleted("u2"); c.flush()
        c.accountGone("u2"); c.flush()
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0)), store.state()!!.keptFloors)
        assertEquals(mapOf("u1" to t0), store.state()!!.keptSignedOutAtMs)
    }

    @Test fun purgedAtThirtyDaysNotBeforeAndFromNowWhenTheClockWentBack() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        now = t0 + Outbox.SIGNED_OUT_KEEP_MS - 1
        c.runNow()
        assertEquals(1, store.state()!!.keptFloors.size)
        now = t0 + Outbox.SIGNED_OUT_KEEP_MS
        c.runNow()
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
        assertEquals(emptyMap<String, Long>(), store.state()!!.keptSignedOutAtMs)
    }

    @Test fun clockBackPurgeCountsFromNowAtStart() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        now = t0 - 10 * day
        c.start()
        assertEquals(mapOf("u1" to now), store.state()!!.keptSignedOutAtMs)
        now += Outbox.SIGNED_OUT_KEEP_MS - 1
        c.start()
        assertEquals(1, store.state()!!.keptFloors.size)
        now += 1
        c.start()
        assertEquals(0, store.state()!!.keptFloors.size)
    }

    @Test fun accountDeletedAndAccountGoneRemoveThatAccountsFloorsAtOnce() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        store.apply { DaysDone.signOut(stateOf(rec("u2", sent = 9)), "u2", paths, t0, true).let { o -> it.copy(keptFloors = it.keptFloors + o.keptFloors, keptSignedOutAtMs = it.keptSignedOutAtMs + o.keptSignedOutAtMs) } }
        c.accountDeleted("u1"); c.flush()
        assertEquals(listOf("u2"), store.state()!!.keptFloors.map { it.userId })
        assertEquals(setOf("u2"), store.state()!!.keptSignedOutAtMs.keys)
        c.accountGone("u2"); c.flush()
        assertEquals(DaysDoneState(seen = store.state()!!.seen), store.state())
    }

    @Test fun aSignedOutDeleteAllKeepsTheFloors() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        c.clearingDaysDone(listOf("p28"))
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0)), store.state()!!.keptFloors)
        assertEquals(mapOf("u1" to t0), store.state()!!.keptSignedOutAtMs)
    }

    @Test fun signedInBackfillKeepsStampsAtTheirSeenTimeWithoutAClearedFloor() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        now = t0 + 60_000
        user = "u1"
        c.signedIn("u1"); c.flush()
        val r = store.state()!!.records.single { it.userId == "u1" }
        assertEquals(t0, r.sentMaxMs)
        assertTrue(r.pending.isNotEmpty())
        // Day 1 keeps the time this phone saw it; day 0 has none, so the sign-in time; neither is lifted.
        assertEquals(mapOf(0 to t0 + 60_000, 1 to t0), r.pending.associate { it.day to it.changedAtEpochMs })
    }

    @Test fun runnerSignOutLeavesFloorOnlyRecordsThatTheCoordinatorSignOutKeeps() = runBlocking {
        agree()
        val c = coordinator()
        // p28 has a change to send; p29 is floor-only (nothing to send).
        store.apply { it.copy(records = listOf(rec(sent = t0 + 1).copy(pending = listOf(PendingDay(1, true, t0))), rec(p = "p29", sent = t0 + 2))) }
        reply = { UploadHttpReply(401) }
        refresh = RefreshOutcome.SignedOut
        c.runNow()
        val mid = store.state()!!
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 1, unansweredMs = t0)), mid.keptFloors)
        assertEquals(listOf("p29"), mid.records.map { it.programmeId }) // floor-only, awaiting the coordinator's sign-out
        assertEquals(setOf("u1"), mid.keptSignedOutAtMs.keys)
        c.signedOut("u1"); c.flush()
        val end = store.state()!!
        assertEquals(emptyList<DaysDoneRecord>(), end.records)
        assertEquals(setOf("p28", "p29"), end.keptFloors.map { it.pathId }.toSet())
        assertEquals(mapOf("u1" to t0), end.keptSignedOutAtMs)
    }

    @Test fun aFloorOnlyRecordWithNoUsablePathAtCoordinatorSignOutIsDropped() = runBlocking {
        // Documented limit: no existing path id at sign-out means nothing to match at sign-in, so it goes.
        agree()
        val c = coordinator()
        store.apply { it.copy(records = listOf(rec(p = "p29", sent = t0 + 2))) }
        existingPath = { null }
        c.signedOut("u1"); c.flush()
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
    }

    // ---- Review fixes (R1, R2, R3, P1, S1)

    private val keep = Outbox.SIGNED_OUT_KEEP_MS
    private val both = mapOf("p28" to "p28", "p29" to "p29")

    @Test fun doneDaysFailingAtSignInKeepsEveryFloorAndClearsTheMarkThenStartRestores() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        now = t0 - 5_000
        user = "u1"
        doneFails = true
        c.signedIn("u1"); c.flush()
        val mid = store.state()!!
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0)), mid.keptFloors)
        assertEquals(emptyMap<String, Long>(), mid.keptSignedOutAtMs)
        assertEquals(emptyList<DaysDoneRecord>(), mid.records)
        // The next app start retries for the signed-in account; only then are floors restored.
        doneFails = false
        c.start()
        val end = store.state()!!
        assertEquals(emptyList<KeptFloor>(), end.keptFloors)
        assertEquals(t0, end.records.single { it.userId == "u1" }.sentMaxMs)
        // And a Delete all after the retried restore is stamped at or above the floor.
        c.clearingDaysDone(listOf("p28"))
        assertTrue(store.state()!!.records.single { it.userId == "u1" }.clears.single().clearedAtEpochMs >= t0)
    }

    @Test fun aFailingPathReadForOneProgrammeKeepsThatFloorUntilALaterCompleteRestore() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { DaysDone.signOut(stateOf(rec(sent = t0 + 5), rec(p = "p29", sent = t0 + 6)), "u1", both, t0, true) }
        done = mapOf("p28" to setOf(1), "p29" to setOf(1))
        existingPath = { if (it == "p29") throw java.io.IOException("path") else it }
        user = "u1"
        c.signedIn("u1"); c.flush()
        val mid = store.state()!!
        assertEquals(t0 + 5, mid.records.single { it.programmeId == "p28" }.sentMaxMs)
        assertNull(mid.records.firstOrNull { it.programmeId == "p29" }?.sentMaxMs)
        assertEquals(listOf(KeptFloor("u1", "p29", sentMaxMs = t0 + 6)), mid.keptFloors)
        assertEquals(emptyMap<String, Long>(), mid.keptSignedOutAtMs)
        existingPath = { it }
        c.start()
        val end = store.state()!!
        assertEquals(emptyList<KeptFloor>(), end.keptFloors)
        assertEquals(t0 + 6, end.records.single { it.programmeId == "p29" }.sentMaxMs)
        assertEquals(t0 + 5, end.records.single { it.programmeId == "p28" }.sentMaxMs)
    }

    @Test fun aCompleteRestoreDropsAFloorWhoseProgrammeIsGone() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { DaysDone.signOut(stateOf(rec(sent = t0 + 5), rec(p = "p29", sent = t0 + 6)), "u1", both, t0, true) }
        user = "u1"
        c.signedIn("u1"); c.flush() // done has only p28
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
        assertNull(store.state()!!.records.firstOrNull { it.programmeId == "p29" })
    }

    private val unansweredClear = { sent: Long -> PendingClear("p28", t0, sentMs = sent) }
    private fun stateWithClear(sent: Long, serverMs: Long? = null) =
        DaysDoneState(records = listOf(DaysDoneRecord("u1", "p28", clears = listOf(unansweredClear(sent)))), serverSeenMs = serverMs)

    @Test fun aClearSentWithNoAnswerBecomesAClearedFloorCappedAtServerTimePlus24hMinus1s() {
        val now = t0 + 1000
        // No saved server time: capped from now.
        val out = DaysDone.signOut(stateWithClear(t0 + 10 * day), "u1", paths, now, true)
        assertEquals(listOf(KeptFloor("u1", "p28", clearedMs = now + day - 1000)), out.keptFloors)
        // A plausible saved server time ahead of now is the base; one behind now is not.
        val ahead = DaysDone.signOut(stateWithClear(t0 + 10 * day, serverMs = now + 5 * 3_600_000), "u1", paths, now, true)
        assertEquals(now + 5 * 3_600_000 + day - 1000, ahead.keptFloors.single().clearedMs)
        val behind = DaysDone.signOut(stateWithClear(t0 + 10 * day, serverMs = now - 10 * day), "u1", paths, now, true)
        assertEquals(now + day - 1000, behind.keptFloors.single().clearedMs)
        // An implausible one is ignored.
        val bad = DaysDone.signOut(stateWithClear(t0 + 10 * day, serverMs = Long.MAX_VALUE), "u1", paths, now, true)
        assertEquals(now + day - 1000, bad.keptFloors.single().clearedMs)
        // A stamp under the cap is kept as it was.
        assertEquals(t0 + 3_600_000, DaysDone.signOut(stateWithClear(t0 + 3_600_000), "u1", paths, now, true).keptFloors.single().clearedMs)
        // Same floor as giving that clear up would leave.
        val s = stateWithClear(t0 + 10 * day).copy(records = listOf(DaysDoneRecord("u1", "p28", clears = listOf(PendingClear("p28", t0 - 1, sentMs = t0 + 10 * day)))))
        val gaveUp = DaysDone.giveUpClear(s, "u1", "p28", s.records.single().clears.single(), now)
        assertEquals(gaveUp.records.single().clearedMs, DaysDone.signOut(s, "u1", paths, now, true).keptFloors.single().clearedMs)
    }

    @Test fun afterSignInABackfillLiftsOnlyDaysStampedAtOrBelowTheClearedFloor() {
        val now = t0 + 1000
        val cleared = now + day - 1000 // the cap of a far-ahead unanswered clear
        val out = DaysDone.signOut(stateWithClear(t0 + 10 * day), "u1", paths, now, true)
        val back = DaysDone.signIn(out, "u1", paths, true)
        assertEquals(cleared, back.records.single().clearedMs)
        val seen = SeenDays(done = mapOf(1 to t0, 2 to cleared, 3 to cleared + 500))
        val b = DaysDone.backfill(back.copy(seen = mapOf("p28" to seen)), "u1", mapOf("p28" to setOf(1, 2, 3)), now)
        assertEquals(mapOf(1 to cleared + 1, 2 to cleared + 2, 3 to cleared + 500), b.records.single().pending.associate { it.day to it.changedAtEpochMs })
    }

    @Test fun clearSentNoAnswerSignOutSignInThenBackfillIsLiftedAboveTheClearStamp() = runBlocking {
        agree()
        val c = coordinator()
        c.onDaysDoneChanged("p28", setOf(1)); c.flush()
        c.runNow() // the change is answered: sentMax t0
        now = t0 + 1000
        c.clearingDaysDone(listOf("p28"))
        c.onDaysDoneChanged("p28", setOf(1)); c.flush() // day 1 done again right after: seen at the clear's stamp
        reply = { throw java.io.IOException("no answer") }
        c.runNow() // the clear goes out with no answer
        assertEquals(t0 + 1000, store.state()!!.records.single().clears.single().sentMs)
        c.signedOut("u1"); c.flush()
        user = null
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0, clearedMs = t0 + 1000)), store.state()!!.keptFloors)
        now = t0 + 2000
        user = "u1"
        c.signedIn("u1"); c.flush()
        val r = store.state()!!.records.single { it.userId == "u1" }
        assertEquals(t0 + 1000, r.clearedMs)
        // Day 1 was seen again at t0 + 1000, at or below the cleared floor: lifted just above it. Day 0 is new: not lifted.
        assertEquals(mapOf(0 to t0 + 2000, 1 to t0 + 1001), r.pending.associate { it.day to it.changedAtEpochMs })
    }

    private fun keptTwo(): DaysDoneState {
        val base = DaysDone.signOut(stateOf(rec(sent = t0 + 5), rec("u2", sent = t0 + 6)), "u1", paths, t0, true)
        return DaysDone.signOut(base, "u2", paths, t0, true).copy(records = listOf(rec(sent = t0 + 9)))
    }

    @Test fun purgeRemovesASignedInAccountsFloorOnlyRecordsOnlyWhenItsOwnMarkExpiredAndNeverItsOtherRecords() {
        val s = keptTwo().copy(keptSignedOutAtMs = mapOf("u1" to t0, "u2" to t0 + 5 * day))
        val at = t0 + keep
        // Expired mark, signed in: the floor-only record (only sentMaxMs) goes with the account's kept floors; u2's stay.
        val p = DaysDone.purgeKept(s, at, "u1")
        assertEquals(emptyList<DaysDoneRecord>(), p.records)
        assertEquals(listOf("u2"), p.keptFloors.map { it.userId })
        assertEquals(setOf("u2"), p.keptSignedOutAtMs.keys)
        // Records with something sent, pending, clearing or in flight stay despite the expired mark.
        val live = listOf(
            rec(sent = t0 + 9).copy(sent = setOf(1)),
            rec(p = "p29", sent = t0 + 9).copy(pending = listOf(PendingDay(1, true, t0))),
            rec(p = "p30").copy(clears = listOf(PendingClear("p30", t0))),
            rec(p = "p31", sending = t0 + 3),
        )
        assertEquals(live, DaysDone.purgeKept(s.copy(records = live), at, "u1").records)
        // Mark not yet expired: the floor-only record stays.
        val early = DaysDone.purgeKept(s, at - 1, "u1")
        assertEquals(listOf(rec(sent = t0 + 9)), early.records)
        assertEquals(setOf("u1", "u2"), early.keptFloors.map { it.userId }.toSet())
        // No mark for the signed-in account at all: its floors and records stay (a sign-in cleared it, a restore may be pending).
        val unmarked = DaysDone.purgeKept(s.copy(keptSignedOutAtMs = mapOf("u2" to t0)), at - 1, "u1")
        assertEquals(setOf("u1", "u2"), unmarked.keptFloors.map { it.userId }.toSet())
        assertEquals(listOf(rec(sent = t0 + 9)), unmarked.records)
    }

    @Test fun signInClearsTheMarkWhetherCompleteOrNot() {
        val out = DaysDone.signOut(stateOf(rec(sent = t0 + 5), rec(p = "p29", sent = t0 + 6)), "u1", both, t0, true)
        assertEquals(mapOf("u1" to t0), out.keptSignedOutAtMs)
        for (complete in listOf(true, false)) {
            val back = DaysDone.signIn(out, "u1", paths, complete)
            assertEquals("complete $complete", emptyMap<String, Long>(), back.keptSignedOutAtMs)
            assertEquals(t0 + 5, back.records.single().sentMaxMs)
            // The floor not matched stays only when the read was incomplete.
            assertEquals(if (complete) emptyList() else listOf(KeptFloor("u1", "p29", sentMaxMs = t0 + 6)), back.keptFloors)
        }
    }

    @Test fun signingInAtExactlyThirtyDaysOrLaterDoesNotRestoreTheFloorButJustUnderDoes() = runBlocking {
        for ((offset, restored) in listOf(keep - 1 to true, keep to false, keep + 5 * day to false)) {
            store.apply { DaysDoneState() }
            now = t0
            agree()
            val c = coordinator()
            sentThenSignedOut(c)
            now = t0 + offset
            user = "u1"
            c.signedIn("u1"); c.flush()
            val s = store.state()!!
            assertEquals("offset $offset", if (restored) t0 else null, s.records.single { it.userId == "u1" }.sentMaxMs)
            assertEquals("offset $offset", emptyList<KeptFloor>(), s.keptFloors)
            assertEquals("offset $offset", emptyMap<String, Long>(), s.keptSignedOutAtMs)
            user = "u1"
        }
    }

    @Test fun purgeDropsOtherAccountsKeptFloorsWithNoMarkButNotTheSignedInOnes() {
        val s = DaysDoneState(keptFloors = listOf(KeptFloor("u1", "p28", sentMaxMs = 1), KeptFloor("u2", "p28", sentMaxMs = 2)), keptSignedOutAtMs = mapOf("u2" to t0))
        assertEquals(listOf("u2"), DaysDone.purgeKept(s, t0, null).keptFloors.map { it.userId })
        assertEquals(listOf("u1", "u2"), DaysDone.purgeKept(s, t0, "u1").keptFloors.map { it.userId })
        assertEquals(listOf("u2"), DaysDone.purgeKept(s, t0, "u3").keptFloors.map { it.userId })
    }

    private fun crowd(n: Int, unmarked: Set<Int> = emptySet()) = DaysDoneState(
        keptFloors = (0 until n).map { KeptFloor("a$it", "p28", sentMaxMs = it.toLong()) },
        keptSignedOutAtMs = (0 until n).filter { it !in unmarked }.associate { "a$it" to t0 + it },
    )

    @Test fun theKeptFloorTrimKeepsTheAccountSigningOutThenOthersNewestMarkFirstMissingMarkOldest() {
        val max = DaysDone.MAX_KEPT_FLOORS
        // Mark order is the account number; a0 has no mark and is the oldest.
        val s = crowd(max, unmarked = setOf(0)).copy(records = listOf(rec("me", sent = 77)))
        val out = DaysDone.signOut(s, "me", paths, t0 + 1_000_000, true)
        assertEquals(max, out.keptFloors.size)
        assertTrue(out.keptFloors.any { it.userId == "me" })
        assertFalse(out.keptFloors.any { it.userId == "a0" })
        assertTrue(out.keptFloors.any { it.userId == "a1" })
        assertFalse("a0" in out.keptSignedOutAtMs)
        // Every account marked: the oldest mark (a0) goes first, and two floors of the account push out two accounts.
        val marked = crowd(max).copy(records = listOf(rec("me", sent = 77), rec("me", p = "p29", sent = 78)))
        val two = DaysDone.signOut(marked, "me", both, t0 + 1_000_000, true)
        assertEquals(max, two.keptFloors.size)
        assertEquals(2, two.keptFloors.count { it.userId == "me" })
        assertEquals(setOf("a0", "a1"), (0 until max).map { "a$it" }.toSet() - two.keptFloors.map { it.userId }.toSet())
        assertEquals(setOf("a0", "a1"), marked.keptSignedOutAtMs.keys - two.keptSignedOutAtMs.keys)
        assertEquals(t0 + 1_000_000, two.keptSignedOutAtMs["me"])
    }

    // ---- Round 2 (N1, N2, P3)

    @Test fun aPathReadErrorAtSignOutKeepsThatProgrammesFloorOnTheDeviceAndDeleteAllAfterSignInIsStampedAtOrAboveIt() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { it.copy(records = listOf(rec(sent = t0 + 5), rec(p = "p29", sent = t0 + 6))) }
        existingPath = { if (it == "p29") throw java.io.IOException("path") else it }
        c.signedOut("u1"); c.flush()
        user = null
        val out = store.state()!!
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 5)), out.keptFloors)
        assertEquals(listOf(rec(p = "p29", sent = t0 + 6)), out.records)
        assertEquals(mapOf("u1" to t0), out.keptSignedOutAtMs)
        now = t0 - 5_000 // the phone clock moved back while signed out
        existingPath = { it }
        done = mapOf("p28" to setOf(1), "p29" to setOf(1))
        user = "u1"
        c.signedIn("u1"); c.flush()
        assertEquals(emptyList<KeptFloor>(), store.state()!!.keptFloors)
        c.clearingDaysDone(listOf("p28", "p29"))
        val r = store.state()!!.records.filter { it.userId == "u1" }.associateBy { it.programmeId }
        assertTrue(r.getValue("p28").clears.single().clearedAtEpochMs >= t0 + 5)
        assertTrue(r.getValue("p29").clears.single().clearedAtEpochMs >= t0 + 6)
    }

    @Test fun withNoReadErrorARecordWithoutAPathIsDroppedWhileOthersAreKept() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { it.copy(records = listOf(rec(sent = t0 + 5), rec(p = "p29", sent = t0 + 6))) }
        existingPath = { if (it == "p29") null else it }
        c.signedOut("u1"); c.flush()
        assertEquals(emptyList<DaysDoneRecord>(), store.state()!!.records)
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0 + 5)), store.state()!!.keptFloors)
    }

    @Test fun deleteAllWhileSignedInUsesAKeptFloorLeftByAnIncompleteRestore() = runBlocking {
        agree()
        val c = coordinator()
        sentThenSignedOut(c)
        now = t0 - 5_000
        user = "u1"
        doneFails = true
        c.signedIn("u1"); c.flush()
        assertEquals(listOf(KeptFloor("u1", "p28", sentMaxMs = t0)), store.state()!!.keptFloors) // restore did not finish
        c.clearingDaysDone(listOf("p28"))
        assertTrue(store.state()!!.records.single { it.userId == "u1" }.clears.single().clearedAtEpochMs >= t0)
    }

    @Test fun deleteAllIgnoresAnotherAccountsKeptFloorForTheSamePathId() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { DaysDone.signOut(stateOf(rec("u2", sent = t0 + 10 * day)), "u2", paths, t0, true) }
        now = t0 - 5_000
        c.clearingDaysDone(listOf("p28"))
        val s = store.state()!!
        assertEquals(now, s.records.single { it.userId == "u1" }.clears.single().clearedAtEpochMs)
        assertEquals(listOf(KeptFloor("u2", "p28", sentMaxMs = t0 + 10 * day)), s.keptFloors)
    }

    @Test fun deleteAllDoesNotUseAnExpiredKeptFloor() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { DaysDone.signOut(stateOf(rec(sent = t0 + 10 * day)), "u1", paths, t0, true) }
        now = t0 + keep
        c.clearingDaysDone(listOf("p28"))
        val s = store.state()!!
        assertEquals(now, s.records.single { it.userId == "u1" }.clears.single().clearedAtEpochMs)
        assertEquals(emptyList<KeptFloor>(), s.keptFloors)
    }

    @Test fun floorOnlyRecordsFromARunnerSignOutAreGoneAfterThirtyDaysWithoutAStartThenSignInAndDeleteAllUsePhoneTime() = runBlocking {
        agree()
        val c = coordinator()
        store.apply { it.copy(records = listOf(rec(sent = t0 + 1).copy(pending = listOf(PendingDay(1, true, t0))), rec(p = "p29", sent = t0 + 2))) }
        reply = { UploadHttpReply(401) }
        refresh = RefreshOutcome.SignedOut
        c.runNow()
        assertEquals(listOf("p29"), store.state()!!.records.map { it.programmeId }) // floor-only, no coordinator sign-out yet
        user = null
        now = t0 + keep + day // no app start or purge in between
        user = "u1"
        c.signedIn("u1"); c.flush()
        val s = store.state()!!
        assertTrue("records ${s.records}", s.records.none { it.sentMaxMs != null || it.clearedMs != null || it.unansweredMs != null })
        assertEquals(emptyList<KeptFloor>(), s.keptFloors)
        assertEquals(emptyMap<String, Long>(), s.keptSignedOutAtMs)
        c.clearingDaysDone(listOf("p28", "p29"))
        val after = store.state()!!.records.filter { it.userId == "u1" }
        assertTrue(after.isNotEmpty())
        assertTrue(after.all { r -> r.clears.all { it.clearedAtEpochMs == now } })
    }
}
