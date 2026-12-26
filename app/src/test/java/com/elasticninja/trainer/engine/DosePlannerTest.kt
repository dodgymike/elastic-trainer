package com.elasticninja.trainer.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DosePlannerTest {
    internal data class Row(val key: String, val dose: String, val expected: String)
    private fun row(key: String, dose: String, expected: String) = Row(key, dose, expected)

    /** Renders a plan as "label|seconds|W-or-dash|kind; ...", "up N", "reps SxR[ each]" or "null", matching the table. */
    private fun render(p: TimerPlan?): String = when (p) {
        null -> "null"
        is TimerPlan.CountUp -> "up ${p.maxSeconds}"
        is TimerPlan.Reps -> "reps ${p.sets}x${p.reps}${if (p.perSide) " each" else ""}"
        is TimerPlan.Steps -> p.steps.joinToString("; ") { "${it.label}|${it.seconds}|${if (it.isWork) "W" else "-"}|${it.kind.name.lowercase()}" }
    }

    /** Every distinct (key, dose) pair in the designer page's W, with the page's plan() output. */
    internal val table = listOf(
        row("band", "2 × 10 each way", "reps 2x10 each"),
        row("band", "2 × 12 each way", "reps 2x12 each"),
        row("bird", "2 × 5 each side", "reps 2x5 each"),
        row("bird", "2 × 6 each side", "reps 2x6 each"),
        row("bird", "2 × 8 each side", "reps 2x8 each"),
        row("bridge", "2 × 10", "reps 2x10"),
        row("bridge", "2 × 12", "reps 2x12"),
        row("bridge", "3 × 10", "reps 3x10"),
        row("bridge1", "2 × 8 each leg", "reps 2x8 each"),
        row("bug", "2 × 10 each side", "reps 2x10 each"),
        row("bug", "2 × 6 each side", "reps 2x6 each"),
        row("bug", "2 × 8 each side", "reps 2x8 each"),
        row("calf2", "3 × 6 each leg", "reps 3x6 each"),
        row("calfh", "4 × 30 sec", "Get ready|5|-|get_ready; Set 1 of 4|30|W|work; Rest|20|-|rest; Set 2 of 4|30|W|work; Rest|20|-|rest; Set 3 of 4|30|W|work; Rest|20|-|rest; Set 4 of 4|30|W|work"),
        row("calfs", "2 × 10", "reps 2x10"),
        row("calfs", "3 × 10", "reps 3x10"),
        row("calfs", "3 × 8", "reps 3x8"),
        row("carry", "2 × 30 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|30|W|work; Rest|20|-|rest; Set 2 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|30|W|work"),
        row("carry", "2 × 40 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|40|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|40|W|work; Rest|20|-|rest; Set 2 of 2, first side|40|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|40|W|work"),
        row("clock", "2 × 5 each leg", "reps 2x5 each"),
        row("cool", "2 min", "Go|120|W|work"),
        row("cool", "3 min", "Go|180|W|work"),
        row("cush", "3 × 30 sec each", "Get ready|5|-|get_ready; Set 1 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 1 of 3, second side|30|W|work; Rest|20|-|rest; Set 2 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 2 of 3, second side|30|W|work; Rest|20|-|rest; Set 3 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 3 of 3, second side|30|W|work"),
        row("easy", "Up to 10 min", "Go|600|W|work"),
        row("ham", "2 × 10", "reps 2x10"),
        row("inter", "5 × 30 sec hard, 90 sec easy", "Get ready|5|-|get_ready; Hard 1 of 5|30|W|work; Easy 1 of 5|90|-|easy; Hard 2 of 5|30|W|work; Easy 2 of 5|90|-|easy; Hard 3 of 5|30|W|work; Easy 3 of 5|90|-|easy; Hard 4 of 5|30|W|work; Easy 4 of 5|90|-|easy; Hard 5 of 5|30|W|work; Easy 5 of 5|90|-|easy"),
        row("inter", "6 × 30 sec hard, 90 sec easy", "Get ready|5|-|get_ready; Hard 1 of 6|30|W|work; Easy 1 of 6|90|-|easy; Hard 2 of 6|30|W|work; Easy 2 of 6|90|-|easy; Hard 3 of 6|30|W|work; Easy 3 of 6|90|-|easy; Hard 4 of 6|30|W|work; Easy 4 of 6|90|-|easy; Hard 5 of 6|30|W|work; Easy 5 of 6|90|-|easy; Hard 6 of 6|30|W|work; Easy 6 of 6|90|-|easy"),
        row("inter", "8 × 40 sec hard, 80 sec easy", "Get ready|5|-|get_ready; Hard 1 of 8|40|W|work; Easy 1 of 8|80|-|easy; Hard 2 of 8|40|W|work; Easy 2 of 8|80|-|easy; Hard 3 of 8|40|W|work; Easy 3 of 8|80|-|easy; Hard 4 of 8|40|W|work; Easy 4 of 8|80|-|easy; Hard 5 of 8|40|W|work; Easy 5 of 8|80|-|easy; Hard 6 of 8|40|W|work; Easy 6 of 8|80|-|easy; Hard 7 of 8|40|W|work; Easy 7 of 8|80|-|easy; Hard 8 of 8|40|W|work; Easy 8 of 8|80|-|easy"),
        row("inter", "9 × 60 sec hard, 60 sec easy", "Get ready|5|-|get_ready; Hard 1 of 9|60|W|work; Easy 1 of 9|60|-|easy; Hard 2 of 9|60|W|work; Easy 2 of 9|60|-|easy; Hard 3 of 9|60|W|work; Easy 3 of 9|60|-|easy; Hard 4 of 9|60|W|work; Easy 4 of 9|60|-|easy; Hard 5 of 9|60|W|work; Easy 5 of 9|60|-|easy; Hard 6 of 9|60|W|work; Easy 6 of 9|60|-|easy; Hard 7 of 9|60|W|work; Easy 7 of 9|60|-|easy; Hard 8 of 9|60|W|work; Easy 8 of 9|60|-|easy; Hard 9 of 9|60|W|work; Easy 9 of 9|60|-|easy"),
        row("lap", "2 × 2 min", "Get ready|5|-|get_ready; Set 1 of 2|120|W|work; Rest|20|-|rest; Set 2 of 2|120|W|work"),
        row("lap", "3 × 2 min", "Get ready|5|-|get_ready; Set 1 of 3|120|W|work; Rest|20|-|rest; Set 2 of 3|120|W|work; Rest|20|-|rest; Set 3 of 3|120|W|work"),
        row("pack", "5 min", "null"),
        row("pallof", "2 × 10 each side", "reps 2x10 each"),
        row("pallof", "2 × 8 each side", "reps 2x8 each"),
        row("pallof", "3 × 10 each side", "reps 3x10 each"),
        row("pallof", "3 × 12 each side", "reps 3x12 each"),
        row("push", "2 × 10", "reps 2x10"),
        row("push", "3 × 10", "reps 3x10"),
        row("rest", "All day", "null"),
        row("row", "2 × 10", "reps 2x10"),
        row("row", "2 × 12", "reps 2x12"),
        row("row", "3 × 10", "reps 3x10"),
        row("rsq", "2 × 30 sec", "Get ready|5|-|get_ready; Set 1 of 2|30|W|work; Rest|20|-|rest; Set 2 of 2|30|W|work"),
        row("rsq", "2 × 40 sec", "Get ready|5|-|get_ready; Set 1 of 2|40|W|work; Rest|20|-|rest; Set 2 of 2|40|W|work"),
        row("rsq", "3 × 45 sec", "Get ready|5|-|get_ready; Set 1 of 3|45|W|work; Rest|20|-|rest; Set 2 of 3|45|W|work; Rest|20|-|rest; Set 3 of 3|45|W|work"),
        row("side", "2 × 20 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|20|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|20|W|work; Rest|20|-|rest; Set 2 of 2, first side|20|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|20|W|work"),
        row("side", "2 × 25 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|25|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|25|W|work; Rest|20|-|rest; Set 2 of 2, first side|25|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|25|W|work"),
        row("side", "2 × 30 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|30|W|work; Rest|20|-|rest; Set 2 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|30|W|work"),
        row("side", "3 × 20 sec each", "Get ready|5|-|get_ready; Set 1 of 3, first side|20|W|work; Switch sides|8|-|switch; Set 1 of 3, second side|20|W|work; Rest|20|-|rest; Set 2 of 3, first side|20|W|work; Switch sides|8|-|switch; Set 2 of 3, second side|20|W|work; Rest|20|-|rest; Set 3 of 3, first side|20|W|work; Switch sides|8|-|switch; Set 3 of 3, second side|20|W|work"),
        row("squat", "2 × 10", "reps 2x10"),
        row("squat", "3 × 10", "reps 3x10"),
        row("squat", "3 × 12", "reps 3x12"),
        row("stance", "3 × 40 sec", "Get ready|5|-|get_ready; Set 1 of 3|40|W|work; Rest|20|-|rest; Set 2 of 3|40|W|work; Rest|20|-|rest; Set 3 of 3|40|W|work"),
        row("stand", "2 × 30 sec each", "Get ready|5|-|get_ready; Set 1 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 1 of 2, second side|30|W|work; Rest|20|-|rest; Set 2 of 2, first side|30|W|work; Switch sides|8|-|switch; Set 2 of 2, second side|30|W|work"),
        row("stand", "3 × 30 sec each", "Get ready|5|-|get_ready; Set 1 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 1 of 3, second side|30|W|work; Rest|20|-|rest; Set 2 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 2 of 3, second side|30|W|work; Rest|20|-|rest; Set 3 of 3, first side|30|W|work; Switch sides|8|-|switch; Set 3 of 3, second side|30|W|work"),
        row("steady", "10 min", "Go|600|W|work"),
        row("steady", "12 min", "Go|720|W|work"),
        row("steady", "15 min", "Go|900|W|work"),
        row("steady", "16 min", "Go|960|W|work"),
        row("step", "2 × 10 each leg", "reps 2x10 each"),
        row("step", "2 × 8 each leg", "reps 2x8 each"),
        row("step", "3 × 8 each leg", "reps 3x8 each"),
        row("stick", "2 × 8 each way", "reps 2x8 each"),
        row("stick", "3 × 40 sec", "Get ready|5|-|get_ready; Set 1 of 3|40|W|work; Rest|20|-|rest; Set 2 of 3|40|W|work; Rest|20|-|rest; Set 3 of 3|40|W|work"),
        row("tb", "1 try each", "up 60"),
        row("tc", "1 try each", "up 120"),
        row("td", "6 min", "Go|360|W|work"),
        row("turn", "2 × 40 sec", "Get ready|5|-|get_ready; Set 1 of 2|40|W|work; Rest|20|-|rest; Set 2 of 2|40|W|work"),
        row("turn", "3 × 40 sec", "Get ready|5|-|get_ready; Set 1 of 3|40|W|work; Rest|20|-|rest; Set 2 of 3|40|W|work; Rest|20|-|rest; Set 3 of 3|40|W|work"),
        row("tw", "1 try", "up 120"),
        row("wall", "2 × 45 sec", "Get ready|5|-|get_ready; Set 1 of 2|45|W|work; Rest|20|-|rest; Set 2 of 2|45|W|work"),
        row("warm", "4 min", "Go|240|W|work"),
    )

    @Test fun tableCoversEveryDistinctPairInThePage() {
        assertEquals(72, table.size)
        assertEquals(72, table.map { it.key to it.dose }.toSet().size)
    }

    @Test fun everyDoseInThePageGivesTheSameStepsAsThePage() {
        for (r in table) assertEquals("${r.key} / ${r.dose}", r.expected, render(DosePlanner.plan(r.key, r.dose)))
    }

    @Test fun intervalsAlternateHardAndEasyWithNoRest() {
        val steps = (DosePlanner.plan("inter", "6 × 30 sec hard, 90 sec easy") as TimerPlan.Steps).steps
        assertEquals(Step("Get ready", 5, false, StepKind.GET_READY), steps.first())
        assertEquals(13, steps.size)
        assertEquals(Step("Hard 1 of 6", 30, true), steps[1])
        assertEquals(Step("Easy 6 of 6", 90, false, StepKind.EASY), steps.last())
        assertEquals(0, steps.count { it.label == "Rest" })
    }

    @Test fun eachMeansBothSidesWithAnEightSecondSwitch() {
        val steps = (DosePlanner.plan("stand", "3 × 30 sec each") as TimerPlan.Steps).steps
        assertEquals(
            listOf(
                Step("Get ready", 5, false, StepKind.GET_READY),
                Step("Set 1 of 3, first side", 30, true), Step("Switch sides", 8, false, StepKind.SWITCH), Step("Set 1 of 3, second side", 30, true),
                Step("Rest", 20, false),
                Step("Set 2 of 3, first side", 30, true), Step("Switch sides", 8, false, StepKind.SWITCH), Step("Set 2 of 3, second side", 30, true),
                Step("Rest", 20, false),
                Step("Set 3 of 3, first side", 30, true), Step("Switch sides", 8, false, StepKind.SWITCH), Step("Set 3 of 3, second side", 30, true),
            ),
            steps,
        )
    }

    @Test fun singleTimedDoseIsOneGoStepWithNoGetReady() {
        assertEquals(TimerPlan.Steps(listOf(Step("Go", 600, true))), DosePlanner.plan("easy", "Up to 10 min"))
        assertEquals(TimerPlan.Steps(listOf(Step("Go", 240, true))), DosePlanner.plan("warm", "4 min"))
    }

    @Test fun setsAreSeparatedByTwentySecondRests() {
        assertEquals(
            TimerPlan.Steps(listOf(
                Step("Get ready", 5, false, StepKind.GET_READY), Step("Set 1 of 4", 30, true), Step("Rest", 20, false),
                Step("Set 2 of 4", 30, true), Step("Rest", 20, false), Step("Set 3 of 4", 30, true),
                Step("Rest", 20, false), Step("Set 4 of 4", 30, true),
            )),
            DosePlanner.plan("calfh", "4 × 30 sec"),
        )
        assertEquals(
            TimerPlan.Steps(listOf(Step("Get ready", 5, false, StepKind.GET_READY), Step("Set 1 of 2", 120, true), Step("Rest", 20, false), Step("Set 2 of 2", 120, true))),
            DosePlanner.plan("lap", "2 × 2 min"),
        )
    }

    @Test fun testsCountUpWithTheHandoverCaps() {
        assertEquals(TimerPlan.CountUp(120, "tw"), DosePlanner.plan("tw", "1 try"))
        assertEquals(TimerPlan.CountUp(120, "tc"), DosePlanner.plan("tc", "1 try each"))
        assertEquals(TimerPlan.CountUp(60, "tb"), DosePlanner.plan("tb", "1 try each"))
    }

    @Test fun restPackAndNonTestTriesHaveNoTimer() {
        assertNull(DosePlanner.plan("rest", "All day"))
        assertNull(DosePlanner.plan("pack", "5 min"))
        assertNull(DosePlanner.plan("tw", "1 try", testKeys = emptySet()))
        assertNull(DosePlanner.plan("tc", "1 try each", testKeys = emptySet()))
        assertNull(DosePlanner.plan("squat", "All day"))
    }

    @Test fun repDosesGiveRepsWithSetsRepsAndSides() {
        assertEquals(TimerPlan.Reps(3, 10, perSide = false), DosePlanner.plan("squat", "3 × 10"))
        assertEquals(TimerPlan.Reps(2, 8, perSide = true), DosePlanner.plan("step", "2 × 8 each leg"))
        assertEquals(TimerPlan.Reps(2, 10, perSide = true), DosePlanner.plan("band", "2 × 10 each way"))
        assertEquals(TimerPlan.Reps(2, 6, perSide = true), DosePlanner.plan("bird", "2 × 6 each side"))
    }

    @Test fun stepKindsAreSetExplicitlyNotReadFromLabels() {
        val sides = (DosePlanner.plan("stand", "2 × 30 sec each") as TimerPlan.Steps).steps.map { it.kind }
        assertEquals(
            listOf(StepKind.GET_READY, StepKind.WORK, StepKind.SWITCH, StepKind.WORK, StepKind.REST,
                StepKind.WORK, StepKind.SWITCH, StepKind.WORK),
            sides,
        )
        val inter = (DosePlanner.plan("inter", "5 × 30 sec hard, 90 sec easy") as TimerPlan.Steps).steps
        assertEquals(StepKind.EASY, inter.last().kind)
        assertEquals(StepKind.WORK, Step("x", 1, true).kind) // derived default
        assertEquals(StepKind.REST, Step("x", 1, false).kind)
    }

    /** Regression: "0 × 30 sec" gave an empty plan and an overlong count threw; both now mean 1. */
    @Test fun zeroOrUnparsableCountMeansOne() {
        val one = TimerPlan.Steps(listOf(Step("Go", 30, true)))
        assertEquals(one, DosePlanner.plan("rsq", "0 × 30 sec"))
        assertEquals(one, DosePlanner.plan("rsq", "99999999999 × 30 sec"))
        assertEquals(TimerPlan.Reps(1, 10, perSide = false), DosePlanner.plan("squat", "0 × 10"))
        assertEquals(TimerPlan.Reps(1, 1, perSide = false), DosePlanner.plan("squat", "99999999999 × 0"))
    }

    /** Regression: an overflowing duration threw; now the dose has no timer. */
    @Test fun overflowingSecondsGiveNoTimer() {
        assertNull(DosePlanner.plan("rsq", "2 × 99999999999 sec"))
        assertNull(DosePlanner.plan("rsq", "35791395 min"))
        assertNull(DosePlanner.plan("inter", "5 × 30 sec hard, 99999999999 sec easy"))
        assertNull(DosePlanner.plan("inter", "5 × 30 sec hard, 35791395 min easy"))
        assertEquals(TimerPlan.Steps(listOf(Step("Go", 35_791_394 * 60, true))), DosePlanner.plan("rsq", "35791394 min"))
    }

    @Test fun stepKindMustAgreeWithIsWork() {
        assertThrows(IllegalArgumentException::class.java) { Step("x", 1, true, StepKind.REST) }
        for (k in StepKind.entries.filter { !it.isWork }) {
            assertThrows(IllegalArgumentException::class.java) { Step("x", 1, true, k) }
            assertEquals(k, Step("x", 1, false, k).kind)
        }
        assertThrows(IllegalArgumentException::class.java) { Step("x", 1, false, StepKind.WORK) }
        for (r in table) (DosePlanner.plan(r.key, r.dose) as? TimerPlan.Steps)?.steps?.forEach { assertEquals(it.kind.isWork, it.isWork) }
    }
}
