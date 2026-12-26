package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
    }

    @Test fun dropsCommandsWhenNoTimerIsOpenOrPending() {
        assertFalse(TimerHub.acceptsCommands())
    }

    @Test fun keepsAToggleSentBetweenStartAndTheFirstStartCommand() {
        TimerHub.pending = "Demo" to core // what TimerService.start() sets before the service runs
        assertTrue(TimerHub.acceptsCommands())
    }

    @Test fun acceptsCommandsWhileATimerIsOpen() {
        TimerHub.publish(TimerState("Demo", core.snapshot(0)))
        assertTrue(TimerHub.acceptsCommands())
    }

    @Test fun completedFiresOncePerRun() = runTest {
        val ex = Exercise(id = "x", name = "X", howTo = "")
        val engine = EngineCore(StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("Go", 3, true))), "card-1"))
        val seen = mutableListOf<CompletedRun>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { TimerHub.completed.toList(seen) }
        engine.start(0)
        assertNull(TimerHub.reportIfFinished(engine, 100, 200))
        engine.tick(3_000)
        // The service reports after every batch of cues; only the first after the end sends.
        repeat(3) { TimerHub.reportIfFinished(engine, 100, 3_100) }
        engine.start(10_000)
        engine.tick(13_000)
        TimerHub.reportIfFinished(engine, 10_000, 13_100)
        TimerHub.reportIfFinished(engine, 10_000, 13_200)
        // A StepClock core has no result to report.
        core.start(0); core.tick(10_000)
        assertNull(TimerHub.reportIfFinished(core, 0, 1))
        runCurrent()
        job.cancel()
        assertEquals(listOf("card-1", "card-1"), seen.map { it.groupId })
        assertEquals(listOf(3_100L, 13_100L), seen.map { it.finishedAtEpochMs })
        assertEquals(3, seen.first().result.activeSeconds)
    }

    @Test fun onlyPersistableRestEditsAreSent() = runTest {
        val seen = mutableListOf<RestEdit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { TimerHub.restOverrides.toList(seen) }
        TimerHub.restEdited(RestEdit("a", 30, persist = false))
        TimerHub.restEdited(null)
        TimerHub.restEdited(RestEdit("b", 25, persist = true))
        runCurrent()
        job.cancel()
        assertEquals(listOf(RestEdit("b", 25, persist = true)), seen)
    }
}
