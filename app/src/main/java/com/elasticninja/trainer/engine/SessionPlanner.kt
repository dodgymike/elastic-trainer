package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.PlannedSession
import com.elasticninja.trainer.model.TimingOverride

/** Resolves a planned session into PlanItems: item value > user override > exercise default. */
object SessionPlanner {
    fun plan(
        session: PlannedSession,
        exercises: Map<String, Exercise>,
        overrides: Map<String, TimingOverride>,
    ): List<PlanItem> = TODO("ET-6")
}
