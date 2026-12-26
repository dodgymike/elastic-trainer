package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.StepKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusPlanTest {
    @Test fun holdsOnlyForARunningRepCountedWorkStep() {
        assertTrue(FocusPlan.shouldHold(true, false, StepKind.WORK, 5))
        assertFalse("paused", FocusPlan.shouldHold(false, false, StepKind.WORK, 5))
        assertFalse("finished", FocusPlan.shouldHold(true, true, StepKind.WORK, 5))
        assertFalse("timed hold", FocusPlan.shouldHold(true, false, StepKind.WORK, 0))
        for (k in listOf(StepKind.GET_READY, StepKind.REST, StepKind.SWITCH, StepKind.EASY, null)) {
            assertFalse("$k", FocusPlan.shouldHold(true, false, k, 5))
        }
    }

    @Test fun followsARealRepRunThroughWorkRestPauseAndTheEnd() {
        val ex = com.elasticninja.trainer.model.Exercise(
            id = "x", name = "X", howTo = "", kind = com.elasticninja.trainer.model.ExerciseKind.REPS, defaultRepSeconds = 1.0,
        )
        val core = TimerCore.of(com.elasticninja.trainer.engine.TimerPlan.Reps(sets = 2, reps = 2, perSide = false), ex, groupId = "g")
        val holds = mutableListOf<Boolean>()
        core.start(0)
        var t = 0L
        while (!core.isFinished && t < 300_000) {
            t += 100; core.tick(t)
            val h = FocusPlan.shouldHold(core, t)
            if (holds.lastOrNull() != h) holds += h
        }
        assertEquals(listOf(false, true, false, true, false), holds)
        core.reset(); core.start(0); core.tick(6_000)
        assertTrue(FocusPlan.shouldHold(core, 6_000))
        core.stop(6_000)
        assertFalse(FocusPlan.shouldHold(core, 6_000))
    }
}
