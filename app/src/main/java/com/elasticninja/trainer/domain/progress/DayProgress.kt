package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** The designer page's day progress rules, ported as-is (D11). Pure: "today" is always a parameter. */
object DayProgress {
    /** Days of a week that count towards "week done": the first six, so the rest day never blocks it. */
    const val WEEK_DONE_DAYS = 6
    /** The page's maxlength on the weight/reps field. */
    const val MAX_WEIGHT_CHARS = 40

    fun isTicked(state: ProgressState, day: Day, position: Int): Boolean =
        position in state.ticks[day.index].orEmpty()

    /**
     * Ticks or unticks one item. Ticking the last item marks the day done; unticking a full sheet
     * un-marks it. A day marked done by hand with gaps stays done when an item is unticked.
     */
    fun setTick(state: ProgressState, day: Day, position: Int, ticked: Boolean): ProgressState {
        if (position !in day.items.indices) return state
        val before = state.ticks[day.index].orEmpty()
        val wasFull = isFull(day, before)
        val after = if (ticked) before + position else before - position
        val done = when {
            isFull(day, after) -> state.done + day.index
            wasFull -> state.done - day.index
            else -> state.done
        }
        return state.copy(ticks = state.ticks + (day.index to after), done = done)
    }

    /** The page's only "done" truth is the done flag; a full tick sheet sets it, and "Mark as not done" clears it. */
    fun isDayDone(state: ProgressState, day: Day): Boolean = day.index in state.done

    /** The "Mark day as done" / "Mark as not done" button: toggles the flag and leaves ticks alone. */
    fun toggleDayDone(state: ProgressState, day: Day): ProgressState =
        if (isDayDone(state, day)) state.copy(done = state.done - day.index) else state.copy(done = state.done + day.index)

    /** The first day not done, or the last day when all are done; null for a programme with no days. */
    fun firstOpen(programme: Programme, state: ProgressState): Day? {
        val days = programme.days
        return days.firstOrNull { !isDayDone(state, it) } ?: days.lastOrNull()
    }

    /**
     * On launch: the day matching today's offset from the start date when inside the programme, else [firstOpen].
     * [today] is the device-local date (LocalDate.now(ZoneId.systemDefault())), as on the page.
     */
    fun openStart(programme: Programme, state: ProgressState, today: LocalDate): Day? {
        val start = state.start ?: return firstOpen(programme, state)
        val k = ChronoUnit.DAYS.between(start, today)
        val days = programme.days
        return if (k >= 0 && k < days.size) days[k.toInt()] else firstOpen(programme, state)
    }

    /** Tapping a week opens its first day not done, or its first day when the whole week is done. */
    fun weekTap(week: Week, state: ProgressState): Day? =
        week.days.firstOrNull { !isDayDone(state, it) } ?: week.days.firstOrNull()

    /** The "N" of "N of 28": done days across the programme. */
    fun completedCount(programme: Programme, state: ProgressState): Int = programme.days.count { isDayDone(state, it) }

    fun totalDays(programme: Programme): Int = programme.days.size

    fun allDone(programme: Programme, state: ProgressState): Boolean =
        completedCount(programme, state) == totalDays(programme)

    /** A week's sessions are done when its first six days are; the rest day is ignored either way. */
    fun weekDone(week: Week, state: ProgressState): Boolean =
        week.days.size >= WEEK_DONE_DAYS && week.days.take(WEEK_DONE_DAYS).all { isDayDone(state, it) }

    /** The calendar date of a day, or null without a start date. Compare it with the device-local date, as on the page. */
    fun dateOf(state: ProgressState, day: Day): LocalDate? = state.start?.plusDays(day.index.toLong())

    /** "Ready to ride from": the day after the programme ends (start + 28). Null without a start date. */
    fun readyToRideFrom(programme: Programme, state: ProgressState): LocalDate? =
        state.start?.plusDays(totalDays(programme).toLong())

    /** Records the weight/reps text for a move on a day, per place (blank is stored, like the page). */
    fun logWeight(state: ProgressState, day: Day, mode: Mode, exerciseKey: String, value: String): ProgressState {
        val key = ProgressState.weightKey(mode, exerciseKey)
        val log = state.weights[day.index].orEmpty() + (key to value.take(MAX_WEIGHT_CHARS))
        return state.copy(weights = state.weights + (day.index to log))
    }

    /** Like [logWeight], but only for moves that log weights (the page shows the field only for those). */
    fun logWeight(state: ProgressState, day: Day, mode: Mode, exercise: Exercise, value: String): ProgressState =
        if (exercise.logsWeight) logWeight(state, day, mode, exercise.key, value) else state

    fun weightOn(state: ProgressState, day: Day, mode: Mode, exerciseKey: String): String =
        state.weights[day.index]?.get(ProgressState.weightKey(mode, exerciseKey)).orEmpty()

    /** "Last time": the most recent non-blank value for the move and place on a day before [day], or null. */
    fun lastTime(state: ProgressState, day: Day, mode: Mode, exerciseKey: String): String? {
        val key = ProgressState.weightKey(mode, exerciseKey)
        for (i in day.index - 1 downTo 0) {
            val v = state.weights[i]?.get(key)
            if (!v.isNullOrEmpty()) return v
        }
        return null
    }

    /** Like [lastTime], but null unless the move logs weights, matching the page. */
    fun lastTime(state: ProgressState, day: Day, mode: Mode, exercise: Exercise): String? =
        if (exercise.logsWeight) lastTime(state, day, mode, exercise.key) else null

    private fun isFull(day: Day, ticked: Set<Int>): Boolean = day.items.indices.all { it in ticked }
}
