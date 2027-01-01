package com.elasticninja.trainer.timer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import org.junit.After
import org.junit.Test

class RecordGateTest {
    @Test fun aRecordedRunReportsAndFilesItsEditsUnderItsProgramme() {
        assertTrue(RecordGate.reportsRuns(true))
        assertEquals("p1", RecordGate.rest(true, RestEdit("ex", 45, persist = true), "p1")?.programmeId)
        assertEquals(PaceEdit("ex", 2.5, "p1"), RecordGate.pace(true, PaceEdit("ex", 2.5), "p1"))
        assertNull(RecordGate.rest(true, null, "p1"))
    }

    @Test fun aPreviewRunKeepsNothing() {
        assertFalse(RecordGate.reportsRuns(false))
        assertNull(RecordGate.rest(false, RestEdit("ex", 45, persist = true), "p1"))
        assertNull(RecordGate.pace(false, PaceEdit("ex", 2.5), "p1"))
    }

    @After fun clear() = TimerHub.pendingResults.value.forEach { TimerHub.acknowledge(it.runId) }

    @Test fun aFinishedTimedPreviewRunIsNotQueued() {
        val core = TimerCore.of(TimerPlan.Steps(listOf(Step("Go", 2, true))), groupId = "postrun.item0", exerciseId = "x")
        core.start(0); core.tick(2_000)
        assertTrue(core.isFinished)
        // As TimerService.play: a run with record = false never reaches the pending results.
        if (RecordGate.reportsRuns(false)) TimerHub.reportIfFinished(core, 0, 2_000)
        assertTrue(TimerHub.pendingResults.value.isEmpty())
        if (RecordGate.reportsRuns(true)) TimerHub.reportIfFinished(core, 0, 2_000)
        assertEquals(listOf("postrun.item0"), TimerHub.pendingResults.value.map { it.groupId })
    }
}
