package com.elasticninja.trainer.timer

import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented exercises only. Transitions are 2 s, A is 5 s of work, B is 3 s; time is injected throughout. */
class DayChainTest {
    private fun timed(seconds: Int) = StepClock(TimerPlan.Steps(listOf(Step("Go", seconds, true))))
    private fun chain(vararg links: ChainLink) = DayChain(links.toList())
    private fun link(position: Int, name: String, seconds: Int, transitionMs: Long = 2_000) =
        ChainLink(position, name, "Tip $name", timed(seconds), transitionMs)
    private fun ab() = chain(link(0, "A", 5), link(2, "B", 3))

    private fun DayChain.run(from: Long, to: Long, step: Long = 100): List<Pair<Long, TimerCue>> {
        val out = mutableListOf<Pair<Long, TimerCue>>()
        var t = from
        while (t <= to) { tick(t).forEach { out += t to it }; t += step }
        return out
    }

    private fun spoken(cues: List<TimerCue>) = cues.filterIsInstance<TimerCue.Speak>().map { it.text }
    private fun TimerSnapshot.c(): ChainInfo = chain!!

    @Test fun runsTheExercisesInOrderWithAGetReadyNamingEach() {
        val core = ab()
        val first = core.start(0)
        assertEquals(listOf("First: A. Get ready."), spoken(first))
        assertTrue(core.snapshot(0).c().transition)
        assertEquals(StepKind.GET_READY, core.snapshot(0).stepKind)
        assertEquals("A", core.snapshot(0).c().name)
        assertEquals("Tip A", core.snapshot(0).c().tip)

        val cues = core.run(100, 12_000)
        // A starts after its 2 s get-ready, B after A's 5 s and its own 2 s get-ready; the run ends after B's 3 s.
        val changes = cues.filter { it.second is TimerCue.StepChange }.map { it.first to (it.second as TimerCue.StepChange).isWork }
        assertEquals(listOf(2_000L to true, 7_000L to false, 9_000L to true), changes)
        assertEquals(listOf("Next: B. Get ready.", SpeechScript.DONE_LINE), spoken(cues.map { it.second }))
        assertEquals(listOf(12_000L), cues.filter { it.second == TimerCue.Finished }.map { it.first })
        assertTrue(core.isFinished)
        assertFalse(core.isRunning)
        assertEquals(listOf(0, 2), core.snapshot(12_000).c().finishedPositions)
    }

    @Test fun beepsTheLastSecondsOfEachGetReady() {
        val core = chain(link(0, "A", 5, transitionMs = 5_000))
        core.start(0)
        val beeps = core.run(100, 5_000).filter { it.second is TimerCue.Beep }.map { it.first to (it.second as TimerCue.Beep).secondsLeft }
        assertEquals(listOf(2_000L to 3, 3_000L to 2, 4_000L to 1), beeps)
    }

    @Test fun showsTheCurrentExerciseAndCountsThemAsNOfM() {
        val core = ab()
        core.start(0)
        core.run(100, 3_000)
        val s = core.snapshot(3_000)
        assertEquals(0, s.c().index)
        assertEquals(2, s.c().count)
        assertFalse(s.c().transition)
        assertEquals(4, s.stepSecondsLeft) // A's own timer, as a single card shows it
        core.run(3_100, 8_000)
        val t = core.snapshot(8_000)
        assertEquals(1, t.c().index)
        assertEquals(2, t.c().position)
        assertTrue(t.c().transition)
        assertEquals(1, t.stepSecondsLeft)
    }

    @Test fun overallElapsedAndLeftAddUpToTheWholeDay() {
        val core = ab()
        assertEquals(12_000L, core.snapshot(0).c().leftMs) // 2 + 5 + 2 + 3 s
        core.start(0)
        for (t in listOf(1_000L, 2_000L, 4_500L, 7_000L, 8_200L, 11_000L)) {
            core.run(t, t)
            val c = core.snapshot(t).c()
            assertEquals("elapsed at $t", t, c.elapsedMs)
            assertEquals("left at $t", 12_000L - t, c.leftMs)
        }
        core.run(12_000, 12_000)
        assertEquals(0L, core.snapshot(12_000).c().leftMs)
        assertEquals(12_000L, core.snapshot(12_000).c().elapsedMs)
    }

