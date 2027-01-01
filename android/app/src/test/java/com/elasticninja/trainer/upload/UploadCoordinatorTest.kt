package com.elasticninja.trainer.upload

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Queueing, account events and the job's scheduling (D34) over real stores in a temp folder. Synthetic ids only.
 *  Pinned to the training-only switch (sendActivity off); after-run uploads are covered by PostRunUploadTest. */
class UploadCoordinatorTest {
    private val dir = Files.createTempDirectory("uploads").toFile()
    private var now = 1_767_000_000_000L
    private val outbox = OutboxStore(java.io.File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(java.io.File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stored = HashMap<String, SessionResult>()
    @Volatile private var reply: suspend (String) -> UploadHttpReply = { body -> accept(body) }
    private val ended = mutableListOf<String>()

    private class Calls : UploadScheduler {
        val seen = mutableListOf<String>()
        override fun schedule(delayMs: Long, mode: ScheduleMode) { seen += "schedule $delayMs $mode" }
        override fun cancel() { seen += "cancel" }
    }

    private val jobs = Calls()

    private fun ids(body: String) = Regex("\"resultId\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
    private fun accept(body: String) = UploadHttpReply(200, """{"accepted":[${ids(body).joinToString(",") { "\"$it\"" }}],"duplicate":[],"rejected":[]}""")

    private val runner = UploadRunner(
        nowMs = { now },
        random = Random(1),
        results = UploadResultSource { ids -> ids.mapNotNull { stored[it] } },
        preparer = UploadPreparer { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
        sender = UploadSender { body, _ -> reply(body) },
        tokens = object : UploadTokens {
            override suspend fun accessToken() = user?.let { AccountToken(it, "t-$it") }
            override suspend fun refreshAfter401() = RefreshOutcome.Unavailable
        },
        saver = StoreOutboxSaver(outbox),
    )

    /** Results only: days done (on since ET-80) are covered by DaysDoneSyncTest and DaysDoneNoticeTest. */
    private fun coordinator(backendOn: Boolean = true) =
        UploadCoordinator(outbox, settings, { user }, runner, jobs, scope, { now }, backendOn, endSession = { ended += it }, sendActivity = false, sendDaysDone = false)

    private fun saved(id: String) = SessionResult(id, "p1", "s1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("e1", 1, 10, 40, false)))
        .also { stored[id] = it }

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun queuesOnlyWhileSignedInWithTheSwitchOn() = runBlocking {
        val c = coordinator()
        c.onResultSaved(saved("r-off").id) // switch off
        user = null
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r-signed-out").id) // signed out
        user = "u2"
        c.onResultSaved(saved("r-other").id) // on for another account
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(emptyList<String>(), jobs.seen)

        user = "u1"
        c.onResultSaved(saved("r-on").id)
        assertEquals(listOf("r-on" to "u1"), outbox.state().entries.map { it.resultId to it.userId })
        assertEquals(listOf("schedule 0 Keep"), jobs.seen) // nothing known yet in this process: keep any old job
        assertEquals(UploadStatus(enabled = true, waiting = 1), c.status.value)
    }

    @Test fun switchingOnSchedulesWhatIsDueAndOffCancelsAndKeepsTheQueue() = runBlocking {
        val c = coordinator()
        c.setUploads(true); c.flush()
        assertEquals(UploadSettings("u1"), settings.get())
        assertEquals(emptyList<String>(), jobs.seen) // nothing due, nothing scheduled
        c.onResultSaved(saved("r1").id)
        c.setUploads(false); c.flush()
        assertEquals(UploadSettings.OFF, settings.get())
        assertEquals(listOf("schedule 0 Keep", "cancel"), jobs.seen)
        assertEquals(listOf("r1"), outbox.state().entries.map { it.resultId }) // kept, unsent
        assertEquals(UploadStatus(enabled = false, waiting = 1), c.status.value)
        c.onResultSaved(saved("r2").id) // off again: not queued
        assertEquals(1, outbox.state().entries.size)
        c.setUploads(true); c.flush()
        assertEquals("schedule 0 Replace", jobs.seen.last()) // this process knows nothing is scheduled
    }

    @Test fun accountEventsMapToTheOutboxAndTheSwitch() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        jobs.seen.clear()

        c.signedOut("u1"); c.flush()
        assertEquals(now, outbox.state().signedOutAtEpochMs["u1"]) // 30-day clock started
        assertEquals(listOf("cancel"), jobs.seen)
        c.signedIn("u1"); c.flush()
        assertEquals(emptyMap<String, Long>(), outbox.state().signedOutAtEpochMs)
        assertEquals(listOf("cancel", "schedule 0 Replace"), jobs.seen)

        c.accountGone("u1"); c.flush()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries) // purged at once
        assertEquals(UploadSettings.OFF, settings.get()) // switch off for that account
        assertEquals("cancel", jobs.seen.last())

        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r2").id)
        c.accountDeleted("u1"); c.flush()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(UploadSettings.OFF, settings.get())

        settings.enable("u2", afterRun = false)
        c.accountDeleted("u1"); c.flush()
        assertEquals(UploadSettings("u2"), settings.get()) // another account's switch is left alone
    }

    @Test fun appStartPurgesExpiredSignedOutAccounts() = runBlocking {
        settings.enable("old", afterRun = false)
        outbox.enqueue("r-old", "old", UploadSettings("old"))
        outbox.signOut("old")
        now += Outbox.SIGNED_OUT_KEEP_MS
        coordinator().start()
        assertEquals(OutboxState(), outbox.state())
    }

    @Test fun runUploadsThenSchedulesFromTheHintNeverSooner() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        jobs.seen.clear()
        c.runNow()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(emptyList<String>(), jobs.seen) // drained: nothing more to schedule
        assertEquals(UploadStatus(enabled = true, waiting = 0), c.status.value)

        reply = { UploadHttpReply(429, null, retryAfterSeconds = 600) }
        c.onResultSaved(saved("r2").id)
        jobs.seen.clear()
        c.runNow()
        assertEquals(listOf("schedule 600000 AfterCurrent"), jobs.seen)
        // A new result inside the wait does not pull the run forward.
        now += 1_000
        c.onResultSaved(saved("r3").id)
        assertEquals(listOf("schedule 600000 AfterCurrent"), jobs.seen)
    }

    @Test fun aSaveAfterSignOutQueuesNothingAndKeepsTheClock() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        // The session is signed out before it fires the event; the save comes after.
        user = null
        c.signedOut("u1")
        c.onResultSaved(saved("r1").id)
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(now, outbox.state().signedOutAtEpochMs["u1"])
    }

    @Test fun aSaveBeforeSignOutIsQueuedAndTheClockStillStarts() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        user = null
        c.signedOut("u1"); c.flush()
        assertEquals(listOf("r1"), outbox.state().entries.map { it.resultId })
        assertEquals(now, outbox.state().signedOutAtEpochMs["u1"])
        // A save that read the user just before the sign-out landed still cannot erase the mark.
        assertTrue(outbox.enqueue("r2", "u1", UploadSettings("u1")))
        assertEquals(now, outbox.state().signedOutAtEpochMs["u1"])
        assertEquals(1, outbox.state().entries.size)
        now += Outbox.SIGNED_OUT_KEEP_MS
        c.start()
        assertEquals(OutboxState(), outbox.state()) // wiped after 30 days
    }

