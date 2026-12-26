package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseLog
import org.junit.Assert.assertEquals
import org.junit.Test

class ExerciseLogsTest {
    private fun log(id: String, sets: Int, reps: Int, work: Int, skipped: Boolean = false) =
        ExerciseLog(id, sets, reps, work, skipped)

    @Test fun sidePairMergesIntoOneLog() {
        val merged = ExerciseLogs.mergeSides(listOf(
            log("squat", 3, 30, 90), log("rdl", 3, 24, 60), log("rdl", 2, 16, 40, skipped = true), log("plank", 2, 0, 60),
        ))
        assertEquals(listOf(
            log("squat", 3, 30, 90), log("rdl", 2, 40, 100, skipped = true), log("plank", 2, 0, 60),
        ), merged)
    }

    @Test fun nonAdjacentRepeatsStaySeparate() {
        val logs = listOf(log("squat", 3, 30, 90), log("plank", 1, 0, 30), log("squat", 2, 20, 60))
        assertEquals(logs, ExerciseLogs.mergeSides(logs))
    }

    @Test fun exerciseCountTreatsPairAsOne() {
        val ex = Exercise("a", "A", "how")
        fun item(side: String?) = PlanItem(ex, 1, 1, 1, 1.0, 0, side)
        assertEquals(3, ExerciseLogs.exerciseCount(listOf(item(null), item("left"), item("right"), item(null))))
    }
}
