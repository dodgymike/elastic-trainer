package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.timer.EngineCore
import com.elasticninja.trainer.timer.StepClock
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented fixtures only (D9). */
class TimerPanelModelTest {
    private val programme = Programme(
        id = "fx-plan", title = "Fixture",
        weeks = listOf(Week("W", days = listOf(
            Day(4, "D", 10, false, listOf(
                Item("aa", "4 × 30 sec"), Item("bb", "3 × 10"), Item("rest", "1 day"), Item("tw", "Up to 2 min", resultKey = "wall"),
                Item("cc", "2 × 8 each leg"),
            )),
        ))),
        exercises = mapOf(
            "aa" to Exercise("aa", "k", "Home A", "h", gymName = "Gym A"),
            "bb" to Exercise("bb", "k", "Home B", "h"),
            "tw" to Exercise("tw", "k", "Home T", "h"),
        ),
    )
    private val day = programme.weeks[0].days[0]
    private fun ui(core: TimerCore, now: Long, title: String = "T") = TimerPanelModel.from(TimerState(title, core.snapshot(now)))

    // --- start requests ---

    @Test fun timedItemRunsTheDesignerTimerFiledUnderTheProgramme() {
        val r = TimerStarts.build(programme, day, 0, Mode.GYM, mapOf("fx-plan:aa" to TimingOverride(1.0, 5)))!!
        assertEquals("Gym A", r.title)
        assertEquals("fx-plan", r.programmeId)
        assertNull(r.exercise)
        assertTrue(r.overrides.isEmpty())
        assertTrue(r.core() is StepClock)
        assertEquals(DosePlanner.plan("aa", "4 × 30 sec"), r.plan)
        assertEquals("day4.item0", r.groupId)
        assertEquals("aa", r.exerciseKey)
        val core = r.core()
        core.start(0); core.tick(200_000)
        val result = core.takeResult()!!
        assertEquals("day4.item0" to "aa", result.groupId to result.exerciseId)
        assertEquals(4, result.exercises.single().setsCompleted)
    }

    @Test fun repItemCountsOutLoudWithTheSavedPaceAndRest() {
        val r = TimerStarts.build(programme, day, 1, Mode.HOME, mapOf("fx-plan:bb" to TimingOverride(2.5, 30)))!!
        assertEquals(TimerPlan.Reps(3, 10, false), r.plan)
        assertEquals("bb", r.exercise!!.id)
        assertEquals("Home B", r.exercise!!.name)
        val core = r.core()
        assertTrue(core is EngineCore)
        val s = core.snapshot(0)
        assertEquals(2.5, s.repSeconds, 0.0)
        assertEquals(30, s.restSeconds)
        assertTrue(s.paceAdjustable)
    }

    @Test fun itemsWithoutATimerAndBadPositionsGiveNoRequest() {
        assertNull(TimerStarts.build(programme, day, 2, Mode.HOME, emptyMap()))
        assertNull(TimerStarts.build(programme, day, 9, Mode.HOME, emptyMap()))
        assertNull(TimerStarts.build(programme, day, -1, Mode.HOME, emptyMap()))
    }

    @Test fun countUpCarriesItsResultKeyAndAMissingExerciseUsesTheKey() {
        val t = TimerStarts.build(programme, day, 3, Mode.HOME, emptyMap())!!
        assertEquals("wall", t.resultKey)
        assertTrue(t.plan is TimerPlan.CountUp)
        val c = TimerStarts.build(programme, day, 4, Mode.HOME, emptyMap())!!
        assertEquals("cc", c.title)
        assertNull(c.resultKey)
        assertEquals(TimerPlan.Reps(2, 8, true), c.plan)
    }

    // --- panel state ---

    @Test fun runningStepsShowTheStepTimeAndPauseOnly() {
        val clock = StepClock(DosePlanner.plan("aa", "4 × 30 sec")!!)
        clock.start(0)
        val u = ui(clock, 2_200)
        assertEquals(PanelStyle.STEPS, u.style)
        assertFalse(u.bigIsRep)
        assertEquals(3, u.bigSeconds) // 5 s get ready
        assertEquals(StepKind.GET_READY, u.kind)
        assertTrue(u.running); assertFalse(u.paused)
        assertEquals(PrimaryAction.PAUSE, u.primary)
        assertFalse(u.showReset); assertFalse(u.showResume)
        assertFalse(u.showSkip); assertFalse(u.showPace); assertFalse(u.showRest)
        assertNull(u.saveSeconds)
        assertEquals(CloseAsk.END, u.closeAsk)
        assertEquals(2, u.elapsedSeconds)
        assertEquals(clock.snapshot(2_200).totalSecondsLeft, u.remainingSeconds)
        assertTrue(u.progress > 0f && u.progress < 0.1f)
    }

    @Test fun pausedPartWayOffersResumeAndReset() {
        val clock = StepClock(DosePlanner.plan("aa", "4 × 30 sec")!!)
        clock.start(0)
        clock.stop(8_000)
        val u = ui(clock, 20_000)
        assertTrue(u.paused); assertFalse(u.running)
        assertEquals(PrimaryAction.RESUME, u.primary)
        assertTrue(u.showReset)
        assertEquals(CloseAsk.END, u.closeAsk)
        assertEquals(8, u.elapsedSeconds)
        clock.reset()
        val zero = ui(clock, 20_000)
        assertFalse(zero.paused) // back at zero is not paused
        assertEquals(PrimaryAction.START, zero.primary)
        assertFalse(zero.showReset)
        assertEquals(CloseAsk.NONE, zero.closeAsk) // nothing to lose
    }

