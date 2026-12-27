package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.data.ProgressSummary
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Programme
import java.time.LocalDate

/** The two post-run routines a start choice can open (ET-69); [key] is the value handed to the post-run screen. */
enum class PostRunSession(val key: String) { FULL("full"), SHORT("short") }

/** Start-screen switches. [POST_RUN] hides the two post-run choices until ET-70's routine screen turns it on. */
object StartFeatures {
    val POST_RUN: Boolean = false
}

/** What "Today's training" holds, for its subtitle on the start chooser. Day numbers count from 1 across the plan. */
sealed interface TodaySummary {
    data class Training(val dayNumber: Int, val minutes: Int) : TodaySummary
    data object Rest : TodaySummary
    data object Done : TodaySummary
    /** No start date, or today is outside the plan: the day Progress' button would open. */
    data class Next(val dayNumber: Int) : TodaySummary
    /** The 5-week plan: its next session, or null when every session is done. */
    data class NextSession(val week: Int, val day: Int) : TodaySummary
    data object AllSessionsDone : TodaySummary
}

/** The start chooser's rules, kept free of Compose so they are unit-tested (D39). */
object StartGate {
    /**
     * A fresh open shows the chooser unless a timer or "Run whole day" is open, when the app goes straight back to it.
     * The caller keeps the answer in rememberSaveable, so rotation and a return from the background keep the screen.
     */
    fun showChooser(timerActive: Boolean): Boolean = !timerActive

    /** Today's day when a start date puts today inside the plan, else the day Progress' button opens; null without days. */
    fun today(programme: Programme, state: ProgressState, today: LocalDate): TodaySummary? {
        val number = { index: Int -> programme.days.indexOfFirst { it.index == index } + 1 }
        val dated = HomeNav.calendarToday(programme, state, today)
            ?: return HomeNav.startDay(programme, state, today)?.let { TodaySummary.Next(number(it.index)) }
        return when {
            DayProgress.isDayDone(state, dated) -> TodaySummary.Done
            dated.restDay -> TodaySummary.Rest
            else -> TodaySummary.Training(number(dated.index), dated.minutes)
        }
    }

    /** The 5-week plan's next session (week and day as the plan numbers them). */
    fun legacy(summary: ProgressSummary): TodaySummary =
        summary.nextSession?.let { TodaySummary.NextSession(it.week, it.day) } ?: TodaySummary.AllSessionsDone
}
