package com.elasticninja.trainer.timer

import com.elasticninja.trainer.R
import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationTextTest {
    /** Stands in for Context.getString: the resource name and its arguments, so the test sees exactly what is used. */
    private val names = mapOf(
        R.string.timer_kind_get_ready to "GET_READY", R.string.timer_kind_work to "WORK", R.string.timer_kind_switch to "SWITCH",
        R.string.timer_kind_rest to "REST", R.string.timer_kind_easy to "EASY", R.string.timer_n_of_m to "n_of_m",
        R.string.timer_rep_n_of_m to "rep", R.string.timer_step_left to "left", R.string.timer_stopped_suffix to "stopped",
        R.string.timer_done to "done", R.string.timer_counted to "counted", R.string.timer_times_up to "up",
    )
    private val str: (Int, Array<out Any>) -> String = { id, args ->
        val name = names.getValue(id)
        if (args.isEmpty()) name else "$name(${args.joinToString(",")})"
    }

    private fun snap(kind: StepKind, label: String, set: Int = 0, sets: Int = 0, rep: Int = 0, of: Int = 0, running: Boolean = true) =
        TimerSnapshot(
            stepIndex = 0, stepLabel = label, isWork = kind.isWork, stepSecondsLeft = 17, totalSecondsLeft = 60,
            countedSeconds = 0, running = running, finished = false, elapsedMs = 0, totalMs = 60_000,
            stepKind = kind, setNumber = set, totalSets = sets, rep = rep, targetReps = of,
        )

    @Test fun publicLineComesFromTheStepKindAndCountsOnly() {
        val label = "Secret exercise label"
        assertEquals("left(n_of_m(WORK,2,4),0:17)", NotificationText.publicLine(snap(StepKind.WORK, label, 2, 4), str))
        assertEquals("left(REST,0:17)", NotificationText.publicLine(snap(StepKind.REST, label, 0, 4), str))
        assertEquals("left(SWITCH,0:17)", NotificationText.publicLine(snap(StepKind.SWITCH, label), str))
        assertEquals("left(EASY,0:17)", NotificationText.publicLine(snap(StepKind.EASY, label), str))
        assertEquals("left(GET_READY,0:17)", NotificationText.publicLine(snap(StepKind.GET_READY, label), str))
        assertEquals("rep(n_of_m(WORK,1,3),4,10)", NotificationText.publicLine(snap(StepKind.WORK, label, 1, 3, 4, 10), str))
        assertEquals("stopped(left(WORK,0:17))", NotificationText.publicLine(snap(StepKind.WORK, label, 1, 1, running = false), str))
    }

    @Test fun publicLineNeverContainsTheLabelOrExerciseNameOverAWholeRun() {
        val ex = Exercise(id = "x", name = "Private name", howTo = "")
        val core = EngineCore(StepCompiler.compile(ex, DosePlanner.plan("x", "2 × 30 sec each") as TimerPlan.Steps), readyMs = 0)
        core.start(0)
        var t = 0L
        while (!core.isFinished) {
            val s = core.snapshot(t)
            // Resource ids rendered as numbers, so only a leaked label could put words in the line.
            val line = NotificationText.publicLine(s) { id, args -> "#$id(${args.joinToString(",")})" }
            val label = s.stepLabel.orEmpty()
            assertTrue("label must be present to make the check meaningful", label.isNotBlank())
            assertFalse(line, line.contains("side", ignoreCase = true) || line.contains("private", ignoreCase = true) ||
                line.contains(label, ignoreCase = true))
            t += 1_000
            core.tick(t)
        }
        assertEquals("done", NotificationText.publicLine(core.snapshot(t), str))
        assertTrue(core.isFinished)
    }

    @Test fun privateLineMayShowTheLabel() {
        assertEquals("left(Set 1 of 3,0:17)", NotificationText.privateLine(snap(StepKind.WORK, "Set 1 of 3"), str))
        assertEquals("rep(Set 1 of 3,4,10)", NotificationText.privateLine(snap(StepKind.WORK, "Set 1 of 3", rep = 4, of = 10), str))
    }
}