    @Test fun finishedOffersAgainAndClosesWithoutAsking() {
        val clock = StepClock(DosePlanner.plan("aa", "4 min")!!)
        clock.start(0)
        clock.tick(240_000)
        val u = ui(clock, 240_000)
        assertTrue(u.finished); assertFalse(u.paused)
        assertEquals(PrimaryAction.AGAIN, u.primary)
        assertFalse(u.showReset)
        assertEquals(CloseAsk.NONE, u.closeAsk)
        assertEquals(0, u.remainingSeconds)
        assertEquals(1f, u.progress)
    }

    @Test fun countUpShowsCountedSecondsAndOnceStoppedSaveIsPrimaryWithResume() {
        val up = StepClock(TimerPlan.CountUp(120, "tw"))
        up.start(0)
        val running = ui(up, 12_400)
        assertEquals(PanelStyle.COUNT_UP, running.style)
        assertEquals(12, running.bigSeconds)
        assertNull(running.saveSeconds)
        assertNull(running.stepLabel)
        assertEquals(PrimaryAction.PAUSE, running.primary)
        up.stop(12_400)
        val stopped = ui(up, 12_400)
        assertEquals(12, stopped.saveSeconds)
        assertEquals(PrimaryAction.SAVE, stopped.primary)
        assertTrue(stopped.showResume)
        assertFalse(stopped.showReset)
        assertEquals(CloseAsk.SAVE_FIRST, stopped.closeAsk)
    }

    @Test fun repSetPutsTheRepFirstAndRestKeepsSecondsBig() {
        val r = TimerStarts.build(programme, day, 1, Mode.HOME, emptyMap())!!
        val core = r.core()
        core.start(0)
        val ready = ui(core, 1_000)
        assertFalse(ready.bigIsRep) // get ready: seconds stay big
        core.tick(5_000)
        core.tick(9_100)
        val u = ui(core, 9_100)
        assertEquals(PanelStyle.REPS, u.style)
        assertTrue(u.bigIsRep)
        assertEquals(10, u.targetReps)
        assertEquals(1, u.rep) // 3 s default pace
        assertEquals(26, u.stepSecondsLeft)
        assertTrue(u.showSkip); assertTrue(u.showPace); assertTrue(u.showRest)
        assertEquals(3.0, u.repSeconds, 0.0)
        assertEquals(20, u.restSeconds)
        core.skip(9_200)
        val rest = ui(core, 9_300)
        assertEquals(StepKind.REST, rest.kind)
        assertFalse(rest.bigIsRep)
        repeat(6) { core.skip(9_400L + it) }
        val done = ui(core, 10_000)
        assertTrue(done.finished)
        assertEquals(PanelStyle.REPS, done.style)
        assertFalse(done.bigIsRep)
        assertFalse(done.showSkip); assertFalse(done.showPace); assertFalse(done.showRest)
    }

    @Test fun keepScreenOnWhileRunningAndBrieflyWhilePaused() {
        val clock = StepClock(DosePlanner.plan("aa", "4 min")!!)
        assertFalse(TimerPanelModel.keepScreenOn(true, null))
        assertFalse(TimerPanelModel.keepScreenOn(true, TimerState("T", clock.snapshot(0)))) // not started
        clock.start(0)
        assertTrue(TimerPanelModel.keepScreenOn(true, TimerState("T", clock.snapshot(10))))
        assertFalse(TimerPanelModel.keepScreenOn(false, TimerState("T", clock.snapshot(10))))
        clock.stop(20)
        val paused = TimerState("T", clock.snapshot(20))
        assertTrue(TimerPanelModel.keepScreenOn(true, paused))
        assertFalse(TimerPanelModel.keepScreenOn(true, paused, pausedLongEnough = true))
        clock.start(30); clock.tick(240_030)
        assertFalse(TimerPanelModel.keepScreenOn(true, TimerState("T", clock.snapshot(240_030)))) // finished
    }

    @Test fun pausedGraceCountsFromWhenThePauseBegan() {
        assertEquals(TimerPanelModel.PAUSED_SCREEN_ON_MS, TimerPanelModel.pausedGraceLeftMs(1_000, 1_000))
        assertEquals(TimerPanelModel.PAUSED_SCREEN_ON_MS - 60_000, TimerPanelModel.pausedGraceLeftMs(1_000, 61_000)) // after a rotation
        assertEquals(0L, TimerPanelModel.pausedGraceLeftMs(1_000, 1_000 + TimerPanelModel.PAUSED_SCREEN_ON_MS + 5))
    }

    @Test fun saveStateBelongsToOneRun() {
        val s = TimerSaveState("a", saving = true)
        assertTrue(s.savingFor("a"))
        assertFalse(s.savingFor("b"))
        assertFalse(TimerSaveState("a", failed = true).failedFor("b"))
    }

    @Test fun clockFormatsMinutesAndHours() {
        assertEquals("0:05", TimerPanelModel.clock(5))
        assertEquals("4:00", TimerPanelModel.clock(240))
        assertEquals("1:02:03", TimerPanelModel.clock(3723))
        assertEquals("0:00", TimerPanelModel.clock(-3))
    }

    @Test fun scrollHintShowsOnlyWhileMoreIsBelow() {
        assertFalse(scrollHintShows(value = 0, maxValue = 0)) // fits: no hint
        assertTrue(scrollHintShows(value = 0, maxValue = 120))
        assertTrue(scrollHintShows(value = 119, maxValue = 120))
        assertFalse(scrollHintShows(value = 120, maxValue = 120)) // scrolled to the end
    }
}
