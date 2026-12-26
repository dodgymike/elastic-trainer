package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.how
import java.util.Locale

/** The card's action button: none (no plan, e.g. rest), the page's "Start timer", or our spoken rep count (D9). */
enum class CardAction { NONE, START_TIMER, COUNT_REPS }

/** What one exercise card shows below its tick row, for [mode]. Pure, so the page's rules are unit-tested. */
data class CardDetails(
    val cue: String?,
    val howTo: String,
    /** The easier option with its first letter lower-cased, as the page shows it after "Easier:"; null if none. */
    val easier: String?,
    /** The weight/reps box: only for moves that log weights. */
    val weightBox: Boolean,
    /** The value logged on this day for this move and place ("" if none). */
    val weight: String,
    /** The most recent earlier value for the same move and place, or null. */
    val lastTime: String?,
    val action: CardAction,
) {
    /** The page always has the "How to" sheet; we hide it only when it would be empty. */
    val hasSheet: Boolean get() = howTo.isNotBlank() || easier != null || weightBox
}

object DayCardRules {
    fun details(state: ProgressState, day: Day, item: Item, exercise: Exercise, mode: Mode): CardDetails {
        val text = exercise.how(mode)
        return CardDetails(
            cue = text.cue?.takeIf { it.isNotBlank() },
            howTo = text.howTo,
            easier = easier(exercise.easier),
            weightBox = exercise.logsWeight,
            weight = if (exercise.logsWeight) DayProgress.weightOn(state, day, mode, exercise.key) else "",
            lastTime = DayProgress.lastTime(state, day, mode, exercise)?.takeIf { it.isNotEmpty() },
            action = action(item),
        )
    }

    fun action(item: Item): CardAction = when (item.timerPlan()) {
        null -> CardAction.NONE
        is TimerPlan.Reps -> CardAction.COUNT_REPS
        else -> CardAction.START_TIMER
    }

    /** Like the page: `x[5].charAt(0).toLowerCase() + x[5].slice(1)`, hidden when missing or blank. */
    fun easier(raw: String?): String? =
        raw?.takeIf { it.isNotBlank() }?.replaceFirstChar { it.lowercase(Locale.ROOT) }
}
