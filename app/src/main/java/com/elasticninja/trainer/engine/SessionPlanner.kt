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

    /**
     * Field by field: the per-programme value, else the old bare-id value saved before overrides were
     * per programme. A keyed rest alone does not hide a bare pace. A non-finite pace counts as unset.
     */
    fun override(overrides: Map<String, TimingOverride>, programmeId: String?, exerciseId: String): TimingOverride? {
        val keyed = programmeId?.let { overrides[overrideKey(it, exerciseId)] }
        val bare = overrides[exerciseId]
        if (keyed == null || bare == null) return keyed ?: bare
        return TimingOverride(
            repSeconds = keyed.repSeconds?.takeIf { it.isFinite() } ?: bare.repSeconds,
            restSeconds = keyed.restSeconds ?: bare.restSeconds,
        )
    }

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
