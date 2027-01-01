package com.elasticninja.trainer.upload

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

/** ET-79: the days-done notice state, its two answers, and the switch keeping agreements when already on. */
class DaysDoneNoticeTest {
    private val dir = Files.createTempDirectory("daysdone-notice").toFile()
    private var now = 1_767_000_000_000L
    private val outbox = OutboxStore(java.io.File(dir, "outbox"), nowMs = { now })
    private val settings = UploadSettingsStore(java.io.File(dir, "upload"), nowMs = { now })
    private var user: String? = "u1"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private object NoJobs : UploadScheduler {
        override fun schedule(delayMs: Long, mode: ScheduleMode) = Unit
        override fun cancel() = Unit
    }

    private val runner = UploadRunner(
        nowMs = { now },
        random = Random(1),
        results = UploadResultSource { emptyList() },
        preparer = UploadPreparer { rs, at -> UploadPrep.prepare(rs, UploadIdMap(), ProgrammeOrigin(emptyMap(), emptySet()), at) },
        sender = UploadSender { _, _ -> UploadHttpReply(200, """{"accepted":[],"duplicate":[],"rejected":[]}""") },
        tokens = object : UploadTokens {
            override suspend fun accessToken() = user?.let { AccountToken(it, "t-$it") }
            override suspend fun refreshAfter401() = RefreshOutcome.Unavailable
        },
        saver = StoreOutboxSaver(outbox),
    )

    private fun coordinator(sendDaysDone: Boolean) =
        UploadCoordinator(outbox, settings, { user }, runner, NoJobs, scope, { now }, sendActivity = true, sendDaysDone = sendDaysDone)

    @After fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test fun nothingShowsWhileTheFlagIsOff() = runBlocking {
        settings.enable("u1")
        val c = coordinator(sendDaysDone = false)
        c.refresh(); c.flush()
        assertTrue(c.status.value.enabled)
        assertFalse(c.status.value.askDaysDone)
        assertFalse(c.status.value.includesDaysDone)
    }

    @Test fun theRealDefaultAsksSinceET80() = runBlocking {
        settings.enable("u1")
        val c = UploadCoordinator(outbox, settings, { user }, runner, NoJobs, scope, { now }, sendActivity = true)
        c.refresh(); c.flush()
        assertTrue(UploadFeatures.SEND_DAYS_DONE)
        assertTrue(c.status.value.askDaysDone)
        assertTrue(c.status.value.includesDaysDone)
    }

    @Test fun asksOnlyWhenOnForTheSignedInAccountAndNotAgreed() = runBlocking {
        val c = coordinator(sendDaysDone = true)
        c.refresh(); c.flush()
        assertFalse(c.status.value.askDaysDone) // uploads off
        assertTrue(c.status.value.includesDaysDone)

        settings.enable("u1")
        c.refresh(); c.flush()
        assertTrue(c.status.value.askDaysDone)

        user = null
        c.refresh(); c.flush()
        assertFalse(c.status.value.askDaysDone) // signed out

        user = "u2"
        c.refresh(); c.flush()
        assertFalse(c.status.value.askDaysDone) // on for another account

        user = "u1"
        settings.acceptDaysDone("u1")
        c.refresh(); c.flush()
        assertFalse(c.status.value.askDaysDone) // already agreed
    }

    @Test fun keepRecordsTheAgreementAndLeavesUploadsOn() = runBlocking {
        val c = coordinator(sendDaysDone = true)
        settings.enable("u1")
        c.answerDaysDone(keep = true); c.flush()
        assertEquals("u1", settings.get().daysDoneForUserId)
        assertEquals(now, settings.get().daysDoneAgreedAtEpochMs)
        assertFalse(c.status.value.askDaysDone)
        assertTrue(c.status.value.enabled)
        assertTrue(settings.get().uploadEnabledFor("u1"))
    }

    @Test fun keepWhileTheFlagIsOffRecordsNothing() = runBlocking {
        val c = coordinator(sendDaysDone = false)
        settings.enable("u1")
        c.answerDaysDone(keep = true); c.flush()
        assertNull(settings.get().daysDoneForUserId)
        assertTrue(c.status.value.enabled)
    }

    @Test fun turnOffAnswerSwitchesUploadsOffWithNoAgreement() = runBlocking {
        val c = coordinator(sendDaysDone = true)
        settings.enable("u1")
        c.refresh(); c.flush()
        c.answerDaysDone(keep = false); c.flush()
        assertEquals(UploadSettings.OFF, settings.get())
        assertFalse(c.status.value.enabled)
        assertFalse(c.status.value.askDaysDone)
        assertNull(settings.get().daysDoneForUserId)
    }

    @Test fun switchingOnWhileAlreadyOnKeepsBothAgreements() = runBlocking {
        val c = coordinator(sendDaysDone = true)
        settings.enable("u1", afterRun = true)
        settings.acceptDaysDone("u1")
        val before = settings.get()
        now += 5_000
        c.setUploads(true); c.flush()
        assertEquals(before, settings.get())
        assertEquals("u1", settings.get().daysDoneForUserId)
        assertEquals(before.daysDoneAgreedAtEpochMs, settings.get().daysDoneAgreedAtEpochMs)
        assertEquals("u1", settings.get().afterRunForUserId)
        assertEquals(before.afterRunSinceEpochMs, settings.get().afterRunSinceEpochMs)
        assertTrue(settings.enable("u1", afterRun = true)) // the store call too: no change, still true
        assertEquals(before, settings.get())
    }

    @Test fun anOffToOnChangeOrAnotherAccountDropsTheDaysDoneAgreement() = runBlocking {
        settings.enable("u1"); settings.acceptDaysDone("u1")
        settings.disable(); settings.enable("u1")
        assertNull(settings.get().daysDoneForUserId)
        assertNull(settings.get().daysDoneAgreedAtEpochMs)

        settings.acceptDaysDone("u1")
        settings.enable("u2")
        assertEquals("u2", settings.get().enabledForUserId)
        assertNull(settings.get().daysDoneForUserId)
        assertNull(settings.get().daysDoneAgreedAtEpochMs)
    }
}
