package com.elasticninja.trainer.model.v2

import com.elasticninja.trainer.engine.TimerPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixture text only; nothing here comes from the designer programme. */
class ProgrammeV2Test {
    private val full = Exercise(
        key = "fx", kind = "Kind", name = "Home name", howTo = "Home how",
        gymName = "Gym name", gymHowTo = "Gym how", cue = "Home cue", gymCue = "Gym cue",
    )

    @Test fun homeModeUsesHomeFields() {
        assertEquals(ExerciseText("Home name", "Home how", "Home cue"), full.how(Mode.HOME))
    }

    @Test fun gymModeUsesGymFieldsWhenPresent() {
        assertEquals(ExerciseText("Gym name", "Gym how", "Gym cue"), full.how(Mode.GYM))
    }

    @Test fun gymFallsBackFieldByField() {
        assertEquals(ExerciseText("Home name", "Gym how", "Gym cue"), full.copy(gymName = null).how(Mode.GYM))
        assertEquals(ExerciseText("Gym name", "Home how", "Gym cue"), full.copy(gymHowTo = null).how(Mode.GYM))
        assertEquals(ExerciseText("Gym name", "Gym how", "Home cue"), full.copy(gymCue = null).how(Mode.GYM))
        // Blank counts as missing, like the page's `||`.
        assertEquals(ExerciseText("Home name", "Home how", "Home cue"),
            full.copy(gymName = "", gymHowTo = " ", gymCue = "").how(Mode.GYM))
        assertEquals(ExerciseText("Home name", "Home how", null),
            full.copy(gymName = null, gymHowTo = null, cue = null, gymCue = null).how(Mode.GYM))
    }

    @Test fun timedDosesGiveSteps() {
        listOf("2 × 15 sec", "1 min", "3 × 20 sec each", "Up to 2 min", "4 × 9 sec, 11 sec easy").forEach {
            val plan = Item("fx", it).timerPlan()
            assertTrue(it, plan is TimerPlan.Steps && plan.steps.any { s -> s.isWork })
        }
    }

    @Test fun repDosesGiveReps() {
        assertEquals(TimerPlan.Reps(3, 12, perSide = false), Item("fx", "3 × 12").timerPlan())
        assertEquals(TimerPlan.Reps(2, 7, perSide = true), Item("fx", "2 × 7 each arm").timerPlan())
    }

    @Test fun restAndPackGiveNull() {
        assertNull(Item("rest", "anything").timerPlan())
        assertNull(Item("pack", "2 × 15 sec").timerPlan())
        assertNull(Item("fx", "free wording").timerPlan())
    }

    @Test fun testItemsCountUpOnlyWhenTheyFeedATest() {
        // CountUp.testKey is the exercise key, not the results key.
        assertEquals(TimerPlan.CountUp(120, "q1"), Item("q1", "1 go", resultKey = "t1").timerPlan())
        // Without a result key the item is planned from its dose like any other.
        assertEquals(TimerPlan.Reps(2, 5, perSide = false), Item("q1", "2 × 5").timerPlan())
    }

    @Test fun restDayFlagAndDayList() {
        val p = Programme("p", "T", listOf(
            Week("w", days = listOf(Day(0, "a", 10, false, listOf(Item("fx", "1 min"))), Day(1, "b", 0, true, emptyList()))),
        ), mapOf("fx" to full))
        assertEquals(listOf(false, true), p.days.map { it.restDay })
    }
}
