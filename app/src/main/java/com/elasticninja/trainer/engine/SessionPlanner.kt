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
    ): List<PlanItem> = session.items.mapNotNull { item ->
        val ex = exercises[item.exerciseId] ?: return@mapNotNull null
        val user = overrides[item.exerciseId]
        PlanItem(
            exercise = ex,
            sets = item.sets ?: ex.defaultSets,
            reps = item.reps ?: ex.defaultReps,
            holdSeconds = item.holdSeconds ?: ex.defaultHoldSeconds,
            // SessionItem has no repSeconds, so pace is override > default.
            repSeconds = user?.repSeconds ?: ex.defaultRepSeconds,
            restSeconds = user?.restSeconds ?: item.restSeconds ?: ex.defaultRestSeconds,
        )
    }
}
