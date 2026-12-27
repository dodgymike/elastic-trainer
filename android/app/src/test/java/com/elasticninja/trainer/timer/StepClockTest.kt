package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.timer.TimerCue.Beep
import com.elasticninja.trainer.timer.TimerCue.Finished
import com.elasticninja.trainer.timer.TimerCue.StepChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StepClockTest {

    /** The designer's "4 × 30 sec" layout, written out (DosePlanner is tested separately). */
    private val fourBy30 = TimerPlan.Steps(
        listOf(
            Step("Get ready", 5, false),
            Step("Set 1 of 4", 30, true), Step("Rest", 20, false),
            Step("Set 2 of 4", 30, true), Step("Rest", 20, false),
            Step("Set 3 of 4", 30, true), Step("Rest", 20, false),
            Step("Set 4 of 4", 30, true),
        ),
    )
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

    @Test fun pauseAndResumeInsideTheLastThreeSecondsBeepsEachSecondOnce() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 32_000) // Set 1 ends at 35 s; Beep(1, 3) fired at 32 s
        assertEquals(none, c.stop(32_500))
        assertEquals(none, c.start(100_000))
        assertEquals(none, c.tick(100_100))
        assertEquals(listOf(Beep(1, 2)), c.tick(100_500))
        assertEquals(none, c.tick(100_900))
        assertEquals(listOf(Beep(1, 1)), c.tick(101_500))
        assertEquals(listOf(StepChange(2, false)), c.tick(102_500))
    }

    @Test fun backwardsReadingAfterAStepChangeFiresNothing() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 4_800)
        assertEquals(listOf(StepChange(1, true)), c.tick(5_000))
        assertEquals(none, c.tick(4_000))
        assertEquals(none, c.tick(4_500))
        assertEquals(none, c.tick(5_100))
        assertEquals(listOf(Beep(1, 3)), c.tick(32_000))
    }

    @Test fun resumeReadingEarlierThanTheStopReadingKeepsTheElapsedTime() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 10_000)
        c.stop(10_000)
        assertEquals(none, c.start(9_000)) // clock read earlier than at stop
        assertEquals(10_000L, c.elapsedMs(9_000))
        assertEquals(10_500L, c.elapsedMs(9_500))
        assertEquals(listOf(Beep(1, 3)), c.tick(9_000 + 22_000))
    }

    @Test fun lateTickIntoTheLastThreeSecondsOfANewStepFiresOnlyTheStepChange() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.tick(10_000) // Set 1
        // Lands in Rest (35..55 s) with 2 s left: the step change wins, no beep for that second.
        assertEquals(listOf(StepChange(2, false)), c.tick(53_500))
        assertEquals(none, c.tick(53_900))
        assertEquals(listOf(Beep(2, 1)), c.tick(54_000))
        assertEquals(listOf(StepChange(3, true)), c.tick(55_000))
    }

    @Test fun startWhileRunningIsANoOp() {
        val c = StepClock(fourBy30)
        c.start(0)
        assertEquals(none, c.start(10_000))
        assertEquals(10_000L, c.elapsedMs(10_000)) // not restarted at 10 s
        assertEquals(listOf(Finished), c.tick(185_000))
    }

    @Test fun resetWhileRunningStopsAndRewinds() {
        val c = StepClock(fourBy30)
        c.start(0)
        c.run(0, 40_000)
        c.reset()
        assertFalse(c.isRunning)
        assertEquals(0L, c.elapsedMs(50_000))
        assertEquals(none, c.tick(50_000))
        assertNull(c.msUntilNextCue(50_000))
    }

    @Test fun twoAndThreeSecondStepsBeepOnlyTheSecondsAfterTheirStart() {
        val c = StepClock(TimerPlan.Steps(listOf(Step("A", 2, true), Step("B", 3, false), Step("C", 5, true))))
        c.start(0)
        val cues = c.run(0, 11_000, stepMs = 100)
        assertEquals(
            listOf(
                1_000L to Beep(0, 1),
                2_000L to StepChange(1, false), 3_000L to Beep(1, 2), 4_000L to Beep(1, 1),
                5_000L to StepChange(2, true), 7_000L to Beep(2, 3), 8_000L to Beep(2, 2), 9_000L to Beep(2, 1),
                10_000L to Finished,
            ),
            cues,
        )
    }

    @Test fun singleGoPlanBeepsThenFinishes() {
        val c = StepClock(TimerPlan.Steps(listOf(Step("Go", 45, true))))
        assertEquals(none, c.start(0))
        assertEquals("Go", c.snapshot(0).stepLabel)
        val cues = c.run(0, 50_000).map { it.second }
        assertEquals(listOf(Beep(0, 3), Beep(0, 2), Beep(0, 1), Finished), cues)
    }

    @Test fun countUpPauseResumeAndAgain() {
        val c = StepClock(TimerPlan.CountUp(maxSeconds = 60))
        c.start(0)
        c.stop(20_000)
        assertEquals(20, c.snapshot(30_000).countedSeconds)
        assertTrue(c.snapshot(30_000).countUp)
        c.start(30_000)
        assertEquals(25, c.snapshot(35_000).countedSeconds)
        assertEquals(none, c.tick(69_999))
        assertEquals(listOf(Finished), c.tick(70_000))
        // Again: starts from zero.
        assertEquals(none, c.start(80_000))
        assertEquals(0, c.snapshot(80_000).countedSeconds)
        assertEquals(listOf(Finished), c.tick(140_000))
    }

    @Test fun negativeStepLengthsAreClampedToZero() {
        val c = StepClock(TimerPlan.Steps(listOf(Step("Bad", -10, false), Step("Go", 4, true))))
        assertEquals(4_000L, c.totalMs)
        c.start(0)
        assertEquals(1, c.snapshot(0).stepIndex)
        assertEquals(listOf(Finished), c.tick(4_000))
    }

    @Test fun snapshotAfterTheEndWithoutATickShowsFinished() {
        val c = StepClock(fourBy30)
        c.start(0)
        val s = c.snapshot(400_000)
        assertTrue(s.finished)
        assertFalse(s.running)
        assertEquals(7, s.stepIndex)
        assertEquals(0, s.stepSecondsLeft)
        assertEquals(0, s.totalSecondsLeft)
        assertEquals(185_000L, s.elapsedMs)
        assertEquals(listOf(Finished), c.tick(400_000)) // the cue still fires once on the next tick
    }

    @Test fun msUntilNextCueIsTheNextWholeSecondOfRunTime() {
        val c = StepClock(fourBy30)
        assertNull(c.msUntilNextCue(0))
        c.start(1_000)
        assertEquals(1_000L, c.msUntilNextCue(1_000))
        assertEquals(1L, c.msUntilNextCue(1_999))
        assertEquals(700L, c.msUntilNextCue(2_300))
        c.stop(2_300)
        assertNull(c.msUntilNextCue(9_000))
        c.start(10_000) // run time 1.3 s
        assertEquals(700L, c.msUntilNextCue(10_000))
        assertEquals(0L, c.msUntilNextCue(500_000))
    }

    @Test fun ticksScheduledByMsUntilNextCueMissNothing() {
        val c = StepClock(fourBy30)
        var t = 0L
        val cues = c.start(t).toMutableList()
        var wakeUps = 0
        while (c.isRunning) {
            t += c.msUntilNextCue(t)!!
            cues += c.tick(t)
            wakeUps++
        }
        assertEquals(185_000L, t)
        assertEquals(185, wakeUps)
        assertEquals(7 + 24 + 1, cues.size)
    }

    @Test fun repPlansAreRejectedBecauseSessionEngineRunsThem() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            StepClock(TimerPlan.Reps(sets = 3, reps = 10, perSide = false))
        }
        assertEquals("rep plans run on SessionEngine", e.message)
    }

    private fun countUp60(key: String? = null) = StepClock(TimerPlan.CountUp(60, key))

    @Test fun canSaveOnlyWhenStoppedOrFinishedWithOneWholeSecond() {
        val c = countUp60()
        assertFalse(c.snapshot(0).canSave)
        assertNull(c.saveValue(0))
        c.start(0)
        assertFalse(c.snapshot(500).canSave) // running
        c.stop(900)
        assertFalse(c.snapshot(900).canSave)
        assertNull(c.saveValue(900))
        c.start(1_000)
        c.stop(1_100) // 0.9 + 0.1 = 1.0 s counted
        assertTrue(c.snapshot(5_000).canSave)
        val f = countUp60()
        f.start(0)
        f.tick(60_000)
        assertTrue(f.snapshot(60_000).canSave)
    }

    @Test fun saveValueFloorsWholeSeconds() {
        val c = countUp60()
        c.start(0)
        c.stop(42_999)
        assertEquals(42, c.saveValue(50_000))
        assertNull(StepClock(fourBy30).saveValue(0))
        assertFalse(StepClock(fourBy30).snapshot(0).canSave)
    }

    @Test fun stoppingPastTheLimitSettlesFinishedOnceThenAgainRestarts() {
        val c = countUp60()
        c.start(0)
        assertEquals(listOf(Finished), c.stop(70_000))
        assertTrue(c.isFinished)
        assertEquals(none, c.stop(71_000))
        assertEquals(none, c.tick(72_000))
        assertEquals(60, c.saveValue(72_000))
        assertEquals(60_000L, c.snapshot(72_000).elapsedMs)
        assertEquals(none, c.start(80_000))
        assertEquals(0, c.snapshot(80_000).countedSeconds)
        assertTrue(c.snapshot(80_000).running)
    }

    @Test fun snapshotPastTheLimitShowsFinishedAndStartSettlesIt() {
        val c = countUp60()
        c.start(0)
        assertTrue(c.snapshot(90_000).finished)
        assertEquals(listOf(Finished), c.start(90_000))
        assertEquals(none, c.tick(91_000))
    }

    @Test fun nonPositiveCountUpLimitIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { TimerPlan.CountUp(0) }
        assertThrows(IllegalArgumentException::class.java) { TimerPlan.CountUp(-5, "tw") }
    }

    @Test fun snapshotNeverGoesBackwards() {
        val c = countUp60()
        c.start(10_000)
        assertEquals(20, c.snapshot(30_000).countedSeconds)
        assertEquals(20, c.snapshot(15_000).countedSeconds)
        c.stop(12_000)
        assertEquals(20_000L, c.snapshot(0).elapsedMs)
        val s = StepClock(fourBy30)
        s.start(0)
        val a = s.snapshot(20_000)
        val b = s.snapshot(10_000)
        assertEquals(a.stepSecondsLeft, b.stepSecondsLeft)
        assertEquals(a.elapsedMs, b.elapsedMs)
    }

    @Test fun redundantCallsAreNoOps() {
        val c = countUp60()
        assertEquals(none, c.tick(5_000)) // before start
        assertEquals(none, c.stop(6_000)) // stop while stopped
        assertEquals(0, c.snapshot(6_000).countedSeconds)
        c.start(10_000)
        assertEquals(none, c.start(20_000)) // start while running keeps the original start
        assertEquals(10, c.snapshot(20_000).countedSeconds)
        c.stop(20_000)
        assertEquals(none, c.stop(30_000))
        assertEquals(10, c.snapshot(30_000).countedSeconds)
    }

    @Test fun tickExactlyAtTheLimitEmitsFinishedOnly() {
        val c = countUp60()
        c.start(0)
        assertEquals(listOf(Finished), c.tick(60_000))
        assertFalse(c.isRunning)
        val s = StepClock(TimerPlan.Steps(listOf(Step("Go", 4, true))))
        s.start(0)
        assertEquals(listOf(Beep(0, 1)), s.tick(3_000))
        assertEquals(listOf(Finished), s.tick(4_000))
    }

    @Test fun testKeyPassesThrough() {
        assertEquals("tw", StepClock(TimerPlan.CountUp(120, "tw")).snapshot(0).testKey)
        assertNull(countUp60().snapshot(0).testKey)
        assertNull(StepClock(fourBy30).snapshot(0).testKey)
    }

    @Test fun unsettledPastLimitSnapshotCanSaveTheCap() {
        val c = countUp60()
        c.start(0)
        val s = c.snapshot(75_000)
        assertTrue(s.canSave)
        assertEquals(60, c.saveValue(75_000))
    }

    @Test fun saveValueIsNullAfterAgain() {
        val c = countUp60()
        c.start(0)
        c.tick(60_000)
        c.start(70_000)
        assertNull(c.saveValue(70_000))
        assertNull(c.saveValue(75_000)) // running again
    }

    @Test fun resetClearsCanSave() {
        val c = countUp60()
        c.start(0)
        c.stop(5_000)
        assertTrue(c.snapshot(5_000).canSave)
        c.reset()
        assertFalse(c.snapshot(5_000).canSave)
        assertNull(c.saveValue(5_000))
    }

    @Test fun startWhileRunningPastTheLimitSettlesAStepsPlan() {
        val c = StepClock(TimerPlan.Steps(listOf(Step("Go", 4, true))))
        c.start(0)
        assertEquals(listOf(Finished), c.start(9_000))
        assertTrue(c.isFinished)
        assertEquals(none, c.tick(10_000))
    }

    // --- results (a timed card's run to the end is saved, D43) ---

    @Test fun aTimedPlanRunToTheEndGivesExactlyOneResult() {
        val clock = StepClock(fourBy30, groupId = "day1.item0", exerciseId = "aa")
        clock.start(0)
        clock.run(200, 185_000)
        assertTrue(clock.isFinished)
        val r = clock.takeResult()!!
        assertEquals("day1.item0", r.groupId)
        assertEquals("aa", r.exerciseId)
        assertEquals(185, r.activeSeconds)
        assertTrue(r.completed)
        assertEquals(listOf(ExerciseLog("aa", setsCompleted = 4, repsCompleted = 0, workSeconds = 120, skipped = false)), r.exercises)
        assertNull(r.startedAtClockMs)
        assertNull(clock.takeResult())
        clock.tick(190_000)
        assertNull(clock.takeResult())
    }

    @Test fun anIntermediateBeepOrStepChangeGivesNoResult() {
        val clock = StepClock(fourBy30, "g", "aa")
        clock.start(0)
        val cues = clock.run(200, 184_800)
        assertTrue(cues.any { it.second is Beep })
        assertTrue(cues.any { it.second is StepChange })
        assertFalse(clock.isFinished)
        assertNull(clock.takeResult())
    }

    @Test fun bothSidesOfASetCountAsOneSetAndOnlyWorkTimeIsWorkSeconds() {
        val each = StepClock(DosePlanner.plan("bb", "3 × 30 sec each")!!, "g", "bb")
        each.start(0)
        each.tick(1_000_000)
        assertEquals(listOf(ExerciseLog("bb", 3, 0, 180, skipped = false)), each.takeResult()!!.exercises)
        val hard = StepClock(DosePlanner.plan("cc", "4 × 20 sec, 40 sec easy")!!, "g", "cc")
        hard.start(0)
        hard.tick(1_000_000)
        val r = hard.takeResult()!!
        assertEquals(listOf(ExerciseLog("cc", 4, 0, 80, skipped = false)), r.exercises)
        assertEquals(5 + 4 * 60, r.activeSeconds)
    }

    @Test fun aRunClosedOrResetBeforeTheEndGivesNothingAndAgainGivesAFreshResult() {
        val clock = StepClock(fourBy30, "g", "aa")
        clock.start(0)
        clock.tick(100_000)
        clock.stop(100_000) // paused part way, then closed: no result, as EngineCore
        assertNull(clock.takeResult())
        clock.reset()
        assertNull(clock.takeResult())
        clock.start(0)
        clock.tick(185_000)
        assertTrue(clock.takeResult()!!.completed)
        clock.start(200_000) // Do it again: starts from zero with its own result
        assertNull(clock.takeResult())
        clock.tick(385_000)
        assertTrue(clock.takeResult()!!.completed)
        assertNull(clock.takeResult())
    }

    @Test fun noResultWithoutAnExerciseOrForACountUp() {
        val bare = StepClock(fourBy30)
        bare.start(0); bare.tick(185_000)
        assertTrue(bare.isFinished)
        assertNull(bare.takeResult())
        val test = StepClock(TimerPlan.CountUp(5, "tw"), "g", "tw")
        test.start(0); test.tick(5_000)
        assertTrue(test.isFinished)
        assertNull(test.takeResult()) // a test is saved by hand (Save), not as a run
    }

    @Test fun timerCoreOfGivesATimedCardsIds() {
        val core = TimerCore.of(fourBy30, groupId = "day2.item3", exerciseId = "aa")
        core.start(0); core.tick(185_000)
        val r = core.takeResult()!!
        assertEquals("day2.item3", r.groupId)
        assertEquals("aa", r.exerciseId)
    }
}
