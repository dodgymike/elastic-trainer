package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.timer.DayChain
import com.elasticninja.trainer.ui.components.TimerItemRef

/** One page of the Exercises pager: a day item's card, or the summary after the last one (D25). */
sealed interface ExercisePage {
    val key: String

    data class Card(val dayIndex: Int, val position: Int) : ExercisePage { override val key = "item-$dayIndex-$position" }
    data class Summary(val dayIndex: Int) : ExercisePage { override val key = "summary-$dayIndex" }
}

/** The indicator's figures: [done] and [left] of [total] items, and the estimate for the unticked ones. */
data class PagerCounts(val done: Int, val left: Int, val total: Int, val minutesLeft: Int)

/**
 * The Exercises pager (ET-54, D25), kept free of Compose so it is unit-tested: pages, where to start, the counts and
 * time left, where to go after a single timer finishes, and the page a whole-day run is on.
 */
object ExercisePager {
    /** The day's items in order, one page each, then the summary. */
    fun pages(dayIndex: Int, positions: List<Int>): List<ExercisePage> =
        positions.map { ExercisePage.Card(dayIndex, it) } + ExercisePage.Summary(dayIndex)

    fun summaryPage(itemCount: Int): Int = itemCount

    /** The item position on [page], or null for the summary (or out of range). */
    fun positionAt(positions: List<Int>, page: Int): Int? = positions.getOrNull(page)

    /** The page showing item [position], or null when the day has no such item. */
    fun pageOf(positions: List<Int>, position: Int): Int? = positions.indexOf(position).takeIf { it >= 0 }

    /** The first unticked item's page; the summary when every item is ticked. */
    fun firstUnticked(ticked: List<Boolean>): Int = ticked.indexOfFirst { !it }.takeIf { it >= 0 } ?: summaryPage(ticked.size)

    /** The page to open on: a remembered [saved] page (clamped), else the first unticked one. */
    fun start(saved: Int?, ticked: List<Boolean>): Int =
        saved?.coerceIn(0, summaryPage(ticked.size)) ?: firstUnticked(ticked)

    /**
     * After a single timer ticks the item on [finishedPage]: the next unticked item after it, else the first unticked
     * one before it, else the summary. [finishedPage] counts as ticked even if the new state has not arrived yet.
     */
    fun advanceTarget(ticked: List<Boolean>, finishedPage: Int): Int {
        val t = ticked.mapIndexed { i, v -> v || i == finishedPage }
        val after = (finishedPage + 1 until t.size).firstOrNull { !t[it] }
        return after ?: firstUnticked(t)
    }

    /** The page a whole-day run is on: its current exercise, or the summary once the run is [finished]. */
    fun followRun(positions: List<Int>, runPosition: Int, finished: Boolean): Int? =
        if (finished) summaryPage(positions.size) else pageOf(positions, runPosition)

    /** Done and left over every item, and the unticked items' estimates ([itemMs], by page) in whole minutes, rounded up. */
    fun counts(ticked: List<Boolean>, itemMs: List<Long>): PagerCounts {
        val done = ticked.count { it }
        val ms = ticked.indices.filter { !ticked[it] }.sumOf { itemMs.getOrNull(it) ?: 0L }
        return PagerCounts(done, ticked.size - done, ticked.size, ((ms + 59_999) / 60_000).toInt())
    }

    /**
     * Each item's estimate in ms, the day run's figures (D22): a get-ready plus the timer's own length for the items a
     * day run takes; count-up tests, rest, pack and text-only items 0, so the total matches Run whole day.
     */
    fun itemMs(programme: Programme, day: Day, mode: Mode, overrides: Map<String, TimingOverride>): List<Long> {
        val run = DayRun.positions(day).toSet()
        return day.items.indices.map { i ->
            if (i !in run) 0L
            else TimerStarts.build(programme, day, i, mode, overrides)?.let { r ->
                val ready = if (r.plan is TimerPlan.Reps) DayChain.REP_TRANSITION_MS else DayChain.TRANSITION_MS
                ready + r.core().snapshot(0).totalMs.coerceAtLeast(0)
            } ?: 0L
        }
    }

    /**
     * Where to go after a single card's timer ticked its item, or null to stay: only for a run not [handled] yet, on
     * this [day], for an item on it, and only while [currentPage] is still that item's page (D25).
     */
    fun advanceAfterTimer(
        tag: String?, handled: String?, timerItem: TimerItemRef?, day: Int, positions: List<Int>, ticked: List<Boolean>,
        currentPage: Int,
    ): Int? {
        if (tag == null || tag == handled || timerItem == null) return null
        // Single cards only: a whole-day run (null position) is followed by followRun instead.
        val p = timerItem.position ?: return null
        if (timerItem.dayIndex != day) return null
        val page = pageOf(positions, p) ?: return null
        if (page != currentPage) return null
        return advanceTarget(ticked, page)
    }

    /**
     * After an auto-advance, close the finished card timer [tag] if its panel is still the one shown ([shownTag],
     * [shownFinished]), so the only filled button left belongs to the page shown (D25). The tick stays.
     */
    fun closeAfterAdvance(tag: String, shownTag: String?, shownFinished: Boolean): Boolean = shownTag == tag && shownFinished

    /** True once any item a day run takes is ticked: the button then says the run starts again from the first. */
    fun runAgain(runPositions: List<Int>, ticked: List<Boolean>): Boolean = runPositions.any { ticked.getOrNull(it) == true }
}
