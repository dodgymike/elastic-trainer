package com.elasticninja.trainer.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DosePlannerTest {
    private data class Row(val key: String, val dose: String, val expected: String)
    private fun row(key: String, dose: String, expected: String) = Row(key, dose, expected)

    /** Renders a plan as "label|seconds|W-or-dash; ...", "up N" or "null", matching the table. */
    private fun render(p: TimerPlan?): String = when (p) {
        null -> "null"
        is TimerPlan.CountUp -> "up ${p.maxSeconds}"
        is TimerPlan.Steps -> p.steps.joinToString("; ") { "${it.label}|${it.seconds}|${if (it.isWork) "W" else "-"}" }
    }

    /** Every distinct (key, dose) pair in the designer page's W, with the page's plan() output. */
    private val table = listOf(
        row("band", "2 × 10 each way", "null"),
        row("band", "2 × 12 each way", "null"),
        row("bird", "2 × 5 each side", "null"),
        row("bird", "2 × 6 each side", "null"),
        row("bird", "2 × 8 each side", "null"),
        row("bridge", "2 × 10", "null"),
        row("bridge", "2 × 12", "null"),
        row("bridge", "3 × 10", "null"),
        row("bridge1", "2 × 8 each leg", "null"),
        row("bug", "2 × 10 each side", "null"),
        row("bug", "2 × 6 each side", "null"),
        row("bug", "2 × 8 each side", "null"),
        row("calf2", "3 × 6 each leg", "null"),
        row("calfh", "4 × 30 sec", "Get ready|5|-; Set 1 of 4|30|W; Rest|20|-; Set 2 of 4|30|W; Rest|20|-; Set 3 of 4|30|W; Rest|20|-; Set 4 of 4|30|W"),
        row("calfs", "2 × 10", "null"),
        row("calfs", "3 × 10", "null"),
        row("calfs", "3 × 8", "null"),
        row("carry", "2 × 30 sec each", "Get ready|5|-; Set 1 of 2, first side|30|W; Switch sides|8|-; Set 1 of 2, second side|30|W; Rest|20|-; Set 2 of 2, first side|30|W; Switch sides|8|-; Set 2 of 2, second side|30|W"),
        row("carry", "2 × 40 sec each", "Get ready|5|-; Set 1 of 2, first side|40|W; Switch sides|8|-; Set 1 of 2, second side|40|W; Rest|20|-; Set 2 of 2, first side|40|W; Switch sides|8|-; Set 2 of 2, second side|40|W"),
        row("clock", "2 × 5 each leg", "null"),
        row("cool", "2 min", "Go|120|W"),
        row("cool", "3 min", "Go|180|W"),
        row("cush", "3 × 30 sec each", "Get ready|5|-; Set 1 of 3, first side|30|W; Switch sides|8|-; Set 1 of 3, second side|30|W; Rest|20|-; Set 2 of 3, first side|30|W; Switch sides|8|-; Set 2 of 3, second side|30|W; Rest|20|-; Set 3 of 3, first side|30|W; Switch sides|8|-; Set 3 of 3, second side|30|W"),
        row("easy", "Up to 10 min", "Go|600|W"),
        row("ham", "2 × 10", "null"),
        row("inter", "5 × 30 sec hard, 90 sec easy", "Get ready|5|-; Hard 1 of 5|30|W; Easy 1 of 5|90|-; Hard 2 of 5|30|W; Easy 2 of 5|90|-; Hard 3 of 5|30|W; Easy 3 of 5|90|-; Hard 4 of 5|30|W; Easy 4 of 5|90|-; Hard 5 of 5|30|W; Easy 5 of 5|90|-"),
        row("inter", "6 × 30 sec hard, 90 sec easy", "Get ready|5|-; Hard 1 of 6|30|W; Easy 1 of 6|90|-; Hard 2 of 6|30|W; Easy 2 of 6|90|-; Hard 3 of 6|30|W; Easy 3 of 6|90|-; Hard 4 of 6|30|W; Easy 4 of 6|90|-; Hard 5 of 6|30|W; Easy 5 of 6|90|-; Hard 6 of 6|30|W; Easy 6 of 6|90|-"),
        row("inter", "8 × 40 sec hard, 80 sec easy", "Get ready|5|-; Hard 1 of 8|40|W; Easy 1 of 8|80|-; Hard 2 of 8|40|W; Easy 2 of 8|80|-; Hard 3 of 8|40|W; Easy 3 of 8|80|-; Hard 4 of 8|40|W; Easy 4 of 8|80|-; Hard 5 of 8|40|W; Easy 5 of 8|80|-; Hard 6 of 8|40|W; Easy 6 of 8|80|-; Hard 7 of 8|40|W; Easy 7 of 8|80|-; Hard 8 of 8|40|W; Easy 8 of 8|80|-"),
        row("inter", "9 × 60 sec hard, 60 sec easy", "Get ready|5|-; Hard 1 of 9|60|W; Easy 1 of 9|60|-; Hard 2 of 9|60|W; Easy 2 of 9|60|-; Hard 3 of 9|60|W; Easy 3 of 9|60|-; Hard 4 of 9|60|W; Easy 4 of 9|60|-; Hard 5 of 9|60|W; Easy 5 of 9|60|-; Hard 6 of 9|60|W; Easy 6 of 9|60|-; Hard 7 of 9|60|W; Easy 7 of 9|60|-; Hard 8 of 9|60|W; Easy 8 of 9|60|-; Hard 9 of 9|60|W; Easy 9 of 9|60|-"),
        row("lap", "2 × 2 min", "Get ready|5|-; Set 1 of 2|120|W; Rest|20|-; Set 2 of 2|120|W"),
        row("lap", "3 × 2 min", "Get ready|5|-; Set 1 of 3|120|W; Rest|20|-; Set 2 of 3|120|W; Rest|20|-; Set 3 of 3|120|W"),
        row("pack", "5 min", "null"),
        row("pallof", "2 × 10 each side", "null"),
        row("pallof", "2 × 8 each side", "null"),
        row("pallof", "3 × 10 each side", "null"),
        row("pallof", "3 × 12 each side", "null"),
        row("push", "2 × 10", "null"),
        row("push", "3 × 10", "null"),
        row("rest", "All day", "null"),
        row("row", "2 × 10", "null"),
        row("row", "2 × 12", "null"),
        row("row", "3 × 10", "null"),
        row("rsq", "2 × 30 sec", "Get ready|5|-; Set 1 of 2|30|W; Rest|20|-; Set 2 of 2|30|W"),
        row("rsq", "2 × 40 sec", "Get ready|5|-; Set 1 of 2|40|W; Rest|20|-; Set 2 of 2|40|W"),
        row("rsq", "3 × 45 sec", "Get ready|5|-; Set 1 of 3|45|W; Rest|20|-; Set 2 of 3|45|W; Rest|20|-; Set 3 of 3|45|W"),
        row("side", "2 × 20 sec each", "Get ready|5|-; Set 1 of 2, first side|20|W; Switch sides|8|-; Set 1 of 2, second side|20|W; Rest|20|-; Set 2 of 2, first side|20|W; Switch sides|8|-; Set 2 of 2, second side|20|W"),
        row("side", "2 × 25 sec each", "Get ready|5|-; Set 1 of 2, first side|25|W; Switch sides|8|-; Set 1 of 2, second side|25|W; Rest|20|-; Set 2 of 2, first side|25|W; Switch sides|8|-; Set 2 of 2, second side|25|W"),
        row("side", "2 × 30 sec each", "Get ready|5|-; Set 1 of 2, first side|30|W; Switch sides|8|-; Set 1 of 2, second side|30|W; Rest|20|-; Set 2 of 2, first side|30|W; Switch sides|8|-; Set 2 of 2, second side|30|W"),
        row("side", "3 × 20 sec each", "Get ready|5|-; Set 1 of 3, first side|20|W; Switch sides|8|-; Set 1 of 3, second side|20|W; Rest|20|-; Set 2 of 3, first side|20|W; Switch sides|8|-; Set 2 of 3, second side|20|W; Rest|20|-; Set 3 of 3, first side|20|W; Switch sides|8|-; Set 3 of 3, second side|20|W"),
        row("squat", "2 × 10", "null"),
        row("squat", "3 × 10", "null"),
        row("squat", "3 × 12", "null"),
        row("stance", "3 × 40 sec", "Get ready|5|-; Set 1 of 3|40|W; Rest|20|-; Set 2 of 3|40|W; Rest|20|-; Set 3 of 3|40|W"),
        row("stand", "2 × 30 sec each", "Get ready|5|-; Set 1 of 2, first side|30|W; Switch sides|8|-; Set 1 of 2, second side|30|W; Rest|20|-; Set 2 of 2, first side|30|W; Switch sides|8|-; Set 2 of 2, second side|30|W"),
        row("stand", "3 × 30 sec each", "Get ready|5|-; Set 1 of 3, first side|30|W; Switch sides|8|-; Set 1 of 3, second side|30|W; Rest|20|-; Set 2 of 3, first side|30|W; Switch sides|8|-; Set 2 of 3, second side|30|W; Rest|20|-; Set 3 of 3, first side|30|W; Switch sides|8|-; Set 3 of 3, second side|30|W"),
        row("steady", "10 min", "Go|600|W"),
        row("steady", "12 min", "Go|720|W"),
        row("steady", "15 min", "Go|900|W"),
        row("steady", "16 min", "Go|960|W"),
        row("step", "2 × 10 each leg", "null"),
        row("step", "2 × 8 each leg", "null"),
        row("step", "3 × 8 each leg", "null"),
        row("stick", "2 × 8 each way", "null"),
        row("stick", "3 × 40 sec", "Get ready|5|-; Set 1 of 3|40|W; Rest|20|-; Set 2 of 3|40|W; Rest|20|-; Set 3 of 3|40|W"),
        row("tb", "1 try each", "up 60"),
        row("tc", "1 try each", "up 120"),
        row("td", "6 min", "Go|360|W"),
        row("turn", "2 × 40 sec", "Get ready|5|-; Set 1 of 2|40|W; Rest|20|-; Set 2 of 2|40|W"),
        row("turn", "3 × 40 sec", "Get ready|5|-; Set 1 of 3|40|W; Rest|20|-; Set 2 of 3|40|W; Rest|20|-; Set 3 of 3|40|W"),
        row("tw", "1 try", "up 120"),
        row("wall", "2 × 45 sec", "Get ready|5|-; Set 1 of 2|45|W; Rest|20|-; Set 2 of 2|45|W"),
        row("warm", "4 min", "Go|240|W"),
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
        assertEquals(Step("Get ready", 5, false), steps.first())
        assertEquals(13, steps.size)
        assertEquals(Step("Hard 1 of 6", 30, true), steps[1])
        assertEquals(Step("Easy 6 of 6", 90, false), steps.last())
        assertEquals(0, steps.count { it.label == "Rest" })
    }

    @Test fun eachMeansBothSidesWithAnEightSecondSwitch() {
        val steps = (DosePlanner.plan("stand", "3 × 30 sec each") as TimerPlan.Steps).steps
        assertEquals(
            listOf(
                Step("Get ready", 5, false),
                Step("Set 1 of 3, first side", 30, true), Step("Switch sides", 8, false), Step("Set 1 of 3, second side", 30, true),
                Step("Rest", 20, false),
                Step("Set 2 of 3, first side", 30, true), Step("Switch sides", 8, false), Step("Set 2 of 3, second side", 30, true),
                Step("Rest", 20, false),
                Step("Set 3 of 3, first side", 30, true), Step("Switch sides", 8, false), Step("Set 3 of 3, second side", 30, true),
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
                Step("Get ready", 5, false), Step("Set 1 of 4", 30, true), Step("Rest", 20, false),
                Step("Set 2 of 4", 30, true), Step("Rest", 20, false), Step("Set 3 of 4", 30, true),
                Step("Rest", 20, false), Step("Set 4 of 4", 30, true),
            )),
            DosePlanner.plan("calfh", "4 × 30 sec"),
        )
        assertEquals(
            TimerPlan.Steps(listOf(Step("Get ready", 5, false), Step("Set 1 of 2", 120, true), Step("Rest", 20, false), Step("Set 2 of 2", 120, true))),
            DosePlanner.plan("lap", "2 × 2 min"),
        )
    }

    @Test fun testsCountUpWithTheHandoverCaps() {
        assertEquals(TimerPlan.CountUp(120), DosePlanner.plan("tw", "1 try")) // wall sit
        assertEquals(TimerPlan.CountUp(120), DosePlanner.plan("tc", "1 try each")) // side plank
        assertEquals(TimerPlan.CountUp(60), DosePlanner.plan("tb", "1 try each")) // single-leg stand
    }

    @Test fun restPackAndRepDosesHaveNoTimer() {
        assertNull(DosePlanner.plan("rest", "All day"))
        assertNull(DosePlanner.plan("pack", "5 min"))
        assertNull(DosePlanner.plan("squat", "3 × 10"))
        assertNull(DosePlanner.plan("step", "2 × 8 each leg"))
        assertNull(DosePlanner.plan("tw", "1 try", testKeys = emptySet()))
    }
}
