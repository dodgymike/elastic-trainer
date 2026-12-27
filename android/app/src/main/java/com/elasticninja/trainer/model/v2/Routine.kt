package com.elasticninja.trainer.model.v2

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise as TimerExercise
import com.elasticninja.trainer.model.ExerciseKind
import kotlinx.serialization.Serializable

/**
 * A built-in routine outside the day-based programme, e.g. the post-run stretches (D38). It has its own
 * id and is logged on its own, so it never ticks programme days.
 */
@Serializable
data class Routine(
    val id: String,
    val title: String,
    /** Shown before the routine starts. */
    val safety: String,
    /** One-line tips for the safety notes. */
    val tips: List<String> = emptyList(),
    /** Rest between sets, for timed and rep doses alike. */
    val restSeconds: Int,
    val sessions: List<RoutineSession>,
    val exercises: Map<String, Exercise>,
) {
    fun session(key: String): RoutineSession? = sessions.firstOrNull { it.key == key }
}

/** One way through the routine ("full" or "short"); [minutes] is the approved label for its exercise time. */
@Serializable
data class RoutineSession(val key: String, val title: String, val minutes: Int, val items: List<RoutineItem>)

/** One exercise in a session. [optional] items may be skipped; [repSeconds] paces a rep dose (null: timer default). */
@Serializable
data class RoutineItem(
    val exerciseKey: String,
    val dose: String,
    val optional: Boolean = false,
    val repSeconds: Double? = null,
) {
    /** The dose as timer steps or reps, with the routine's [restSeconds] between sets. */
    fun timerPlan(restSeconds: Int): TimerPlan? =
        DosePlanner.plan(exerciseKey, dose, testKeys = emptySet(), restSeconds = restSeconds)

    /** Engine items for this dose at the routine's pace and rest; empty when the dose has no timer. */
    fun planItems(name: String, restSeconds: Int, groupId: String? = null): List<PlanItem> {
        val base = TimerExercise(id = exerciseKey, name = name, howTo = "", kind = ExerciseKind.REPS)
        val ex = repSeconds?.let { base.copy(defaultRepSeconds = it) } ?: base
        return when (val plan = timerPlan(restSeconds)) {
            is TimerPlan.Steps -> StepCompiler.compile(ex, plan, groupId)
            is TimerPlan.Reps -> StepCompiler.compile(ex, plan, override = null, groupId = groupId, restSeconds = restSeconds)
            else -> emptyList()
        }
    }
}
