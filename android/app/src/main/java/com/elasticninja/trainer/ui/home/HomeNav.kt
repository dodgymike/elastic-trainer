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

/** Progress' button: start today, see today (done), or open the next day when today is outside the plan. */
enum class StartLabel { START_TODAY, SEE_TODAY, OPEN_NEXT }

/**
 * A tab change. [freshExercises]: open Exercises at its top, as a new day (not where it was last scrolled).
 * [focusDay]: move focus (and TalkBack) to the new tab's day heading; a bar tap never does (D23 part three).
 */
data class NavMove(val tab: HomeTab, val freshExercises: Boolean = false, val focusDay: Boolean = freshExercises)

/** Tab moves and day picks, kept free of Compose so they are unit-tested (D24). */
object HomeNav {
    /** Where system back goes from [tab]: Progress from the other three; null from Progress, so back leaves. */
    fun back(tab: HomeTab): HomeTab? = if (tab == HomeTab.PROGRESS) null else HomeTab.PROGRESS

    /** A bar tap keeps each tab where it was. */
    fun tabTap(tab: HomeTab) = NavMove(tab)

    /** "Log how it went" on Exercises: opens How it went with focus on its day header. */
    fun logWent() = NavMove(HomeTab.WENT, focusDay = true)

    /** Whether [tab], just shown, takes the focus a [move] asked for: only the tab the move went to. */
    fun takesDayFocus(move: NavMove?, tab: HomeTab): Boolean = move != null && move.focusDay && move.tab == tab

    /** A pending focus request survives only while its tab is the one [shown]; any other tab change drops it. */
    fun keepFocusRequest(move: NavMove?, shown: HomeTab): NavMove? = move?.takeIf { it.tab == shown }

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

    /** A real entry to [now] (a tab change), not the same tab composed again after rotation or a process restore. */
    fun entered(last: HomeTab, now: HomeTab): Boolean = last != now

    /** The day to snap to when How it went is entered from another tab ([wentDay]); null otherwise or to keep the day. */
    fun enterWent(last: HomeTab, now: HomeTab, programme: Programme, selectedIndex: Int, todayDay: Day?): Int? =
        if (now == HomeTab.WENT && entered(last, now)) wentDay(programme, selectedIndex, todayDay) else null

    /** How it went's Next: never past a dated today; free across the plan without one. Null when disabled. */
    fun wentNext(programme: Programme, dayIndex: Int, todayDay: Day?): Int? {
        val next = stepDay(programme, dayIndex, 1) ?: return null
        todayDay ?: return next
        val days = programme.days
        return next.takeIf { days.indexOfFirst { it.index == next } <= days.indexOfFirst { it.index == todayDay.index } }
    }

    /** Progress' button label: "next" when a start date puts today outside the plan, so it never claims today. */
    fun startLabel(programme: Programme, state: ProgressState, today: LocalDate): StartLabel? {
        val day = startDay(programme, state, today) ?: return null
        if (state.start != null && calendarToday(programme, state, today) == null) return StartLabel.OPEN_NEXT
        return if (DayProgress.isDayDone(state, day)) StartLabel.SEE_TODAY else StartLabel.START_TODAY
    }

    /** The day [delta] steps from [dayIndex] in programme order, across weeks; null past either end. */
    fun stepDay(programme: Programme, dayIndex: Int, delta: Int): Int? {
        val days = programme.days
        val at = days.indexOfFirst { it.index == dayIndex }
        if (at < 0) return null
        return days.getOrNull(at + delta)?.index
    }
}
