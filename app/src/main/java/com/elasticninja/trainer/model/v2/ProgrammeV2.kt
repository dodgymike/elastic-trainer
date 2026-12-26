package com.elasticninja.trainer.model.v2

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.TimerPlan
import kotlinx.serialization.Serializable

/** Home or gym variant of the designer programme; gym text falls back to home. */
@Serializable
enum class Mode { HOME, GYM }

/** The designer's week-by-week programme (v2). The 5-week v1 [com.elasticninja.trainer.model.Programme] is separate. */
@Serializable
data class Programme(
    val id: String,
    val title: String,
    val weeks: List<Week>,
    val exercises: Map<String, Exercise>,
) {
    val days: List<Day> get() = weeks.flatMap { it.days }
}

@Serializable
data class Week(val name: String, val sub: String = "", val text: String = "", val days: List<Day>)

@Serializable
data class Day(val title: String, val minutes: Int, val restDay: Boolean, val items: List<Item>)

/** One exercise on a day. [testKey] is set when this exercise feeds a test result, e.g. "wall". */
@Serializable
data class Item(val exerciseKey: String, val dose: String, val testKey: String? = null) {
    /** Test items count up; others go through DosePlanner, so rest/pack give null. */
    fun timerPlan(): TimerPlan? =
        DosePlanner.plan(exerciseKey, dose, testKeys = if (testKey != null) setOf(exerciseKey) else emptySet())
}

/** Gym fields are null where the page has none; [how] resolves them. [diagramKey] is null without a diagram. */
@Serializable
data class Exercise(
    val key: String,
    val kind: String,
    val name: String,
    val howTo: String,
    val gymName: String? = null,
    val gymHowTo: String? = null,
    val cue: String? = null,
    val gymCue: String? = null,
    val easier: String? = null,
    val logsWeight: Boolean = false,
    val diagramKey: String? = null,
)

/** The text shown for one mode. */
data class ExerciseText(val name: String, val howTo: String, val cue: String?)

/** Field by field, like the page's `gym&&x[3]||x[1]`: a missing or blank gym field uses the home one. */
fun Exercise.how(mode: Mode): ExerciseText {
    if (mode == Mode.HOME) return ExerciseText(name, howTo, cue)
    return ExerciseText(
        name = gymName?.takeIf { it.isNotBlank() } ?: name,
        howTo = gymHowTo?.takeIf { it.isNotBlank() } ?: howTo,
        cue = gymCue?.takeIf { it.isNotBlank() } ?: cue,
    )
}
