package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.TimingOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The live rep-pace stepper (ET-42): EngineCore changes the counting item's pace; other cores ignore it. */
class TimerPaceTest {
    private val squat = Exercise(id = "sq", name = "Squat", howTo = "", defaultRepSeconds = 2.0)
    private fun reps(sets: Int = 2, reps: Int = 3, override: TimingOverride? = null) =
        EngineCore(StepCompiler.compile(squat, TimerPlan.Reps(sets, reps, false), override, "g"), EngineCore.REP_READY_MS)

    @Test fun stepPaceSnapsToHalfSecondsWithinOneToTen() {
        assertEquals(3.0, TimerCore.stepPace(2.6, 1), 0.0)
        assertEquals(2.0, TimerCore.stepPace(2.4, -1), 0.0)
        assertEquals(1.0, TimerCore.stepPace(1.0, -1), 0.0)
        assertEquals(10.0, TimerCore.stepPace(9.5, 4), 0.0)
        assertEquals(3.5, TimerCore.stepPace(Double.NaN, 1), 0.0)
    }

    @Test fun paceStepsFromAnIntentIgnoreZeroAndMissingAndClamp() {
        assertNull(TimerCore.paceSteps(null))
        assertNull(TimerCore.paceSteps(0))
        assertEquals(18, TimerCore.paceSteps(Int.MAX_VALUE))
        assertEquals(-1, TimerCore.paceSteps(-1))
    }

    @Test fun repRunShowsThePaceBeforeAndDuringAndNotAfter() {
        val core = reps(override = TimingOverride(repSeconds = 2.5))
        assertTrue(core.snapshot(0).paceAdjustable)
        assertEquals(2.5, core.snapshot(0).repSeconds, 0.0)
        core.start(0)
        core.tick(6_000)
        assertTrue(core.snapshot(6_000).paceAdjustable)
        core.skip(6_100); core.skip(6_200); core.skip(6_300)
        assertTrue(core.isFinished)
        assertFalse(core.snapshot(6_300).paceAdjustable)
    }

    @Test fun adjustingThePaceSlowsTheCountAndGivesAnEdit() {
        val core = reps(sets = 1, reps = 3)
        core.start(0)
        core.tick(5_000) // Get ready over, work starts at 2 s a rep
        val change = core.adjustPace(2, 5_000)
        assertEquals(PaceEdit("sq", 3.0), change.edit)
        assertEquals(3.0, core.snapshot(5_000).repSeconds, 0.0)
        core.tick(7_500)
        assertEquals(0, core.snapshot(7_500).rep) // at 2 s it would have counted one
        core.tick(8_100)
        assertEquals(1, core.snapshot(8_100).rep)
    }

    @Test fun designerStepsHaveNoPaceToChange() {
        val plan = DosePlanner.plan("x", "4 × 30 sec") as TimerPlan.Steps
        val clock = StepClock(plan)
        clock.start(0)
        assertNull(clock.adjustPace(1, 100).edit)
        assertFalse(clock.snapshot(100).paceAdjustable)
        val compiled = EngineCore(StepCompiler.compile(squat.copy(kind = ExerciseKind.HOLD), plan, "g"))
        compiled.start(0)
        assertNull(compiled.adjustPace(1, 100).edit)
        assertFalse(compiled.snapshot(100).paceAdjustable)
    }
}
