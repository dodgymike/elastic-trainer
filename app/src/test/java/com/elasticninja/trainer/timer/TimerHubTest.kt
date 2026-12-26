package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerHubTest {

    private val core = StepClock(TimerPlan.Steps(listOf(Step("Go", 10, true))))

    @After fun clear() {
        TimerHub.pending = null
        TimerHub.publish(null)
        TimerHub.pendingResults.value.forEach { TimerHub.acknowledge(it.runId) }
        TimerHub.pendingRestOverrides.value.forEach { (id, s) -> TimerHub.acknowledgeRest(id, s) }
        TimerHub.pendingPaceOverrides.value.forEach { (id, s) -> TimerHub.acknowledgePace(id, s) }
    }

    @Test fun dropsCommandsWhenNoTimerIsOpenOrPending() {
        assertFalse(TimerHub.acceptsCommands())
    }

    @Test fun keepsAToggleSentBetweenStartAndTheFirstStartCommand() {
        TimerHub.pending = TimerHub.PendingStart("Demo", core, "A") // what TimerService.start() sets before the service runs
        assertTrue(TimerHub.acceptsCommands())
    }

    @Test fun aRunCarriesTheProgrammeItStartedIn() {
        val ex = Exercise(id = "x", name = "X", howTo = "")
        val e = EngineCore(StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("Go", 1, true))), "g"))
        e.start(0); e.tick(1_000)
        assertEquals("A", TimerHub.reportIfFinished(e, 0, 1, "A")!!.programmeId)
        assertEquals("A", TimerHub.pendingResults.value.last().programmeId)
    }

    @Test fun acceptsCommandsWhileATimerIsOpen() {
        TimerHub.publish(TimerState("Demo", core.snapshot(0)))
        assertTrue(TimerHub.acceptsCommands())
    }

    @Test fun aRunFinishedBeforeAnyoneCollectsIsStillPendingOncePerRun() {
        val ex = Exercise(id = "x", name = "X", howTo = "")
        val engine = EngineCore(StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("Go", 3, true))), "card-1"))
        engine.start(0)
        assertNull(TimerHub.reportIfFinished(engine, 100, 200))
        engine.tick(3_000)
        // The service reports after every batch of cues; only the first after the end queues.
        repeat(3) { TimerHub.reportIfFinished(engine, 100, 3_100) }
        engine.start(10_000)
        engine.tick(13_000)
        repeat(2) { TimerHub.reportIfFinished(engine, 10_000, 13_100) }
        core.start(0); core.tick(10_000)
        assertNull("a StepClock core has no result", TimerHub.reportIfFinished(core, 0, 1))
        // No collector existed while these finished; a late reader still sees both.
        val pending = TimerHub.pendingResults.value
        assertEquals(listOf("card-1", "card-1"), pending.map { it.groupId })
        assertEquals(listOf(3_100L, 13_100L), pending.map { it.finishedAtEpochMs })
        assertEquals(2, pending.map { it.runId }.toSet().size)
        assertEquals(3, pending.first().result.activeSeconds)
    }

    @Test fun acknowledgeRemovesOnlyThatRun() {
        val ex = Exercise(id = "x", name = "X", howTo = "")
        fun finishOne(): CompletedRun {
            val e = EngineCore(StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("Go", 1, true))), "g"))
            e.start(0); e.tick(1_000)
            return TimerHub.reportIfFinished(e, 0, 1)!!
        }
        val a = finishOne()
        val b = finishOne()
        TimerHub.acknowledge(a.runId)
        assertEquals(listOf(b), TimerHub.pendingResults.value)
        TimerHub.acknowledge(b.runId)
        assertTrue(TimerHub.pendingResults.value.isEmpty())
    }

    @Test fun pendingResultsKeepOnlyTheLast50Runs() {
        val ex = Exercise(id = "x", name = "X", howTo = "")
        val ids = (1..TimerHub.MAX_PENDING_RESULTS + 5).map {
            val e = EngineCore(StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("Go", 1, true))), "g"))
            e.start(0); e.tick(1_000)
            TimerHub.reportIfFinished(e, 0, it.toLong())!!.runId
        }
        assertEquals(ids.takeLast(TimerHub.MAX_PENDING_RESULTS), TimerHub.pendingResults.value.map { it.runId })
    }

    @Test fun onlyPersistableRestEditsArePendingAndTheLatestWins() {
        TimerHub.restEdited(RestEdit("a", 30, persist = false))
        TimerHub.restEdited(null)
        TimerHub.restEdited(RestEdit("b", 25, persist = true, programmeId = "P"))
        TimerHub.restEdited(RestEdit("b", 35, persist = true, programmeId = "P"))
        val b = OverrideTarget("P", "b")
        assertEquals(mapOf(b to 35), TimerHub.pendingRestOverrides.value)
        TimerHub.acknowledgeRest(b, 25) // a stale save does not drop the newer choice
        assertEquals(mapOf(b to 35), TimerHub.pendingRestOverrides.value)
        TimerHub.acknowledgeRest(OverrideTarget("Q", "b"), 35) // another programme's choice is a different entry
        assertEquals(mapOf(b to 35), TimerHub.pendingRestOverrides.value)
        TimerHub.acknowledgeRest(b, 35)
        assertTrue(TimerHub.pendingRestOverrides.value.isEmpty())
    }

    @Test fun paceEditsAreKeyedByTheRunsProgramme() {
        TimerHub.paceEdited(null)
        TimerHub.paceEdited(PaceEdit("b", 2.5, programmeId = "P"))
        TimerHub.paceEdited(PaceEdit("b", 3.0, programmeId = "Q"))
        assertEquals(mapOf(OverrideTarget("P", "b") to 2.5, OverrideTarget("Q", "b") to 3.0), TimerHub.pendingPaceOverrides.value)
    }
}
