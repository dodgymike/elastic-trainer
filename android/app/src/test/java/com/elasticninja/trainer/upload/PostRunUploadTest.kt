package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import java.nio.file.Files
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** After-run sessions in the upload queue (D42, D44), over real stores in a temp folder. Synthetic ids only. */
class PostRunUploadTest {
    private val dir = Files.createTempDirectory("postrun-uploads").toFile()
    private var now = 1_767_000_000_000L
    private val outbox = OutboxStore(java.io.File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(java.io.File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stored = HashMap<String, SessionResult>()
    private val bodies = mutableListOf<String>()
    private val builtIn = mapOf("post-run-v1" to setOf("full", "short", "pr-walk", "pr-bridge"), "d28" to setOf("day1", "squat"))

    private object NoJobs : UploadScheduler {
        override fun schedule(delayMs: Long, mode: ScheduleMode) = Unit
        override fun cancel() = Unit
    }

    private fun ids(body: String) = Regex("\"resultId\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()

    private fun runner(sendActivity: Boolean) = UploadRunner(
        nowMs = { now },
        random = Random(1),
        results = UploadResultSource { ids -> ids.mapNotNull { stored[it] } },
        preparer = UploadPreparer { rs, at ->
            UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(builtIn, emptySet()), at, sendActivity = sendActivity)
        },
        sender = UploadSender { body, _ ->
            bodies += body
            UploadHttpReply(200, """{"accepted":[${ids(body).joinToString(",") { "\"$it\"" }}],"duplicate":[],"rejected":[]}""")
        },
        tokens = object : UploadTokens {
            override suspend fun accessToken() = user?.let { AccountToken(it, "t-$it") }
            override suspend fun refreshAfter401() = RefreshOutcome.Unavailable
        },
        saver = StoreOutboxSaver(outbox),
    )

    /** After-run only: days done (on since ET-80) are covered by DaysDoneSyncTest and DaysDoneNoticeTest. */
    private fun coordinator(sendActivity: Boolean = true) =
        UploadCoordinator(outbox, settings, { user }, runner(sendActivity), NoJobs, scope, { now }, sendActivity = sendActivity, sendDaysDone = false)

    private fun postRun(id: String, completed: Boolean = true) = SessionResult(
        id, "post-run-v1", "full", now - 600_000, now - 1_000, 540, completed,
        listOf(ExerciseLog("pr-walk", 0, 0, 0, true), ExerciseLog("pr-bridge", 2, 20, 60, false)),
    ).also { stored[id] = it }

    private fun training(id: String) =
        SessionResult(id, "d28", "day1", now - 60_000, now - 1_000, 50, true, listOf(ExerciseLog("squat", 1, 10, 40, false)))
            .also { stored[id] = it }

    private fun sent() = bodies.flatMap { b -> Json.parseToJsonElement(b).jsonObject["results"]!!.jsonArray.map { it.jsonObject } }

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun aFinalRecordIsQueuedOnceAndSentAsPostRunWithOnlyTheKeepList() = runBlocking {
        val c = coordinator()
        assertTrue(settings.enable("u1", afterRun = true))
        c.onPostRunFinal(postRun("pr-1").id)
        c.onPostRunFinal("pr-1") // the same record again (a retried leave): still one entry
        assertEquals(listOf("pr-1"), outbox.state().entries.map { it.resultId })
        c.runNow()
        c.onPostRunFinal(postRun("pr-1", completed = false).id) // a later save of that record after it was sent
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        c.runNow()
        val results = sent()
        assertEquals(1, results.size)
        val r = results.single()
        assertEquals(ResultExport.UPLOAD_FIELDS, r.keys)
        r["exercises"]!!.jsonArray.forEach { assertEquals(ResultExport.EXERCISE_UPLOAD_FIELDS, it.jsonObject.keys) }
        assertEquals("post_run", r["activity"]!!.jsonPrimitive.content)
        assertEquals("post-run-v1", r["programmeId"]!!.jsonPrimitive.content)
        assertEquals("full", r["sessionId"]!!.jsonPrimitive.content)
        assertEquals(listOf("pr-walk", "pr-bridge"), r["exercises"]!!.jsonArray.map { it.jsonObject["exerciseId"]!!.jsonPrimitive.content })
    }

    @Test fun trainingResultsCarryActivityTrainingWithTheFlagOn() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = true)
        c.onResultSaved(training("t-1").id)
        c.runNow()
        assertEquals("training", sent().single()["activity"]!!.jsonPrimitive.content)
    }