    @Test fun pauseHoldsTheWholeRunAcrossAnExerciseBoundary() {
        val core = ab()
        core.start(0)
        core.run(100, 7_000) // A has just finished: B's get-ready began at 7 s
        assertTrue(core.snapshot(7_000).c().transition)
        core.stop(7_000)
        // Paused for a long time: nothing moves, nothing is due.
        assertTrue(core.run(7_100, 60_000, step = 1_000).isEmpty())
        assertNull(core.msUntilNextCue(60_000))
        assertEquals(7_000L, core.snapshot(60_000).c().elapsedMs)
        core.start(100_000)
        val cues = core.run(100_100, 105_000)
        val changes = cues.filter { it.second is TimerCue.StepChange }.map { it.first }
        assertEquals(listOf(102_000L), changes) // B starts after the rest of its get-ready
        assertEquals(listOf(105_000L), cues.filter { it.second == TimerCue.Finished }.map { it.first })
        assertEquals(12_000L, core.snapshot(105_000).c().elapsedMs)
    }

    @Test fun pauseInsideAnExercisePausesItsOwnTimer() {
        val core = ab()
        core.start(0)
        core.run(100, 4_000)
        core.stop(4_000)
        assertEquals(3, core.snapshot(50_000).stepSecondsLeft)
        assertFalse(core.snapshot(50_000).running)
        core.start(50_000)
        val changes = core.run(50_100, 53_000).filter { it.second is TimerCue.StepChange }.map { it.first }
        assertEquals(listOf(53_000L), changes) // A's last 3 s, then B's get-ready
        assertEquals(1, core.snapshot(53_000).c().index)
    }

    @Test fun skipEndsTheExerciseWithoutTickingIt() {
        val core = ab()
        core.start(0)
        core.run(100, 3_000)
        val cues = core.skip(3_000)
        assertEquals(listOf("Skipped. Next: B."), spoken(cues))
        assertTrue(core.snapshot(3_000).c().transition)
        assertEquals(1, core.snapshot(3_000).c().index)
        core.run(3_100, 8_000)
        assertTrue(core.isFinished)
        assertEquals(listOf(2), core.snapshot(8_000).c().finishedPositions)
    }

    @Test fun skipDuringTheGetReadySkipsTheExerciseItAnnounced() {
        val core = ab()
        core.start(0)
        core.skip(500) // A is never run
        val s = core.snapshot(500)
        assertEquals(2, s.c().position)
        assertTrue(s.c().transition)
        assertEquals(5_000L, s.c().leftMs) // B's 2 s get-ready and 3 s
        val last = core.skip(600) // B too: the run ends with nothing ticked
        assertTrue(TimerCue.Finished in last)
        assertTrue(core.isFinished)
        assertTrue(core.snapshot(600).c().finishedPositions.isEmpty())
    }

    @Test fun skipWhilePausedMovesOnButStaysPaused() {
        val core = ab()
        core.start(0)
        core.run(100, 3_000)
        core.stop(3_000)
        core.skip(10_000)
        val s = core.snapshot(20_000)
        assertFalse(s.running)
        assertEquals(1, s.c().index)
        assertEquals(3_000L, s.c().elapsedMs)
        core.start(30_000)
        core.run(30_100, 35_000)
        assertTrue(core.isFinished)
    }

    @Test fun resetEndsTheRunAndStartsAgainFromTheFirstExercise() {
        val core = ab()
        core.start(0)
        core.run(100, 9_500)
        core.reset()
        assertFalse(core.isRunning)
        assertFalse(core.isFinished)
        val s = core.snapshot(10_000)
        assertEquals(0, s.c().index)
        assertTrue(s.c().finishedPositions.isEmpty())
        assertEquals(0L, s.c().elapsedMs)
        assertEquals(listOf("First: A. Get ready."), spoken(core.start(20_000)))
        core.run(20_100, 32_000)
        assertTrue(core.isFinished)
    }

    @Test fun aSparseTickStillRunsEveryExerciseInOrder() {
        val core = ab()
        core.start(0)
        val cues = core.tick(4_000) + core.tick(60_000) + core.tick(70_000)
        assertTrue(TimerCue.Finished in cues)
        assertEquals(listOf(0, 2), core.snapshot(70_000).c().finishedPositions)
    }

