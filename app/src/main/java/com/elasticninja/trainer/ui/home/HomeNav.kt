package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** The v2 home's four screens, in bar order (D24). [extra] is the debug preview's `--es tab` value. */
enum class HomeTab(val extra: String) {
    PROGRESS("progress"), EXERCISES("exercises"), WENT("went"), SETTINGS("settings");

    companion object {
        /** The tab for a preview extra or a saved name ("today" is the old extra); Progress when unknown. */
        fun from(value: String?): HomeTab =
            if (value == "today") EXERCISES else entries.firstOrNull { it.extra == value || it.name == value } ?: PROGRESS
    }
}

/** A tab change. [freshExercises]: open Exercises at its top, as a new day (not where it was last scrolled). */
data class NavMove(val tab: HomeTab, val freshExercises: Boolean = false)

/** Tab moves and day picks, kept free of Compose so they are unit-tested (D24). */
object HomeNav {
    /** Where system back goes from [tab]: Progress from the other three; null from Progress, so back leaves. */
    fun back(tab: HomeTab): HomeTab? = if (tab == HomeTab.PROGRESS) null else HomeTab.PROGRESS

    /** A bar tap keeps each tab where it was. */
    fun tabTap(tab: HomeTab) = NavMove(tab)

    /** A trail-map day tap selects that day and opens Exercises at its top. */
    fun trailTap(dayIndex: Int, selectDay: (Int) -> Unit): NavMove {
        selectDay(dayIndex)
        return NavMove(HomeTab.EXERCISES, freshExercises = true)
    }

    /** Progress' "Start today's exercises": selects [startDay] and opens Exercises at its top; null without a day. */
    fun openToday(programme: Programme, state: ProgressState, today: LocalDate, selectDay: (Int) -> Unit): NavMove? {
        val day = startDay(programme, state, today) ?: return null
        return trailTap(day.index, selectDay)
    }

    /** The day Progress' button opens: today's day, or the first not done without a start date (as at launch). */
    fun startDay(programme: Programme, state: ProgressState, today: LocalDate): Day? = DayProgress.openStart(programme, state, today)

    /** The day dated [today]; null without a start date or outside the plan. */
    fun calendarToday(programme: Programme, state: ProgressState, today: LocalDate): Day? {
        val start = state.start ?: return null
        return programme.days.getOrNull(ChronoUnit.DAYS.between(start, today).toInt().takeIf { it >= 0 } ?: return null)
    }

    /** How it went never opens on a day after today: the day to snap to, or null to keep [selectedIndex]. */
    fun wentDay(programme: Programme, selectedIndex: Int, todayDay: Day?): Int? {
        todayDay ?: return null
        val days = programme.days
        val at = days.indexOfFirst { it.index == selectedIndex }
        val now = days.indexOfFirst { it.index == todayDay.index }
        return if (at > now && now >= 0) todayDay.index else null
    }

    /** The day [delta] steps from [dayIndex] in programme order, across weeks; null past either end. */
    fun stepDay(programme: Programme, dayIndex: Int, delta: Int): Int? {
        val days = programme.days
        val at = days.indexOfFirst { it.index == dayIndex }
        if (at < 0) return null
        return days.getOrNull(at + delta)?.index
    }
}

/**
 * The Exercises list's rows in order. Scroll targets ("Show me") are looked up here, never hard-coded, so adding a
 * row cannot send the scroll to the wrong place (D24). Room for the timer panel is the list's bottom padding.
 */
sealed interface ExercisesRow {
    val key: String

    data object Weeks : ExercisesRow { override val key = "weeks" }
    data object SheetTop : ExercisesRow { override val key = "sheet-top" }
    data class Card(val dayIndex: Int, val position: Int) : ExercisesRow { override val key = "item-$dayIndex-$position" }
    data object SheetBottom : ExercisesRow { override val key = "sheet-bottom" }

    companion object {
        fun list(dayIndex: Int, positions: List<Int>): List<ExercisesRow> =
            listOf(Weeks, SheetTop) + positions.map { Card(dayIndex, it) } + listOf(SheetBottom)

        /** The row holding the day's advice banner (the day head's sheet). */
        fun adviceIndex(rows: List<ExercisesRow>): Int = rows.indexOf(SheetTop)
    }
}
