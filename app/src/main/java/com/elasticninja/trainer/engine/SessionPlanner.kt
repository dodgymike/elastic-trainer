package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.PlannedSession
import com.elasticninja.trainer.model.TimingOverride

/**
 * Resolves a planned session into PlanItems. Sets/reps/hold: item > default.
 * Rep pace and rest are user choices, so: user override > item > exercise default (D7).
 */
object SessionPlanner {
    /** Overrides are keyed per programme, since two programmes can share an exercise id. */
    fun overrideKey(programmeId: String, exerciseId: String): String = "$programmeId:$exerciseId"

    /** The per-programme override, else the old bare-id key saved before overrides were per programme. */
    fun override(overrides: Map<String, TimingOverride>, programmeId: String?, exerciseId: String): TimingOverride? =
        programmeId?.let { overrides[overrideKey(it, exerciseId)] } ?: overrides[exerciseId]

    fun plan(
        session: PlannedSession,
        exercises: Map<String, Exercise>,
        overrides: Map<String, TimingOverride>,
        programmeId: String? = null,
    ): List<PlanItem> = session.items.flatMap { item ->
        val ex = exercises[item.exerciseId] ?: return@flatMap emptyList()
        resolve(
            ex,
            sets = item.sets ?: ex.defaultSets,
            reps = item.reps ?: ex.defaultReps,
            holdSeconds = item.holdSeconds ?: ex.defaultHoldSeconds,
            itemRest = item.restSeconds,
            user = override(overrides, programmeId, item.exerciseId),
        )
    }

    /** One exercise, D7 precedence for pace and rest; a perSide exercise becomes left then right. */
    internal fun resolve(
        ex: Exercise,
        sets: Int,
        reps: Int,
        holdSeconds: Int,
        itemRest: Int?,
        user: TimingOverride?,
    ): List<PlanItem> {
        val base = PlanItem(
            exercise = ex,
            sets = sets,
            reps = reps,
            holdSeconds = holdSeconds,
            // SessionItem has no repSeconds, so pace is override > default. A NaN override falls through.
            repSeconds = user?.repSeconds?.takeIf { it.isFinite() } ?: ex.defaultRepSeconds,
            restSeconds = user?.restSeconds ?: itemRest ?: ex.defaultRestSeconds,
        )
        // perSide: left then right, identical timings; the left half's rest is the switch between sides.
        return if (ex.perSide) listOf(base.copy(side = "left"), base.copy(side = "right")) else listOf(base)
    }
}