    @Test fun repExercisesKeepTheirVoiceAndHandOverTheirResultOnce() {
        val ex = Exercise(id = "r", name = "Reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 1.0)
        val reps = TimerCore.of(TimerPlan.Reps(1, 3, false), ex, groupId = "day0.item1")
        val core = chain(link(0, "A", 2), ChainLink(1, "Reps", null, reps, DayChain.REP_TRANSITION_MS))
        core.start(0)
        val cues = core.run(100, 30_000).map { it.second }
        // The exercise's own "Done." and Finished are not the run's: they come once, at the very end.
        assertEquals(1, cues.count { it == TimerCue.Finished })
        assertEquals(1, spoken(cues).count { it == SpeechScript.DONE_LINE })
        assertEquals(SpeechScript.DONE_LINE, spoken(cues).last())
        assertTrue(spoken(cues).any { it.startsWith("Get ready. Reps.") })
        assertTrue(cues.filterIsInstance<TimerCue.Rep>().isNotEmpty())
        val result = core.takeResult()
        assertNotNull(result)
        assertEquals("day0.item1", result!!.groupId)
        assertNull(core.takeResult())
        assertEquals(listOf(0, 1), core.snapshot(30_000).c().finishedPositions)
    }

    @Test fun aSkippedRepExerciseHandsOverNoResult() {
        val ex = Exercise(id = "r", name = "Reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 1.0)
        val core = chain(ChainLink(1, "Reps", null, TimerCore.of(TimerPlan.Reps(1, 3, false), ex), 1_000))
        core.start(0)
        core.run(100, 7_000)
        core.skip(7_000)
        assertTrue(core.isFinished)
        assertNull(core.takeResult())
    }

    @Test fun paceAndRestGoToTheExerciseRunningNow() {
        val ex = Exercise(id = "r", name = "Reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 2.0)
        val reps = TimerCore.of(TimerPlan.Reps(2, 3, false), ex)
        val core = chain(ChainLink(0, "Reps", null, reps, 1_000))
        core.start(0)
        assertNull(core.adjustPace(1, 500).edit) // during the get-ready there is nothing to change
        core.run(600, 2_000)
        assertEquals(2.5, core.adjustPace(1, 2_000).edit!!.repSeconds, 0.0)
        assertNotNull(core.adjustRest(5, 2_000).edit)
    }

    @Test fun theWakeLockCoversTheWholeDayLeft() {
        val core = ab()
        core.start(0)
        core.run(100, 3_000)
        val s = core.snapshot(3_000)
        assertEquals(9_000L + TimerCore.WAKE_LOCK_MARGIN_MS, TimerCore.wakeLockMsFor(s))
        core.stop(3_000)
        assertNull(TimerCore.wakeLockMsFor(core.snapshot(3_000)))
    }

    @Test fun nextCueIsTheNextWholeSecondOrTheExercisesOwn() {
        val core = ab()
        core.start(0)
        assertEquals(1_000L, core.msUntilNextCue(0))
        assertEquals(300L, core.msUntilNextCue(700))
        core.run(2_000, 2_000)
        assertEquals(StepKind.WORK, core.snapshot(2_000).stepKind)
        assertEquals(1_000L, core.msUntilNextCue(2_000))
    }

    @Test fun anEmptyDayFinishesAtOnce() {
        val core = DayChain(emptyList())
        assertTrue(TimerCue.Finished in core.start(0))
        assertTrue(core.isFinished)
    }

    @Test fun stepNumbersDifferPerExerciseAndGetReady() {
        val core = ab()
        core.start(0)
        val seen = mutableSetOf<Int>()
        for (t in listOf(1_000L, 3_000L, 8_000L, 10_000L)) { core.run(t, t); seen += core.snapshot(t).stepIndex }
        assertEquals(4, seen.size)
    }

    // --- review follow-ups ---

    @Test fun aPausedSkipSaysNothingAndResumeNamesTheExercise() {
        val core = ab()
        core.start(0)
        core.run(100, 3_000)
        core.stop(3_000)
        assertTrue(spoken(core.skip(10_000)).isEmpty()) // nothing is spoken while paused
        assertEquals(listOf("Next: B. Get ready."), spoken(core.start(20_000)))
    }

    @Test fun resumingInsideAGetReadyNamesTheExerciseAgain() {
        val core = ab()
        core.start(0)
        core.stop(1_000) // pausing flushes the voice
        assertEquals(listOf("First: A. Get ready."), spoken(core.start(5_000)))
    }

    @Test fun aLateTickKeepsTheFullNextGetReady() {
        val core = ab()
        core.start(0)
        core.run(100, 6_900)
        core.tick(7_600) // A ended at 7 s; the device woke late
        assertTrue(core.snapshot(7_600).c().transition)
        assertEquals(2, core.snapshot(7_600).stepSecondsLeft)
        val starts = core.run(7_700, 9_700).filter { it.second is TimerCue.StepChange }.map { it.first }
        assertEquals(listOf(9_600L), starts) // a full 2 s after the late tick
    }

    @Test fun aLateTickAcrossPauseAndResumeInsideAGetReady() {
        val core = ab()
        core.start(0)
        core.tick(500)
        core.stop(1_500) // 0.5 s of A's get-ready left
        core.start(50_000)
        val cues = core.tick(52_000) // late: the get-ready ended at 50.5 s
        assertTrue(cues.any { it is TimerCue.StepChange && it.isWork })
        // A started when its get-ready ended, so 1.5 s of its 5 s have run.
        assertEquals(4, core.snapshot(52_000).stepSecondsLeft)
        assertEquals(3_500L, core.snapshot(52_000).c().elapsedMs)
    }

    @Test fun paceEditsGoToTheRepExerciseRunningNowNotALaterOne() {
        val one = Exercise(id = "r1", name = "One", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 2.0)
        val two = Exercise(id = "r2", name = "Two", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 2.0)
        val core = chain(
            ChainLink(0, "One", null, TimerCore.of(TimerPlan.Reps(1, 2, false), one), 1_000),
            ChainLink(1, "Two", null, TimerCore.of(TimerPlan.Reps(1, 2, false), two), 1_000),
        )
        core.start(0)
        core.run(100, 7_000) // One's get-ready (1 s) and its own 5 s "Get ready": counting now
        assertEquals("r1", core.adjustPace(1, 7_000).edit!!.exerciseId)
        core.run(7_100, 17_000) // One ends at 10 s; Two counts from 16 s
        assertEquals(1, core.snapshot(17_000).c().index)
        assertEquals("r2", core.adjustPace(1, 17_000).edit!!.exerciseId)
    }

    @Test fun focusIsHeldOnlyDuringARepCountedSetOfTheRun() {
        val ex = Exercise(id = "r", name = "Reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 2.0)
        val core = chain(ChainLink(0, "Reps", null, TimerCore.of(TimerPlan.Reps(1, 3, false), ex), 1_000))
        core.start(0)
        assertFalse(FocusPlan.shouldHold(core, 500)) // the run's get-ready
        core.run(600, 4_000)
        assertFalse(FocusPlan.shouldHold(core, 4_000)) // the exercise's own "Get ready"
        core.run(4_100, 7_000)
        assertTrue(FocusPlan.shouldHold(core, 7_000)) // counting reps
        core.stop(7_000)
        assertFalse(FocusPlan.shouldHold(core, 7_000))
    }

    @Test fun anOversizedDayCapsTheWakeLock() {
        val links = (0 until 40).map { ChainLink(it, "L$it", null, timed(600), 10_000) } // over 6 hours
        val core = DayChain(links)
        core.start(0)
        assertEquals(TimerCore.MAX_WAKE_LOCK_MS, TimerCore.wakeLockMsFor(core.snapshot(0)))
    }

    @Test fun aChainedResultCarriesItsOwnStartTime() {
        val ex = Exercise(id = "r", name = "Reps", howTo = "", kind = ExerciseKind.REPS, defaultRepSeconds = 1.0)
        val core = chain(link(0, "A", 2), ChainLink(1, "Reps", null, TimerCore.of(TimerPlan.Reps(1, 2, false), ex), 1_000))
        core.start(1_000)
        core.run(1_100, 30_000)
        // A's get-ready 2 s + A 2 s + the rep get-ready 1 s: the rep exercise began at 6 s on the clock.
        assertEquals(6_000L, core.takeResult()!!.startedAtClockMs)
        val r = RunResult(null, null, 0, true, emptyList(), startedAtClockMs = 6_000L)
        assertEquals(1_000_000L - 24_000L, CompletedRun.startEpochMs(r, 900_000L, 1_000_000L, 30_000L))
        assertEquals(900_000L, CompletedRun.startEpochMs(r.copy(startedAtClockMs = null), 900_000L, 1_000_000L, 30_000L))
    }

    @Test fun timedExercisesHandOverOneResultEachAndASkippedOneNone() {
        fun card(position: Int, seconds: Int) =
            ChainLink(position, "T$position", null, TimerCore.of(TimerPlan.Steps(listOf(Step("Go", seconds, true))), groupId = "day0.item$position", exerciseId = "x$position"), 1_000)
        val core = chain(card(0, 3), card(1, 4), card(2, 5))
        core.start(0)
        core.run(100, 4_000) // T0: 1 s get-ready + 3 s
        core.run(4_100, 6_000)
        core.skip(6_000) // T1 skipped part way
        core.run(6_100, 20_000)
        assertTrue(core.isFinished)
        val results = generateSequence { core.takeResult() }.toList()
        assertEquals(listOf("day0.item0", "day0.item2"), results.map { it.groupId })
        assertEquals(listOf(3, 5), results.map { it.exercises.single().workSeconds })
        assertEquals(listOf(1_000L, 7_000L), results.map { it.startedAtClockMs })
        assertTrue(results.all { it.completed })
        assertEquals(listOf(0, 2), core.snapshot(20_000).c().finishedPositions)
    }
}
