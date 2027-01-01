package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.TimingOverride

/**
 * Turns a dose's TimerPlan into PlanItems for SessionEngine. Run compiled Steps with
 * `readyMs = 0`: multi-set plans carry their own "Get ready" step and a single "Go" starts at once.
 */
object StepCompiler {
    /** Rest between rep sets when the dose gives none (the owner's choice); a user override still wins. */
    const val DEFAULT_REP_REST_SECONDS = 20

    /** SessionEngine clamps rests to this; a longer non-work step runs as a standalone hold instead. */
    const val MAX_REST_SECONDS = 600

    /**
     * Each work step is a one-set timed hold. A non-work step becomes the previous work item's rest, or
     * a standalone non-work hold when it leads, has no work after it (a final "Easy"), follows another non-work step
     * or is over [MAX_REST_SECONDS]. A 0 s non-work step is dropped.
     */
    fun compile(exercise: Exercise, plan: TimerPlan.Steps, groupId: String? = null): List<PlanItem> {
        val timed = exercise.copy(kind = ExerciseKind.HOLD)
        val out = mutableListOf<PlanItem>()
        plan.steps.forEachIndexed { i, step ->
            val prev = out.lastOrNull()
            // The engine runs no rest after the last item, so a non-work step with no work after it stands alone.
            val workFollows = plan.steps.subList(i + 1, plan.steps.size).any { it.isWork }
            if (!step.isWork && step.seconds <= 0) return@forEachIndexed
            val prevIsBareWork = prev != null && prev.stepKind?.isWork == true && prev.restLabel == null
            if (!step.isWork && prevIsBareWork && workFollows && step.seconds <= MAX_REST_SECONDS) {
                out[out.lastIndex] = prev!!.copy(restSeconds = step.seconds, restLabel = step.label, restKind = step.kind)
            } else {
                out += PlanItem(
                    exercise = timed, sets = 1, reps = 0, holdSeconds = step.seconds,
                    repSeconds = exercise.defaultRepSeconds, restSeconds = 0,
                    label = step.label, stepKind = step.kind, groupId = groupId,
                )
            }
        }
        return out
    }

    /** A rep dose on the existing REPS path: rep counting, perSide split, D7 pace and rest ([restSeconds] unless overridden). */
    fun compile(
        exercise: Exercise,
        plan: TimerPlan.Reps,
        override: TimingOverride? = null,
        groupId: String? = null,
        restSeconds: Int = DEFAULT_REP_REST_SECONDS,
    ): List<PlanItem> =
        SessionPlanner.resolve(
            exercise.copy(kind = ExerciseKind.REPS, perSide = plan.perSide),
            sets = plan.sets,
            reps = plan.reps,
            holdSeconds = exercise.defaultHoldSeconds,
            itemRest = restSeconds,
            user = override,
        ).map { it.copy(groupId = groupId) }

    /** A rep dose with the user's saved pace and rest for [programmeId] (keyed, else the bare v1 value). */
    fun compile(
        exercise: Exercise,
        plan: TimerPlan.Reps,
        overrides: Map<String, TimingOverride>,
        programmeId: String,
        groupId: String? = null,
    ): List<PlanItem> = compile(exercise, plan, SessionPlanner.override(overrides, programmeId, exercise.id), groupId)
}
