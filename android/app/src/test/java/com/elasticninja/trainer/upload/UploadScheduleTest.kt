package com.elasticninja.trainer.upload

import org.junit.Assert.*
import org.junit.Test

/** The pure rules for when the upload job runs (D34). */
class UploadScheduleTest {
    private val now = 1_767_000_000_000L
    private val on = UploadSettings("u1")

    private fun state(vararg entries: OutboxEntry) = OutboxState(entries.toList())
    private fun entry(id: String, at: Long, user: String = "u1", held: Boolean = false) = OutboxEntry(id, user, now - 1, nextAttemptAtEpochMs = at, held = held)

    @Test fun nextRunIsTheEarliestWaitingEntryOfTheSignedInAccount() {
        val s = state(entry("a", now + 5_000), entry("b", now + 2_000), entry("c", now - 1, user = "u2"), entry("d", now - 1, held = true))
        assertEquals(now + 2_000, UploadSchedule.nextRunAt(s, "u1", on, backendOn = true, nowMs = now))
        assertEquals(now, UploadSchedule.nextRunAt(state(entry("a", now - 9_000)), "u1", on, true, now)) // overdue: now
        // A wait longer than any rule (the clock went back) is due now.
        assertEquals(now, UploadSchedule.nextRunAt(state(entry("a", now + Outbox.MAX_RETRY_AFTER_MS + 1)), "u1", on, true, now))
    }

    @Test fun nothingIsDueWhenOffSignedOutHeldOrWithoutABackend() {
        val s = state(entry("a", now))
        assertNull(UploadSchedule.nextRunAt(s, "u1", UploadSettings.OFF, true, now))
        assertNull(UploadSchedule.nextRunAt(s, null, on, true, now))
        assertNull(UploadSchedule.nextRunAt(s, "u2", on, true, now)) // switch given by another account
        assertNull(UploadSchedule.nextRunAt(s, "u1", on, backendOn = false, nowMs = now))
        assertNull(UploadSchedule.nextRunAt(state(entry("a", now, held = true)), "u1", on, true, now))
    }

    @Test fun offSignOutAndAccountRemovalCancel() {
        for (e in listOf(UploadEvent.SwitchedOff, UploadEvent.SignedOut, UploadEvent.AccountRemoved)) {
            assertEquals(ScheduleAction.Cancel, UploadSchedule.forEvent(e, due = now, floor = null, scheduled = Scheduled.At(now), running = true))
        }
    }

    @Test fun triggersScheduleWhenSomethingIsDue() {
        for (e in listOf(UploadEvent.AppStart, UploadEvent.ResultQueued, UploadEvent.SignedIn, UploadEvent.SwitchedOn)) {
            assertEquals(ScheduleAction.None, UploadSchedule.forEvent(e, due = null, floor = null, scheduled = Scheduled.Nothing, running = false))
            assertEquals(ScheduleAction.Run(now, ScheduleMode.Replace), UploadSchedule.forEvent(e, now, null, Scheduled.Nothing, false))
        }
        // A new process does not know what WorkManager holds: keep a job already scheduled (its wait came from the server).
        assertEquals(ScheduleAction.Run(now, ScheduleMode.Keep), UploadSchedule.forEvent(UploadEvent.AppStart, now, null, Scheduled.Unknown, false))
        // A running job looks again when it ends.
        assertEquals(ScheduleAction.None, UploadSchedule.forEvent(UploadEvent.ResultQueued, now, null, Scheduled.Nothing, running = true))
    }

    @Test fun neverSoonerThanTheFloorAndKeepsAnEarlierJob() {
        val floor = now + 60_000
        assertEquals(ScheduleAction.Run(floor, ScheduleMode.Replace), UploadSchedule.forEvent(UploadEvent.ResultQueued, now, floor, Scheduled.Nothing, false))
        assertEquals(ScheduleAction.None, UploadSchedule.forEvent(UploadEvent.ResultQueued, now, floor, Scheduled.At(floor), false))
        assertEquals(ScheduleAction.None, UploadSchedule.forEvent(UploadEvent.ResultQueued, now + 90_000, null, Scheduled.At(now + 10_000), false))
        assertEquals(ScheduleAction.Run(now, ScheduleMode.Replace), UploadSchedule.forEvent(UploadEvent.ResultQueued, now, null, Scheduled.At(now + 10_000), false))
    }

    @Test fun afterRunUsesTheHintAsAFloor() {
        val hint = now + 600_000
        assertEquals(UploadSchedule.AfterRun(hint, hint), UploadSchedule.afterRun(UploadStop.Waiting, hint, due = now, nowMs = now))
        assertEquals(UploadSchedule.AfterRun(now + 5_000, null), UploadSchedule.afterRun(UploadStop.Drained, now + 5_000, now + 5_000, now))
        // Queued during the run, after the runner's last look: still scheduled.
        assertEquals(UploadSchedule.AfterRun(now, null), UploadSchedule.afterRun(UploadStop.Drained, null, now, now))
        assertEquals(UploadSchedule.AfterRun(null, null), UploadSchedule.afterRun(UploadStop.SignedOut, null, null, now))
        val noToken = now + UploadSchedule.NO_TOKEN_WAIT_MS
        assertEquals(UploadSchedule.AfterRun(noToken, noToken), UploadSchedule.afterRun(UploadStop.NoToken, null, now, now))
        val clientWait = now + UploadRunner.CLIENT_ERROR_WAIT_MS
        assertEquals(clientWait, UploadSchedule.afterRun(UploadStop.ClientError, clientWait, now, now).atEpochMs)
        assertEquals(now + Outbox.BASE_BACKOFF_MS, UploadSchedule.afterRun(UploadStop.SaveFailed, null, now, now).atEpochMs)
    }

    @Test fun delayIsNeverNegative() {
        assertEquals(0L, UploadSchedule.delayMs(now - 5, now))
        assertEquals(7_000L, UploadSchedule.delayMs(now + 7_000, now))
    }
}