    @Test fun withTheFlagOffNothingChanges() = runBlocking {
        val c = coordinator(sendActivity = false)
        settings.enable("u1", afterRun = true)
        c.onPostRunFinal(postRun("pr-1").id)
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries) // never queued, as before ET-71
        c.onResultSaved(training("t-1").id)
        c.runNow()
        assertFalse(sent().single().containsKey("activity"))
        c.setUploads(false); c.setUploads(true); c.flush()
        assertFalse(c.status.value.askAfterRun)
        assertFalse(c.status.value.includesAfterRun)
        assertNull(settings.get().afterRunForUserId) // switched on under the old text
    }

    @Test fun notQueuedWithUploadsOffSignedOutOrForAnotherAccount() = runBlocking {
        val c = coordinator()
        c.onPostRunFinal(postRun("pr-off").id)
        settings.enable("u2", afterRun = true)
        c.onPostRunFinal(postRun("pr-other").id)
        user = null
        c.onPostRunFinal(postRun("pr-signed-out").id)
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        // Final while it could not be queued: remembered as decided, so the start-up sweep never queues them later.
        assertEquals(listOf("pr-off", "pr-other", "pr-signed-out"), outbox.state().queuedOnce)
    }

    @Test fun anOldSwitchAsksOnceAndQueuesNoAfterRunUntilAnswered() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false) // on under the old text
        c.refresh(); c.flush()
        assertTrue(c.status.value.askAfterRun)
        c.onPostRunFinal(postRun("pr-1").id)
        c.onResultSaved(training("t-1").id) // training still queues
        assertEquals(listOf("t-1"), outbox.state().entries.map { it.resultId })

        c.answerAfterRun(keep = true); c.flush()
        assertFalse(c.status.value.askAfterRun)
        assertEquals(UploadSettings("u1", afterRunForUserId = "u1", afterRunSinceEpochMs = now), settings.get())
        c.onPostRunFinal(postRun("pr-2").id)
        assertEquals(listOf("t-1", "pr-2"), outbox.state().entries.map { it.resultId })
        // Answered: a new store (the next app start) does not ask again.
        val reopened = UploadCoordinator(outbox, UploadSettingsStore(java.io.File(dir, "upload")), { user }, runner(true), NoJobs, scope, { now },
            sendActivity = true)
        reopened.refresh(); reopened.flush()
        assertFalse(reopened.status.value.askAfterRun)
    }

    @Test fun turnUploadsOffAnswersTheNoticeAndQueuesNothing() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = false)
        c.answerAfterRun(keep = false); c.flush()
        assertEquals(UploadSettings.OFF, settings.get())
        assertEquals(UploadStatus(includesAfterRun = true), c.status.value)
        c.onPostRunFinal(postRun("pr-1").id)
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        // Switching back on under the new text agrees to after-run sessions: no notice.
        c.setUploads(true); c.flush()
        assertEquals(UploadSettings("u1", afterRunForUserId = "u1", afterRunSinceEpochMs = now), settings.get())
        assertFalse(c.status.value.askAfterRun)
    }

    @Test fun theAgreementIsPerAccount() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = true)
        assertTrue(settings.get().afterRunEnabledFor("u1"))
        assertFalse(settings.get().afterRunEnabledFor("u2"))
        assertFalse(settings.get().afterRunAskFor("u2")) // uploads are not on for u2 at all
        assertFalse(settings.acceptAfterRun("u2"))
        user = "u2"
        c.onPostRunFinal(postRun("pr-1").id)
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
    }

    @Test fun clearAllAndSignOutRulesHoldForQueuedAfterRunSessions() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = true)
        c.onPostRunFinal(postRun("pr-1").id)
        assertTrue(outbox.clearAll())
        assertEquals(OutboxState(resetAtEpochMs = now), outbox.state())

        c.onPostRunFinal(postRun("pr-2").id)
        user = null
        c.signedOut("u1"); c.flush()
        assertEquals(listOf("pr-2"), outbox.state().entries.map { it.resultId }) // kept 30 days, unsent
        c.runNow()
        assertTrue(bodies.isEmpty())
        now += Outbox.SIGNED_OUT_KEEP_MS
        c.start()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries) // then wiped
        assertEquals(listOf("pr-2"), outbox.state().queuedOnce) // still never queued twice
    }

    @Test fun accountGonePurgesQueuedAfterRunSessionsButKeepsThemDecided() = runBlocking {
        val c = coordinator()
        settings.enable("u1", afterRun = true)
        c.onPostRunFinal(postRun("pr-1").id)
        c.accountGone("u1"); c.flush()
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        assertEquals(listOf("pr-1"), outbox.state().queuedOnce)
        settings.enable("u1", afterRun = true)
        c.onPostRunFinal("pr-1")
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries) // never queued again
    }

    @Test fun aQueuedAfterRunSessionIsHeldNotSentUnlabelledOnceTheFlagIsOffAgain() = runBlocking {
        settings.enable("u1", afterRun = true)
        coordinator().onPostRunFinal(postRun("pr-1").id)
        val off = coordinator(sendActivity = false)
        off.onResultSaved(training("t-1").id)
        off.runNow()
        assertEquals(listOf("t-1"), sent().map { it["resultId"]!!.jsonPrimitive.content })
        val held = outbox.state().entries.single()
        assertEquals("pr-1", held.resultId)
        assertTrue(held.held)
        assertEquals(UploadPrep.ACTIVITY_OFF, held.lastError)
    }

    @Test fun staleSessionsNeverLeftAreFinalisedOnceAtStart() = runBlocking {
        val agreedAt = now
        settings.enable("u1", afterRun = true)
        now += 60 * 60 * 1000L // sessions started an hour after agreeing
        val before = postRun("pr-before").copy(startedAtEpochMs = agreedAt - 1)
        val left = postRun("pr-left")
        val fresh = postRun("pr-fresh")
        val stale = postRun("pr-stale")
        now += UploadCoordinator.STALE_POST_RUN_MS
        val c = coordinator()
        c.onPostRunFinal(left.id) // left normally: already queued
        val freshNow = fresh.copy(finishedAtEpochMs = now - 1_000) // saved an hour ago: still open
        c.finaliseStalePostRuns(listOf(before, left, freshNow, stale))
        assertEquals(listOf("pr-left", "pr-stale"), outbox.state().entries.map { it.resultId })
        c.finaliseStalePostRuns(listOf(before, left, freshNow, stale)) // the next start: nothing more
        assertEquals(2, outbox.state().entries.size)

        coordinator(sendActivity = false).finaliseStalePostRuns(listOf(freshNow.copy(finishedAtEpochMs = 0)))
        assertEquals(2, outbox.state().entries.size) // flag off: nothing
        user = "u2"
        c.finaliseStalePostRuns(listOf(freshNow.copy(id = "pr-other", finishedAtEpochMs = agreedAt)))
        assertEquals(2, outbox.state().entries.size) // another account: nothing
    }

    @Test fun aSettingsFileFromBeforeAfterRunUploadsOwesTheNotice() = runBlocking {
        val f = java.io.File(dir, "old/${UploadSettingsStore.FILE}").apply { parentFile.mkdirs(); writeText("""{"enabledForUserId":"u1"}""") }
        val old = UploadSettingsStore(f.parentFile, nowMs = { now }).get()
        assertEquals("u1", old.enabledForUserId)
        assertNull(old.afterRunForUserId)
        assertNull(old.afterRunSinceEpochMs)
        assertTrue(old.afterRunAskFor("u1"))
        assertFalse(old.afterRunEnabledFor("u1"))
    }

    private val hour = 60 * 60 * 1000L

    /** Agreed by u1 at [now], then an hour on, so sessions below start after the agreement. */
    private suspend fun agreedAnHourAgo() {
        settings.enable("u1", afterRun = true)
        now += hour
    }

    private fun later() { now += UploadCoordinator.STALE_POST_RUN_MS + hour }

    @Test fun aSessionAbandonedBeforeSignOutIsNotSweptAfterSigningInAgain() = runBlocking {
        agreedAnHourAgo()
        val c = coordinator()
        val s = postRun("pr-1")
        c.onPostRunStarted(s.id) // eligible at its first save: not decided
        assertEquals(emptyList<String>(), outbox.state().queuedOnce)
        user = null
        c.signedOut("u1"); c.flush()
        later()
        user = "u1"
        c.signedIn("u1"); c.flush()
        c.finaliseStalePostRuns(listOf(s))
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
    }

    @Test fun aSessionDoneSignedOutIsNeverSweptForTheAccountThatSignsIn() = runBlocking {
        agreedAnHourAgo()
        val c = coordinator()
        user = null
        c.signedOut("u1"); c.flush()
        now += hour
        val s = postRun("pr-signed-out")
        c.onPostRunStarted(s.id) // not eligible at its first save: decided
        assertEquals(listOf("pr-signed-out"), outbox.state().queuedOnce)
        later()
        user = "u1"
        c.signedIn("u1"); c.flush()
        c.finaliseStalePostRuns(listOf(s))
        c.onPostRunFinal(s.id) // even left later under u1
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
    }

    @Test fun aSessionDoneAsAnotherAccountIsNeverSweptForTheFirst() = runBlocking {
        agreedAnHourAgo()
        val c = coordinator()
        user = "u2" // u2 signed in on this phone; uploads are u1's
        c.signedIn("u2"); c.flush()
        now += hour
        val s = postRun("pr-u2")
        c.onPostRunStarted(s.id)
        assertEquals(listOf("pr-u2"), outbox.state().queuedOnce)
        user = null
        c.signedOut("u2"); c.flush()
        later()
        user = "u1"
        c.signedIn("u1"); c.flush()
        c.finaliseStalePostRuns(listOf(s))
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
    }

    @Test fun afterClearAllNothingOlderIsSwept() = runBlocking {
        agreedAnHourAgo()
        val c = coordinator()
        val s = postRun("pr-old")
        now += hour
        assertTrue(outbox.clearAll())
        c.clearedAll(); c.flush()
        later()
        c.finaliseStalePostRuns(listOf(s))
        assertEquals(emptyList<OutboxEntry>(), outbox.state().entries)
        // A session started after the clear is still swept.
        val newer = postRun("pr-new").copy(startedAtEpochMs = now - UploadCoordinator.STALE_POST_RUN_MS, finishedAtEpochMs = now - UploadCoordinator.STALE_POST_RUN_MS)
        c.finaliseStalePostRuns(listOf(s, newer))
        assertEquals(listOf("pr-new"), outbox.state().entries.map { it.resultId })
    }

    @Test fun aSetAsideOutboxSweepsNothingFromBeforeIt() = runBlocking {
        agreedAnHourAgo()
        val s = postRun("pr-1")
        now += hour
        java.io.File(dir, "outbox/${OutboxStore.FILE}").apply { parentFile.mkdirs(); writeText("not json") }
        val fresh = OutboxStore(java.io.File(dir, "outbox"), nowMs = { now })
        assertEquals(now, fresh.state().resetAtEpochMs)
        later()
        val c = UploadCoordinator(fresh, settings, { user }, runner(true), NoJobs, scope, { now }, sendActivity = true)
        c.finaliseStalePostRuns(listOf(s))
        assertEquals(emptyList<OutboxEntry>(), fresh.state().entries)
        // The mark was saved, so a later process still knows.
        assertEquals(fresh.state().resetAtEpochMs, OutboxStore(java.io.File(dir, "outbox"), nowMs = { now }).state().resetAtEpochMs)
    }

    @Test fun aFirstSaveWhileEligibleLeavesTheSessionFree() = runBlocking {
        agreedAnHourAgo()
        val c = coordinator()
        c.onPostRunStarted(postRun("pr-1").id)
        assertEquals(emptyList<String>(), outbox.state().queuedOnce)
        c.onPostRunFinal("pr-1")
        assertEquals(listOf("pr-1"), outbox.state().entries.map { it.resultId })
    }
}
