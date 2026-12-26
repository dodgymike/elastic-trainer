package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.timer.TimerCue.Beep
import com.elasticninja.trainer.timer.TimerCue.Finished
import com.elasticninja.trainer.timer.TimerCue.StepChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StepClockTest {

    private val fourBy30 = setsPlan(sets = 4, workSeconds = 30)
    private val none = emptyList<TimerCue>()

    /** Ticks every [stepMs] from [fromMs] to [toMs] inclusive and collects every cue. */
    private fun StepClock.run(fromMs: Long, toMs: Long, stepMs: Long = 200): List<Pair<Long, TimerCue>> {
        val out = mutableListOf<Pair<Long, TimerCue>>()
        var t = fromMs
        while (t <= toMs) {
            tick(t).forEach { out += t to it }
            t += stepMs
        }
        return out
    }

    @Test fun setsPlanMatchesTheDesignerLayout() {
        assertEquals(
            listOf(
                Step("Get ready", 5, false),
                Step("Set 1 of 4", 30, true), Step("Rest", 20, false),
                Step("Set 2 of 4", 30, true), Step("Rest", 20, false),
                Step("Set 3 of 4", 30, true), Step("Rest", 20, false),
                Step("Set 4 of 4", 30, true),
            ),
            fourBy30.steps,
        )
        assertEquals(listOf(Step("Go", 45, true)), setsPlan(1, 45).steps)
    }

    @Test fun fourBy30FinishesAtExactly185Seconds() {
        val c = StepClock(fourBy30)
        val start = 10_000L
        assertEquals(none, c.start(start))
        assertEquals((5 + 4 * 30 + 3 * 20) * 1000L, c.totalMs)
        // One late tick into the last set: just that step change, then the end on time.
        assertEquals(listOf(StepChange(7, true)), c.tick(start + 184_999))
        assertFalse(c.isFinished)
        assertEquals(1, c.snapshot(start + 184_999).stepSecondsLeft)
        assertEquals(listOf(Finished), c.tick(start + 185_000))
        assertTrue(c.isFinished)
        assertFalse(c.isRunning)
        assertEquals(none, c.tick(start + 185_200))
        val s = c.snapshot(start + 999_999)
        assertTrue(s.finished)
        assertEquals(0, s.totalSecondsLeft)
        assertEquals(185_000L, s.elapsedMs)
    }

    @Test fun fullRunFiresEachCueExactlyOnceAtTheRightTime() {
        val c = StepClock(fourBy30)
        c.start(0)
        val cues = c.run(0, 200_000)
        // 8 steps: 7 step changes, 3 beeps in each of 8 steps, one finish.
        assertEquals(7, cues.count { it.second is StepChange })
        assertEquals(24, cues.count { it.second is Beep })
        assertEquals(listOf(185_000L to Finished), cues.filter { it.second == Finished })
        assertEquals(cues.size, cues.map { it.second }.toSet().size)
        // Get ready: beeps at 3, 2, 1 left, i.e. at 2 s, 3 s, 4 s; work starts at 5 s.
        assertEquals(
            listOf(2_000L to Beep(0, 3), 3_000L to Beep(0, 2), 4_000L to Beep(0, 1), 5_000L to StepChange(1, true)),
            cues.take(4),
        )
        assertEquals(35_000L to StepChange(2, false), cues.first { it.second == StepChange(2, false) })
    }

    @Test fun secondsLeftComeFromTheClockNotTickCount() {
        val c = StepClock(fourBy30)
        c.start(1_000)
        // One single tick, no intermediate ones: still correct.
        val s = c.snapshot(1_000 + 5_000 + 12_300)
        assertEquals(1, s.stepIndex)
        assertEquals("Set 1 of 4", s.stepLabel)
        assertTrue(s.isWork)
        assertEquals(18, s.stepSecondsLeft)
        assertEquals(185 - 17, s.totalSecondsLeft)
        assertTrue(s.running)
    }

    @Test fun pauseFreezesTimeAndResumeContinues() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 10_000)
        assertEquals(none, c.stop(10_000))
        assertFalse(c.isRunning)
        // A long pause (screen locked, phone in pocket) adds nothing.
        assertEquals(10_000L, c.elapsedMs(500_000))
        assertEquals(none, c.tick(500_000))
        assertEquals(25, c.snapshot(500_000).stepSecondsLeft)
        assertFalse(c.snapshot(500_000).running)
        // Resume: same step, no step-change replay; finish 175 s after resuming.
        assertEquals(none, c.start(500_000))
        assertEquals(listOf(StepChange(7, true)), c.tick(500_000 + 174_999))
        assertEquals(listOf(Finished), c.tick(500_000 + 175_000))
    }

    @Test fun stopReportsACueThatWasDueBeforeIt() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.tick(4_800)
        assertEquals(listOf(StepChange(1, true)), c.stop(5_100))
        assertEquals(5_100L, c.elapsedMs(9_000))
    }

    @Test fun stopAfterTheEndStillFinishesOnce() {
        val c = StepClock(fourBy30)
        c.start(0)
        assertEquals(listOf(Finished), c.stop(300_000))
        assertEquals(none, c.stop(300_100))
        assertTrue(c.isFinished)
    }

    @Test fun resetGoesBackToTheStart() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 50_000)
        c.reset()
        assertFalse(c.isRunning)
        assertFalse(c.isFinished)
        val s = c.snapshot(60_000)
        assertEquals(0, s.stepIndex)
        assertEquals(5, s.stepSecondsLeft)
        assertEquals(185, s.totalSecondsLeft)
        // Cues fire again after a reset.
        c.start(60_000)
        assertEquals(listOf(Beep(0, 3)), c.tick(62_000))
    }

    @Test fun startAfterFinishRunsAgainFromZero() {
        val c = StepClock(fourBy30)
        c.start(0)
        assertEquals(listOf(Finished), c.tick(185_000))
        assertEquals(none, c.start(200_000))
        assertTrue(c.isRunning)
        assertEquals(0L, c.elapsedMs(200_000))
        assertEquals(listOf(Finished), c.tick(385_000))
    }

    @Test fun lateTickOverTwoStepsFiresOnlyTheLandingStepOnce() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 6_000) // in Set 1 (step 1)
        // Doze: next tick lands in Set 2 (step 3) having skipped Set 1's end and the whole Rest.
        assertEquals(listOf(StepChange(3, true)), c.tick(60_000))
        assertEquals(none, c.tick(60_000))
        assertEquals(none, c.tick(60_100))
        // Normal ticking resumes with Set 2's last-3 beeps, each once.
        val cues = c.run(60_200, 85_000).map { it.second }
        assertEquals(listOf(Beep(3, 3), Beep(3, 2), Beep(3, 1), StepChange(4, false)), cues)
    }

    @Test fun lateTickInsideTheLastThreeSecondsBeepsOnlyTheCurrentSecond() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.tick(10_000)
        assertEquals(listOf(Beep(1, 1)), c.tick(34_500))
        assertEquals(none, c.tick(34_900))
    }

    @Test fun lateTickPastTheEndFiresOnlyFinishedOnce() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.tick(170_000)
        assertEquals(listOf(Finished), c.tick(1_000_000))
        assertEquals(none, c.tick(1_000_200))
    }

    @Test fun clockGoingBackwardsDoesNotRewindOrRefire() {
        val c = StepClock(fourBy30)
        c.start(10_000)
        assertEquals(listOf(Beep(0, 3)), c.tick(12_000))
        assertEquals(none, c.tick(5_000)) // before the start: elapsed clamps to 0
        assertEquals(none, c.tick(12_100))
        assertEquals(listOf(Beep(0, 2)), c.tick(13_000))
    }

    @Test fun countUpCountsWholeSecondsAndStopsAtAValue() {
        val c = StepClock(TimerPlan.CountUp(maxSeconds = 60))
        assertEquals(none, c.start(0))
        assertEquals(none, c.tick(20_000))
        assertEquals(none, c.stop(42_700))
        val s = c.snapshot(99_000)
        assertEquals(42, s.countedSeconds)
        assertFalse(s.running)
        assertFalse(s.finished)
        assertNull(s.stepLabel)
        assertEquals(18, s.totalSecondsLeft)
    }

    @Test fun countUpFinishesAtItsCap() {
        val c = StepClock(TimerPlan.CountUp(maxSeconds = 60))
        c.start(0)
        assertEquals(none, c.tick(59_999))
        assertEquals(listOf(Finished), c.tick(60_000))
        assertEquals(60, c.snapshot(70_000).countedSeconds)
        assertEquals(none, c.tick(70_000))
    }

    @Test fun emptyPlanFinishesImmediately() {
        val c = StepClock(TimerPlan.Steps(emptyList()))
        assertEquals(listOf(Finished), c.start(0))
        assertTrue(c.snapshot(0).finished)
    }

    @Test fun zeroLengthStepsAreSkipped() {
        val c = StepClock(TimerPlan.Steps(listOf(Step("Gone", 0, false), Step("Go", 4, true))))
        c.start(0)
        val s = c.snapshot(0)
        assertEquals(1, s.stepIndex)
        assertEquals(4, s.stepSecondsLeft)
        assertEquals(listOf(Beep(1, 3)), c.tick(1_000))
    }
}
