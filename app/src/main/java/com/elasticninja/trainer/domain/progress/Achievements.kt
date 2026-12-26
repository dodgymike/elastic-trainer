package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.model.v2.Programme

/** An automatic achievement. [id] is stable and generic; display text comes from the asset or string resources. */
data class AutoAchievement(val id: String, val unlocked: Boolean)

/** The designer page's achievement rules, ported as-is (D11). Pure. */
object Achievements {
    const val FIRST_DAY = "first-day"
    const val ALL_DAYS = "all-days"
    /** The page's maxlength on the "add your own" field; it has no cap on how many. */
    const val MAX_CUSTOM_CHARS = 80

    /** "week-1" for the first week. */
    fun weekId(weekIndex: Int): String = "week-${weekIndex + 1}"

    /** First day done, each week's sessions done (rest day ignored), then every day done. Six for a four-week programme. */
    fun autoAchievements(programme: Programme, state: ProgressState): List<AutoAchievement> =
        listOf(AutoAchievement(FIRST_DAY, DayProgress.completedCount(programme, state) > 0)) +
            programme.weeks.mapIndexed { i, w -> AutoAchievement(weekId(i), DayProgress.weekDone(w, state)) } +
            AutoAchievement(ALL_DAYS, DayProgress.totalDays(programme) > 0 && DayProgress.allDone(programme, state))

    fun isOwnTicked(state: ProgressState, index: Int): Boolean = index in state.own

    /** The owner-ticked list: sets one entry of programme.ownAchievements; out-of-range indexes are ignored. */
    fun setOwn(state: ProgressState, programme: Programme, index: Int, on: Boolean): ProgressState {
        if (index !in programme.ownAchievements.indices) return state
        return state.copy(own = if (on) state.own + index else state.own - index)
    }

    fun toggleOwn(state: ProgressState, programme: Programme, index: Int): ProgressState =
        setOwn(state, programme, index, !isOwnTicked(state, index))

    /** Adds an unticked entry: the field keeps the first 80 characters, then trims; blank adds nothing. */
    fun addCustom(state: ProgressState, raw: String): ProgressState {
        val text = raw.take(MAX_CUSTOM_CHARS).trim()
        return if (text.isEmpty()) state else state.copy(custom = state.custom + CustomAchievement(text))
    }

    fun setCustom(state: ProgressState, index: Int, on: Boolean): ProgressState {
        if (index !in state.custom.indices) return state
        return state.copy(custom = state.custom.mapIndexed { i, c -> if (i == index) c.copy(on = on) else c })
    }

    fun toggleCustom(state: ProgressState, index: Int): ProgressState =
        state.custom.getOrNull(index)?.let { setCustom(state, index, !it.on) } ?: state

    /** Puts a removed goal back at [index] (clamped), for Undo. */
    fun restoreCustom(state: ProgressState, index: Int, goal: CustomAchievement): ProgressState =
        state.copy(custom = state.custom.toMutableList().also { it.add(index.coerceIn(0, it.size), goal) })

    fun removeCustom(state: ProgressState, index: Int): ProgressState {
        if (index !in state.custom.indices) return state
        return state.copy(custom = state.custom.filterIndexed { i, _ -> i != index })
    }
}
