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

    /**
     * Logs for timer runs: non-work items (Get ready, a final Easy) are dropped, and the work items of one
     * dose fold into one log (sets = full work items, workSeconds = work only). A dose is a run of
     * consecutive items with the same [PlanItem.groupId]; with no groupId, consecutive compiled items
     * of the same exercise. Other items fold like [mergeSides].
     */
    fun foldSteps(plan: List<PlanItem>, logs: List<ExerciseLog>): List<ExerciseLog> {
        val kept = plan.indices.filter { it < logs.size && plan[it].stepKind?.isWork != false }
        val out = mutableListOf<ExerciseLog>()
        var k = 0
        while (k < kept.size) {
            var end = k + 1
            while (end < kept.size && sameDose(plan[kept[k]], plan[kept[end]])) end++
            val group = kept.subList(k, end)
            val parts = mergeSides(group.map { plan[it] }, group.map { logs[it] })
            out += if (parts.size == 1) parts[0] else ExerciseLog(
                exerciseId = parts[0].exerciseId,
                setsCompleted = parts.sumOf { it.setsCompleted },
                repsCompleted = parts.sumOf { it.repsCompleted },
                workSeconds = parts.sumOf { it.workSeconds },
                skipped = parts.any { it.skipped },
            )
            k = end
        }
        return out
    }

    private fun sameDose(a: PlanItem, b: PlanItem): Boolean = when {
        a.exercise.id != b.exercise.id -> false
        a.groupId != null || b.groupId != null -> a.groupId == b.groupId
        else -> a.stepKind != null && b.stepKind != null
    }

    private fun isPair(plan: List<PlanItem>, i: Int): Boolean =
        plan.getOrNull(i)?.side == "left" && plan.getOrNull(i + 1)?.side == "right"

    /** Exercises as the user thinks of them: a left/right pair counts once. */
    fun exerciseCount(plan: List<PlanItem>): Int = plan.count { it.side != "right" }

    /** 1-based exercise number of plan[index], counting a left/right pair once. */
    fun exerciseNumber(plan: List<PlanItem>, index: Int): Int = plan.take(index + 1).count { it.side != "right" }
}
