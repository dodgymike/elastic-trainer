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

    /**
     * Each work step is a one-set timed hold. A non-work step becomes the previous item's rest, or a
     * standalone non-work hold when it leads, trails (a final "Easy") or follows another rest.
     */
    fun compile(exercise: Exercise, plan: TimerPlan.Steps): List<PlanItem> {
        val timed = exercise.copy(kind = ExerciseKind.HOLD)
        val out = mutableListOf<PlanItem>()
        plan.steps.forEachIndexed { i, step ->
            val prev = out.lastOrNull()
            val trailing = i == plan.steps.lastIndex
            if (!step.isWork && prev != null && prev.restLabel == null && !trailing) {
                out[out.lastIndex] = prev.copy(restSeconds = step.seconds, restLabel = step.label, restKind = step.kind)
            } else {
                out += PlanItem(
                    exercise = timed, sets = 1, reps = 0, holdSeconds = step.seconds,
                    repSeconds = exercise.defaultRepSeconds, restSeconds = 0,
                    label = step.label, stepKind = step.kind,
                )
            }
        }
        return out
    }

    /** A rep dose on the existing REPS path: rep counting, perSide split, D7 pace and rest. */
    fun compile(exercise: Exercise, plan: TimerPlan.Reps, override: TimingOverride? = null): List<PlanItem> =
        SessionPlanner.resolve(
            exercise.copy(kind = ExerciseKind.REPS, perSide = plan.perSide),
            sets = plan.sets,
            reps = plan.reps,
            holdSeconds = exercise.defaultHoldSeconds,
            itemRest = DEFAULT_REP_REST_SECONDS,
            user = override,
        )
}
