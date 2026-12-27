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
    val tests: List<ResultTest> = emptyList(),
    /** Exercise key -> results key, e.g. "tw" -> "wall". */
    val testFeeds: Map<String, String> = emptyMap(),
    /** Week index -> results column. */
    val testColumns: Map<Int, Int> = emptyMap(),
    val ownAchievements: List<String> = emptyList(),
) {
    val days: List<Day> get() = weeks.flatMap { it.days }
}

/** A recorded test (results key, e.g. "wall"), with its display name, body area and unit. */
@Serializable
data class ResultTest(val key: String, val name: String, val area: String, val unit: String)

@Serializable
data class Week(val name: String, val sub: String = "", val text: String = "", val days: List<Day>)

/** [index] is the 0-based position across the programme (week * 7 + day), used for progress keys. */
@Serializable
data class Day(val index: Int, val title: String, val minutes: Int, val restDay: Boolean, val items: List<Item>)

/** One exercise on a day. [resultKey] is the results key this item feeds (e.g. "wall"), or null. */
@Serializable
data class Item(val exerciseKey: String, val dose: String, val resultKey: String? = null) {
    /**
     * Result-feeding items count up; others go through DosePlanner, so rest/pack give null.
     * Note: a CountUp's `testKey` is the EXERCISE key ("tw"/"tb"/"tc"), not [resultKey].
     */
    fun timerPlan(): TimerPlan? =
        DosePlanner.plan(exerciseKey, dose, testKeys = if (resultKey != null) setOf(exerciseKey) else emptySet())
}

/**
 * Gym fields are null where the page has none; [how] resolves them. [diagramKey] is null without a diagram.
 * [equipment] and [why] ("why it helps riding") are set by the built-in post-run routine only.
 */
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
    val equipment: String? = null,
    val why: String? = null,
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
