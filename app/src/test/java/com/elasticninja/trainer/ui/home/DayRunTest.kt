package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.timer.ChainInfo
import com.elasticninja.trainer.timer.ChainLink
import com.elasticninja.trainer.timer.DayChain
import com.elasticninja.trainer.timer.StepClock
import com.elasticninja.trainer.timer.TimerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only (D9). */
class DayRunTest {
    private val exercises = listOf(
        Exercise("aa", "k", "Move A", "how A", cue = "Tip A", gymName = "Gym A", gymCue = "Gym tip A"),
        Exercise("bb", "k", "Move B", "how B"),
        Exercise("cc", "k", "Move C", "how C"),
        Exercise("tt", "test", "Test T", "how T"),
    ).associateBy { it.key }
    private val day = Day(0, "Demo day", 20, false, listOf(
        Item("aa", "4 min"), Item("cc", "1"), Item("bb", "3 × 10"), Item("tt", "Up to 2 min", resultKey = "t1"), Item("cc", "4 × 30 sec"),
    ))
    private val programme = Programme(id = "fx", title = "Fixture", weeks = listOf(Week("W", days = listOf(day))), exercises = exercises)

    @Test fun takesTimedAndRepItemsInOrderAndLeavesOutTextItemsAndTests() {
        assertTrue(day.items[3].timerPlan() is TimerPlan.CountUp)
        assertNull(day.items[1].timerPlan())
        assertEquals(listOf(0, 2, 4), DayRun.positions(day))
    }

    @Test fun theButtonHidesForADoneDayOrADayWithNothingToRun() {
        assertTrue(DayRun.shows(day, dayDone = false))
        assertFalse(DayRun.shows(day, dayDone = true))
        assertFalse(DayRun.shows(day.copy(items = listOf(Item("cc", "1"))), dayDone = false))
    }

    @Test fun buildsEachExerciseAsItsCardWouldWithTheModesNameAndTip() {
        val r = DayRun.build(programme, day, Mode.GYM, emptyMap())!!
        assertEquals(listOf(0, 2, 4), r.positions)
        assertEquals(listOf("Gym A", "Move B", "Move C"), r.items.map { it.title })
        assertEquals(listOf("Gym tip A", null, null), r.tips)
        assertEquals("day0.item2", r.items[1].groupId)
        val s = r.core().snapshot(0)
        assertEquals(3, s.chain!!.count)
        assertEquals("Gym A", s.chain!!.name)
        assertEquals("Gym tip A", s.chain!!.tip)
    }

    @Test fun repExercisesGetTheShortGetReady() {
        val r = DayRun.build(programme, day, Mode.HOME, emptyMap())!!
        val core = r.core()
        // Whole-day estimate: three get-readies (10 + 5 + 10 s) plus each exercise's own length.
        val parts = r.items.sumOf { it.core().snapshot(0).totalMs }
        assertEquals(parts + DayChain.TRANSITION_MS * 2 + DayChain.REP_TRANSITION_MS, core.snapshot(0).chain!!.leftMs)
    }

    @Test fun overallRoundsTimeLeftUpAndCountsFromOne() {
        val c = ChainInfo(index = 1, count = 6, position = 3, name = "X", tip = null, transition = false,
            elapsedMs = 61_900, leftMs = 120_001, finishedPositions = listOf(0))
        assertEquals(DayRun.Overall(2, 6, 61, 121, 1), DayRun.overall(c))
    }

    @Test fun thePanelSkipsTheExerciseAndAsksBeforeEndingTheRun() {
        val core = DayChain(listOf(ChainLink(0, "A", null, StepClock(TimerPlan.Steps(listOf(Step("Go", 5, true)))), 2_000)))
        val before = TimerPanelModel.from(TimerState("Day", core.snapshot(0)))
        assertTrue(before.dayRun)
        assertEquals(CloseAsk.NONE, before.closeAsk)
        core.start(0)
        core.tick(1_000)
        val ui = TimerPanelModel.from(TimerState("Day", core.snapshot(1_000)))
        assertTrue(ui.showSkip) // a timed exercise skips too in a day run
        assertEquals(CloseAsk.END, ui.closeAsk) // during a get-ready, once the run has time on it
        core.stop(1_000)
        assertEquals(PrimaryAction.RESUME, TimerPanelModel.from(TimerState("Day", core.snapshot(1_000))).primary)
    }

    @Test fun theVoiceNamesTheFirstAndNextExercise() {
        assertEquals("First: Move A. Get ready.", SpeechScript.nextExerciseLine("Move A", first = true))
        assertEquals("Next: Move B. Get ready.", SpeechScript.nextExerciseLine(" Move B ", first = false))
        assertEquals("Next: exercise. Get ready.", SpeechScript.nextExerciseLine("", first = false))
    }
}
