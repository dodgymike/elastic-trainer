package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.ExerciseLog

/** Folds per-side halves back into one log per exercise, for results, totals and upload. */
object ExerciseLogs {
    /** Adjacent logs with the same exerciseId are a left/right pair (see SessionPlanner). */
    fun mergeSides(logs: List<ExerciseLog>): List<ExerciseLog> = logs.fold(mutableListOf()) { acc, log ->
        val last = acc.lastOrNull()
        if (last != null && last.exerciseId == log.exerciseId) {
            acc[acc.lastIndex] = ExerciseLog(
                exerciseId = log.exerciseId,
                setsCompleted = minOf(last.setsCompleted, log.setsCompleted),
                repsCompleted = last.repsCompleted + log.repsCompleted,
                workSeconds = last.workSeconds + log.workSeconds,
                skipped = last.skipped || log.skipped,
            )
        } else acc += log
        acc
    }

    /** Exercises as the user thinks of them: a left/right pair counts once. */
    fun exerciseCount(plan: List<PlanItem>): Int = plan.count { it.side != "right" }
}
