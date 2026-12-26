package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.ExerciseLog

/** Folds per-side halves back into one log per exercise, for results, totals and upload. */
object ExerciseLogs {
    /**
     * [logs] is index-aligned with [plan] (SessionEngine.logs()). Only a planned left/right pair is
     * merged; adjacent repeats of the same exercise (e.g. an imported [squat, squat]) stay separate.
     */
    fun mergeSides(plan: List<PlanItem>, logs: List<ExerciseLog>): List<ExerciseLog> {
        val out = mutableListOf<ExerciseLog>()
        var i = 0
        while (i < logs.size) {
            val log = logs[i]
            val next = logs.getOrNull(i + 1)
            if (next != null && isPair(plan, i) && next.exerciseId == log.exerciseId) {
                out += ExerciseLog(
                    exerciseId = log.exerciseId,
                    setsCompleted = minOf(log.setsCompleted, next.setsCompleted),
                    repsCompleted = log.repsCompleted + next.repsCompleted,
                    workSeconds = log.workSeconds + next.workSeconds,
                    skipped = log.skipped || next.skipped,
                )
                i += 2
            } else {
                out += log
                i++
            }
        }
        return out
    }

    private fun isPair(plan: List<PlanItem>, i: Int): Boolean =
        plan.getOrNull(i)?.side == "left" && plan.getOrNull(i + 1)?.side == "right"

    /** Exercises as the user thinks of them: a left/right pair counts once. */
    fun exerciseCount(plan: List<PlanItem>): Int = plan.count { it.side != "right" }

    /** 1-based exercise number of plan[index], counting a left/right pair once. */
    fun exerciseNumber(plan: List<PlanItem>, index: Int): Int = plan.take(index + 1).count { it.side != "right" }
}
