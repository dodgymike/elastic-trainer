package com.elasticninja.trainer.upload

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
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

/** Queueing, account events and the job's scheduling (D34) over real stores in a temp folder. Synthetic ids only. */
class UploadCoordinatorTest {
    private val dir = Files.createTempDirectory("uploads").toFile()
    private var now = 1_767_000_000_000L
    private val outbox = OutboxStore(java.io.File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(java.io.File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stored = HashMap<String, SessionResult>()
    private var reply: (String) -> UploadHttpReply = { body -> accept(body) }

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

    private fun coordinator(backendOn: Boolean = true) =
        UploadCoordinator(outbox, settings, { user }, runner, jobs, scope, { now }, backendOn)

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
        settings.enable("u1")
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
        settings.enable("u1")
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

        settings.enable("u1")
        c.onResultSaved(saved("r2").id)
        c.accountDeleted("u1"); c.flush()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(UploadSettings.OFF, settings.get())

        settings.enable("u2")
        c.accountDeleted("u1"); c.flush()
        assertEquals(UploadSettings("u2"), settings.get()) // another account's switch is left alone
    }

    @Test fun appStartPurgesExpiredSignedOutAccounts() = runBlocking {
        settings.enable("old")
        outbox.enqueue("r-old", "old", UploadSettings("old"))
        outbox.signOut("old")
        now += Outbox.SIGNED_OUT_KEEP_MS
        coordinator().start()
        assertEquals(OutboxState(), outbox.state())
    }

    @Test fun runUploadsThenSchedulesFromTheHintNeverSooner() = runBlocking {
        val c = coordinator()
        settings.enable("u1")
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

    @Test fun nothingRunsOrQueuesWithoutABackend() = runBlocking {
        val c = coordinator(backendOn = false)
        settings.enable("u1")
        c.start()
        c.onResultSaved(saved("r1").id)
        c.runNow()
        assertEquals(OutboxState(), outbox.state())
        assertEquals(emptyList<String>(), jobs.seen)
    }
}