    @Test fun accountGoneFromTheUploadTurnsTheSwitchOffAndEndsTheSession() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        reply = { UploadHttpReply(401, "{\"error\":\"account_gone\"}") }
        c.runNow()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(UploadSettings.OFF, settings.get())
        assertEquals(listOf("u1"), ended)
    }

    @Test fun aSignOutDuringARunCancelsAndNothingIsRescheduled() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        c.onResultSaved(saved("r2").id)
        jobs.seen.clear()
        val sending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        reply = { body -> sending.complete(Unit); release.await(); UploadHttpReply(503, null) }
        val run = scope.launch { c.runNow() }
        sending.await()
        user = null
        c.signedOut("u1"); c.flush()
        assertEquals(listOf("cancel"), jobs.seen) // cancels even while running
        release.complete(Unit)
        run.join()
        assertEquals(listOf("cancel"), jobs.seen) // signed out: the run schedules nothing
        assertEquals(2, outbox.state().entries.size) // kept for the 30 days
    }

    @Test fun heldResultsAreCountedApartFromThoseWaiting() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        reply = { UploadHttpReply(400, "{\"error\":\"invalid_request\"}") } // the server refuses the batch: held
        c.runNow()
        assertEquals(UploadStatus(enabled = true, waiting = 0, held = 1), c.status.value)
        reply = { body -> accept(body) }
        c.onResultSaved(saved("r2").id)
        assertEquals(UploadStatus(enabled = true, waiting = 1, held = 1), c.status.value)
        c.setUploads(false); c.flush()
        assertEquals(UploadStatus(enabled = false, waiting = 1, held = 1), c.status.value)
    }

    @Test fun appStartKeepsAJobTheLastProcessScheduled() = runBlocking {
        settings.enable("u1", afterRun = false)
        outbox.enqueue("r1", "u1", UploadSettings("u1"))
        coordinator().start()
        assertEquals(listOf("schedule 0 Keep"), jobs.seen)
    }

    @Test fun nothingRunsOrQueuesWithoutABackend() = runBlocking {
        val c = coordinator(backendOn = false)
        settings.enable("u1", afterRun = false)
        c.start()
        c.onResultSaved(saved("r1").id)
        c.runNow()
        assertEquals(OutboxState(), outbox.state())
        assertEquals(emptyList<String>(), jobs.seen)
    }

    @Test fun storageFullResultsAreCountedApartAndTriedAgainOnlyAtStartOrSignIn() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        c.onResultSaved(saved("r2").id)
        reply = { UploadHttpReply(403, "{\"error\":\"storage_full\"}") }
        c.runNow()
        assertEquals(UploadStatus(enabled = true, waiting = 0, held = 0, storageFull = 2), c.status.value)
        jobs.seen.clear()
        c.onResultSaved(saved("r3").id) // waits behind the full storage; no job is scheduled
        assertEquals(UploadStatus(enabled = true, waiting = 1, held = 0, storageFull = 2), c.status.value)
        assertEquals(emptyList<String>(), jobs.seen)
        coordinator().start() // a process start (the upload job's cold start too) releases nothing
        assertEquals(2, outbox.state().entries.count { it.storageFull })
        c.appOpened(); c.flush() // the user opening the app tries them once more
        assertEquals(0, outbox.state().entries.count { it.storageFull })
        reply = { UploadHttpReply(403, "{\"error\":\"storage_full\"}") }
        c.runNow()
        assertEquals(3, outbox.state().entries.count { it.storageFull })
        c.signedIn("u1"); c.flush()
        assertEquals(0, outbox.state().entries.count { it.storageFull })
    }

    @Test fun appOpenedDuringARunNeverClearsTheMarkThatRunSets() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.onResultSaved(saved("r1").id)
        val sending = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        reply = { sending.complete(Unit); release.await(); UploadHttpReply(403, "{\"error\":\"storage_full\"}") }
        val run = scope.launch { c.runNow() }
        sending.await()
        c.appOpened(); c.flush() // lands mid-run
        release.complete(Unit)
        run.join()
        assertTrue(outbox.state().entries.single().storageFull)
        c.flush()
        assertEquals(UploadStatus(enabled = true, waiting = 0, held = 0, storageFull = 1), c.status.value)
    }
}
