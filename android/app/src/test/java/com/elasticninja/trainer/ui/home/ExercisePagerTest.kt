package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.ui.components.TimerItemRef
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only (D9). */
class ExercisePagerTest {
    private val exercises = listOf(
        Exercise("aa", "k", "Move A", "how A"),
        Exercise("bb", "k", "Move B", "how B"),
        Exercise("cc", "k", "Move C", "how C"),
        Exercise("tt", "test", "Test T", "how T"),
    ).associateBy { it.key }
    private val day = Day(0, "Demo day", 20, false, listOf(
        Item("aa", "4 min"), Item("cc", "1"), Item("bb", "3 × 10"), Item("tt", "Up to 2 min", resultKey = "t1"), Item("cc", "4 × 30 sec"),
    ))
    private val programme = Programme(id = "fx", title = "Fixture", weeks = listOf(Week("W", days = listOf(day))), exercises = exercises)

    @Test fun onePagePerItemThenTheSummaryWithUniqueKeys() {
        val pages = ExercisePager.pages(3, listOf(0, 1, 2))
        assertEquals(listOf("item-3-0", "item-3-1", "item-3-2", "summary-3"), pages.map { it.key })
        assertEquals(ExercisePage.Summary(3), pages[ExercisePager.summaryPage(3)])
        assertEquals(listOf(ExercisePage.Summary(3)), ExercisePager.pages(3, emptyList()))
    }

    @Test fun pagesAndPositionsMapBothWays() {
        val positions = listOf(0, 1, 2, 3)
        assertEquals(2, ExercisePager.positionAt(positions, 2))
        assertNull(ExercisePager.positionAt(positions, 4)) // the summary
        assertEquals(3, ExercisePager.pageOf(positions, 3))
        assertNull(ExercisePager.pageOf(positions, 9))
    }

    @Test fun opensAtTheFirstUntickedOrTheSummaryWhenAllAreTicked() {
        assertEquals(0, ExercisePager.firstUnticked(listOf(false, false)))
        assertEquals(2, ExercisePager.firstUnticked(listOf(true, true, false, true)))
        assertEquals(3, ExercisePager.firstUnticked(listOf(true, true, true)))
        assertEquals(0, ExercisePager.firstUnticked(emptyList()))
    }

    @Test fun aRememberedPageWinsAndIsClampedToTheDay() {
        val ticked = listOf(true, false, false)
        assertEquals(1, ExercisePager.start(null, ticked))
        assertEquals(0, ExercisePager.start(0, ticked))
        assertEquals(3, ExercisePager.start(7, ticked))
        assertEquals(0, ExercisePager.start(-2, ticked))
    }

    @Test fun afterATimerFinishesItGoesToTheNextUntickedThenWrapsThenTheSummary() {
        assertEquals(2, ExercisePager.advanceTarget(listOf(false, false, false), 1)) // the finished one counts as ticked
        assertEquals(3, ExercisePager.advanceTarget(listOf(false, true, true, false), 0))
        assertEquals(0, ExercisePager.advanceTarget(listOf(false, true, true), 2)) // wraps to an earlier one
        assertEquals(3, ExercisePager.advanceTarget(listOf(true, true, false), 2)) // all ticked: the summary
    }

    @Test fun aDayRunIsFollowedByItsPositionThenTheSummary() {
        val positions = listOf(0, 1, 2, 3, 4)
        assertEquals(2, ExercisePager.followRun(positions, 2, finished = false))
        assertEquals(5, ExercisePager.followRun(positions, 4, finished = true))
        assertNull(ExercisePager.followRun(positions, 7, finished = false))
    }

    @Test fun countsDoneLeftAndMinutesFromTheUntickedOnly() {
        val ms = listOf(60_000L, 0L, 90_000L, 30_000L)
        assertEquals(PagerCounts(done = 0, left = 4, total = 4, minutesLeft = 3), ExercisePager.counts(listOf(false, false, false, false), ms))
        assertEquals(PagerCounts(done = 2, left = 2, total = 4, minutesLeft = 1), ExercisePager.counts(listOf(true, false, true, false), ms))
        assertEquals(PagerCounts(4, 0, 4, 0), ExercisePager.counts(listOf(true, true, true, true), ms))
        assertEquals(PagerCounts(0, 0, 0, 0), ExercisePager.counts(emptyList(), emptyList()))
    }

    @Test fun minutesToGoMatchTheRunWholeDayButtonWithNothingTicked() {
        val ms = ExercisePager.itemMs(programme, day, Mode.HOME, emptyMap())
        assertEquals(day.items.size, ms.size)
        assertEquals(0L, ms[1]) // text-only
        assertEquals(0L, ms[3]) // a count-up test is not in the run, so it counts 0
        assertTrue(ms[0] > 240_000L) // 4 min plus its get-ready
        for (mode in Mode.entries) {
            val all = ExercisePager.counts(List(day.items.size) { false }, ExercisePager.itemMs(programme, day, mode, emptyMap()))
            assertEquals(DayRun.minutes(programme, day, mode, emptyMap()), all.minutesLeft)
        }
    }

    @Test fun advancesOnlyForANewRunOnThisDayWhileItsPageIsStillShown() {
        val positions = listOf(0, 1, 2, 3)
        val ticked = listOf(false, true, false, false)
        fun go(tag: String? = "t", handled: String? = null, item: TimerItemRef? = TimerItemRef("p", 5, 1), day: Int = 5, page: Int = 1) =
            ExercisePager.advanceAfterTimer(tag, handled, item, day, positions, ticked, page)
        assertEquals(2, go())
        assertNull(go(tag = null))
        assertNull(go(handled = "t")) // once per run
        assertNull(go(item = null)) // no run
        assertNull(go(item = TimerItemRef("p", 5, null))) // a whole-day run: followRun handles it
        assertNull(go(day = 6)) // the timer was for another day
        assertNull(go(item = TimerItemRef("p", 5, 9))) // no such item
        assertNull(go(page = 3)) // the user moved on: stay put
    }

    @Test fun anAutoAdvanceClosesOnlyThatFinishedTimer() {
        assertTrue(ExercisePager.closeAfterAdvance("t", shownTag = "t", shownFinished = true))
        assertFalse(ExercisePager.closeAfterAdvance("t", shownTag = "t", shownFinished = false)) // started again
        assertFalse(ExercisePager.closeAfterAdvance("t", shownTag = "other", shownFinished = true)) // a newer timer
        assertFalse(ExercisePager.closeAfterAdvance("t", shownTag = null, shownFinished = false)) // already closed
    }

    @Test fun theButtonSaysAgainOnceARunItemIsTicked() {
        assertFalse(ExercisePager.runAgain(listOf(0, 2), listOf(false, true, false)))
        assertTrue(ExercisePager.runAgain(listOf(0, 2), listOf(false, false, true)))
        assertFalse(ExercisePager.runAgain(emptyList(), listOf(true)))
    }
}
