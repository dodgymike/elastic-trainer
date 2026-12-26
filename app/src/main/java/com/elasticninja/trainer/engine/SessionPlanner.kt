package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.PlannedSession
import com.elasticninja.trainer.model.TimingOverride

/**
 * Resolves a planned session into PlanItems. Sets/reps/hold: item > default.
 * Rep pace and rest are user choices, so: user override > item > exercise default (D7).
 */
object SessionPlanner {
    fun plan(
        session: PlannedSession,
        exercises: Map<String, Exercise>,
        overrides: Map<String, TimingOverride>,
    ): List<PlanItem> = session.items.flatMap { item ->
        val ex = exercises[item.exerciseId] ?: return@flatMap emptyList()
        val user = overrides[item.exerciseId]
        val base = PlanItem(
            exercise = ex,
            sets = item.sets ?: ex.defaultSets,
            reps = item.reps ?: ex.defaultReps,
            holdSeconds = item.holdSeconds ?: ex.defaultHoldSeconds,
            // SessionItem has no repSeconds, so pace is override > default. A NaN override falls through.
            repSeconds = user?.repSeconds?.takeIf { it.isFinite() } ?: ex.defaultRepSeconds,
            restSeconds = user?.restSeconds ?: item.restSeconds ?: ex.defaultRestSeconds,
        )
        // perSide: left then right, identical timings; the left half's rest is the switch between sides.
        if (ex.perSide) listOf(base.copy(side = "left"), base.copy(side = "right")) else listOf(base)
    }
}
