package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseLog
import org.junit.Assert.assertEquals
import org.junit.Test

class ExerciseLogsTest {
    private fun log(id: String, sets: Int, reps: Int, work: Int, skipped: Boolean = false) =
        ExerciseLog(id, sets, reps, work, skipped)

    private fun item(id: String, side: String? = null) = PlanItem(Exercise(id, id, "how"), 1, 1, 1, 1.0, 0, side)

    @Test fun sidePairMergesIntoOneLog() {
        val plan = listOf(item("squat"), item("rdl", "left"), item("rdl", "right"), item("plank"))
        val merged = ExerciseLogs.mergeSides(plan, listOf(
            log("squat", 3, 30, 90), log("rdl", 3, 24, 60), log("rdl", 2, 16, 40, skipped = true), log("plank", 2, 0, 60),
        ))
        assertEquals(listOf(
            log("squat", 3, 30, 90), log("rdl", 2, 40, 100, skipped = true), log("plank", 2, 0, 60),
        ), merged)
    }

    @Test fun nonAdjacentRepeatsStaySeparate() {
        val plan = listOf(item("squat"), item("plank"), item("squat"))
        val logs = listOf(log("squat", 3, 30, 90), log("plank", 1, 0, 30), log("squat", 2, 20, 60))
        assertEquals(logs, ExerciseLogs.mergeSides(plan, logs))
    }

    @Test fun adjacentNonSideRepeatsStaySeparate() {
        val plan = listOf(item("squat"), item("squat"))
        val logs = listOf(log("squat", 3, 30, 90), log("squat", 2, 20, 60))
        assertEquals(logs, ExerciseLogs.mergeSides(plan, logs))
    }

    @Test fun perSideExerciseListedTwiceGivesTwoLogs() {
        val plan = listOf(item("rdl", "left"), item("rdl", "right"), item("rdl", "left"), item("rdl", "right"))
        val logs = listOf(log("rdl", 2, 20, 40), log("rdl", 2, 20, 40), log("rdl", 1, 10, 20), log("rdl", 1, 10, 20))
        assertEquals(listOf(log("rdl", 2, 40, 80), log("rdl", 1, 20, 40)), ExerciseLogs.mergeSides(plan, logs))
    }

    @Test fun exerciseCountTreatsPairAsOne() {
        assertEquals(3, ExerciseLogs.exerciseCount(listOf(item("a"), item("b", "left"), item("b", "right"), item("c"))))
    }

    @Test fun exerciseNumberCountsPairOnce() {
        val plan = listOf(item("a"), item("b", "left"), item("b", "right"), item("c"))
        assertEquals(listOf(1, 2, 2, 3), plan.indices.map { ExerciseLogs.exerciseNumber(plan, it) })
    }

    private fun step(id: String, kind: StepKind, group: String?) =
        PlanItem(Exercise(id, id, "how"), 1, 0, 30, 1.0, 0, label = kind.name, stepKind = kind, groupId = group)

    @Test fun foldStepsDropsNonWorkAndFoldsOneDoseIntoOneLog() {
        val plan = listOf(
            step("calf", StepKind.GET_READY, "c1"), step("calf", StepKind.WORK, "c1"),
            step("calf", StepKind.WORK, "c1"), step("calf", StepKind.EASY, "c1"),
        )
        val logs = listOf(log("calf", 1, 0, 5), log("calf", 1, 0, 30), log("calf", 0, 0, 12, skipped = true), log("calf", 1, 0, 30))
        assertEquals(listOf(log("calf", 1, 0, 42, skipped = true)), ExerciseLogs.foldSteps(plan, logs))
    }

    @Test fun foldStepsKeepsTwoConsecutiveDosesOfOneExerciseApart() {
        val plan = listOf(step("calf", StepKind.WORK, "c1"), step("calf", StepKind.WORK, "c1"), step("calf", StepKind.WORK, "c2"))
        val logs = listOf(log("calf", 1, 0, 30), log("calf", 1, 0, 30), log("calf", 1, 0, 30))
        assertEquals(listOf(log("calf", 2, 0, 60), log("calf", 1, 0, 30)), ExerciseLogs.foldSteps(plan, logs))
    }

    @Test fun foldStepsMergesARepDoseSidePairAndLeavesOtherExercisesAlone() {
        val rdl = Exercise("rdl", "rdl", "how", perSide = true)
        val plan = listOf(
            PlanItem(rdl, 2, 8, 0, 2.0, 20, side = "left", groupId = "r1"),
            PlanItem(rdl, 2, 8, 0, 2.0, 20, side = "right", groupId = "r1"),
            step("calf", StepKind.WORK, null), step("calf", StepKind.WORK, null),
            item("squat"),
        )
        val logs = listOf(log("rdl", 2, 16, 32), log("rdl", 2, 16, 32), log("calf", 1, 0, 30), log("calf", 1, 0, 30), log("squat", 3, 30, 90))
        assertEquals(
            listOf(log("rdl", 2, 32, 64), log("calf", 2, 0, 60), log("squat", 3, 30, 90)),
            ExerciseLogs.foldSteps(plan, logs),
        )
    }
}
