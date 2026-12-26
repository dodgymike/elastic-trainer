package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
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

    private fun timed(s: Int) = StepClock(TimerPlan.Steps(listOf(Step("Go", s, true))))
    private fun chain(vararg seconds: Int) = DayChain(seconds.mapIndexed { i, s -> ChainLink(i, "Move $i", "Tip $i", timed(s), 2_000) })
    private fun ui(core: DayChain, now: Long) = DayRunPanelModel.from(TimerState("Day", core.snapshot(now)))!!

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

    @Test fun stopAdviceTurnsTheRunOff() {
        assertFalse(DayRun.stopAdvice(ProgressState("fx"), day, null))
        assertFalse(DayRun.stopAdvice(ProgressState("fx", pain = mapOf(0 to PainEntry(area1 = 2))), day, null))
        assertTrue(DayRun.stopAdvice(ProgressState("fx", pain = mapOf(0 to PainEntry(area1 = 8))), day, null))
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

    @Test fun theButtonsMinutesAreTheRunsOwnEstimate() {
        val r = DayRun.build(programme, day, Mode.HOME, emptyMap())!!
        val parts = r.items.sumOf { it.core().snapshot(0).totalMs }
        val total = parts + DayChain.TRANSITION_MS * 2 + DayChain.REP_TRANSITION_MS
        assertEquals(total, r.core().snapshot(0).chain!!.leftMs)
        assertEquals(((total + 59_999) / 60_000).toInt(), DayRun.minutes(programme, day, Mode.HOME, emptyMap()))
    }

    @Test fun theButtonsCountAndMinutesComeFromTheRunItWouldStart() {
        val r = DayRun.build(programme, day, Mode.HOME, emptyMap())!!
        val e = DayRun.estimate(programme, day, Mode.HOME, emptyMap())!!
        assertEquals(r.items.size, e.count)
        assertEquals(DayRun.minutes(programme, day, Mode.HOME, emptyMap()), e.minutes)
        assertNull(DayRun.estimate(programme, day.copy(items = listOf(Item("cc", "1"))), Mode.HOME, emptyMap()))
    }

    @Test fun theButtonsCountLeavesOutItemsTheRunSkips() {
        // A text-only item and a count-up test sit next to runnable ones: the count names only what will run.
        val e = DayRun.estimate(programme, day, Mode.HOME, emptyMap())!!
        assertEquals(DayRun.positions(day).size, e.count)
        assertTrue(e.count < day.items.size)
        assertEquals(3, e.count)
    }

    @Test fun theEndingSaysAllSomeOrNone() {
        assertEquals(DayRunEnding.ALL, DayRunPanelModel.ending(3, 3))
        assertEquals(DayRunEnding.SOME, DayRunPanelModel.ending(3, 1))
        assertEquals(DayRunEnding.NONE, DayRunPanelModel.ending(3, 0))
    }

    @Test fun theGetReadyShowsTheNextExerciseAndTheSessionTime() {
        val core = chain(5, 3)
        val before = ui(core, 0)
        assertEquals(DayRunPrimary.START, before.primary)
        assertEquals(CloseAsk.NONE, before.closeAsk)
        core.start(0)
        core.tick(1_000)
        val u = ui(core, 1_000)
        assertEquals(DayRunPhase.READY, u.phase)
        assertEquals("Move 0", u.name)
        assertEquals(1, u.bigSeconds)
        assertNull(u.stepLabel)
        assertEquals(1, u.sessionSeconds)
        assertEquals(11, u.leftSeconds)
        assertEquals(CloseAsk.END, u.closeAsk)
        assertTrue(u.showSkip)
        assertEquals(DayRunPrimary.PAUSE, u.primary)
        assertEquals(("0:01" to "0:11"), DayRunPanelModel.sessionClocks(u))
    }

    @Test fun theTimeLeftIsSpokenInWordsWithZeroPartsDropped() {
        assertEquals(listOf(SpanUnit.MINUTES to 14, SpanUnit.SECONDS to 10), DayRunPanelModel.spokenParts(850))
        assertEquals(listOf(SpanUnit.SECONDS to 3), DayRunPanelModel.spokenParts(3))
        assertEquals(listOf(SpanUnit.MINUTES to 2), DayRunPanelModel.spokenParts(120))
        assertEquals(listOf(SpanUnit.HOURS to 1, SpanUnit.MINUTES to 2, SpanUnit.SECONDS to 5), DayRunPanelModel.spokenParts(3725))
        assertEquals(listOf(SpanUnit.HOURS to 1), DayRunPanelModel.spokenParts(3600))
        assertEquals(listOf(SpanUnit.SECONDS to 0), DayRunPanelModel.spokenParts(0))
        assertEquals(listOf(SpanUnit.SECONDS to 0), DayRunPanelModel.spokenParts(-4))
    }

    @Test fun theTimeLeftIsSpokenInWholeMinutesRoundedUpFromAMinute() {
        assertEquals(listOf(SpanUnit.MINUTES to 15), DayRunPanelModel.spokenLeftParts(850))
        assertEquals(listOf(SpanUnit.MINUTES to 14), DayRunPanelModel.spokenLeftParts(840))
        assertEquals(listOf(SpanUnit.MINUTES to 1), DayRunPanelModel.spokenLeftParts(60))
        assertEquals(listOf(SpanUnit.MINUTES to 2), DayRunPanelModel.spokenLeftParts(61))
        assertEquals(listOf(SpanUnit.SECONDS to 59), DayRunPanelModel.spokenLeftParts(59))
        assertEquals(listOf(SpanUnit.HOURS to 1), DayRunPanelModel.spokenLeftParts(3541))
        assertEquals(listOf(SpanUnit.HOURS to 1, SpanUnit.MINUTES to 3), DayRunPanelModel.spokenLeftParts(3725))
        assertEquals(listOf(SpanUnit.SECONDS to 0), DayRunPanelModel.spokenLeftParts(0))
    }

    @Test fun pausedOffersRestartAndResume() {
        val core = chain(5, 3)
        core.start(0)
        core.tick(3_000)
        core.stop(3_000)
        val u = ui(core, 3_000)
        assertTrue(u.paused)
        assertTrue(u.showRestart)
        assertEquals(DayRunPrimary.RESUME, u.primary)
        assertEquals(DayRunPhase.EXERCISE, u.phase)
    }

    @Test fun theLiveRegionChangesOncePerExerciseAndAtTheEnd() {
        val core = chain(5, 3, 2)
        core.start(0)
        val seen = mutableListOf<DayRunAnnounce>()
        var t = 0L
        while (t <= 20_000) {
            core.tick(t)
            val a = ui(core, t).announce
            if (seen.lastOrNull() != a) seen += a
            t += 100
        }
        assertEquals(
            listOf(
                DayRunAnnounce(DayRunPhase.EXERCISE, 1, 3, "Move 0", 0),
                DayRunAnnounce(DayRunPhase.EXERCISE, 2, 3, "Move 1", 0),
                DayRunAnnounce(DayRunPhase.EXERCISE, 3, 3, "Move 2", 0),
                DayRunAnnounce(DayRunPhase.DONE, 3, 3, "", 3),
            ),
            seen,
        )
    }

    @Test fun theEndSaysHowManyWereDoneWithTheTotalTime() {
        val all = chain(1, 1)
        all.start(0)
        for (t in 100L..10_000L step 100) all.tick(t)
        val a = ui(all, 10_000)
        assertEquals(DayRunPhase.DONE, a.phase)
        assertEquals(DayRunEnding.ALL, a.ending)
        assertEquals(DayRunPrimary.CLOSE, a.primary)
        assertEquals(6, a.bigSeconds) // the whole session: 2 + 1 + 2 + 1 s
        assertFalse(a.showSkip)
        assertFalse(a.showRestart)
        assertEquals(CloseAsk.NONE, a.closeAsk)

        val some = chain(1, 1)
        some.start(0)
        some.skip(100)
        for (t in 200L..10_000L step 100) some.tick(t)
        assertEquals(DayRunEnding.SOME, ui(some, 10_000).ending)
        assertEquals(1, ui(some, 10_000).ticked)

        val none = chain(1)
        none.start(0)
        none.skip(100)
        assertEquals(DayRunEnding.NONE, ui(none, 100).ending)
    }

    @Test fun aSingleCardHasNoDayRunModel() {
        assertNull(DayRunPanelModel.from(TimerState("T", timed(5).snapshot(0))))
    }

    @Test fun theVoiceNamesTheFirstNextAndSkipped() {
        assertEquals("First: Move A. Get ready.", SpeechScript.nextExerciseLine("Move A", first = true))
        assertEquals("Next: Move B. Get ready.", SpeechScript.nextExerciseLine(" Move B ", first = false))
        assertEquals("Next: exercise. Get ready.", SpeechScript.nextExerciseLine("", first = false))
        assertEquals("Skipped. Next: Move C.", SpeechScript.skippedNextLine("Move C"))
    }
}
