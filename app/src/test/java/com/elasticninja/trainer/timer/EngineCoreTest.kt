package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.DosePlannerTest
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCoreTest {
    private val ex = Exercise(id = "x", name = "X", howTo = "", kind = ExerciseKind.HOLD, defaultRepSeconds = 2.0)
    private val squat = Exercise(id = "sq", name = "Squat", howTo = "", defaultRepSeconds = 2.0, defaultRestSeconds = 45)

    private fun steps(plan: TimerPlan.Steps) = EngineCore(StepCompiler.compile(ex, plan, "g1"), readyMs = 0)
    private fun reps(sets: Int, reps: Int, perSide: Boolean = false, override: TimingOverride? = null) =
        EngineCore(StepCompiler.compile(squat, TimerPlan.Reps(sets, reps, perSide), override, "g2"), EngineCore.REP_READY_MS)

    private fun TimerCore.collect(from: Long, to: Long, step: Long = 100): List<Pair<Long, TimerCue>> {
        val out = mutableListOf<Pair<Long, TimerCue>>()
        var t = from
        while (t <= to) { tick(t).forEach { out += t to it }; t += step }
        return out
    }

    private fun spoken(cues: List<TimerCue>) = cues.filterIsInstance<TimerCue.Speak>().map { it.text }

    private data class View(
        val index: Int, val label: String?, val isWork: Boolean, val stepLeft: Int, val totalLeft: Int,
        val finished: Boolean, val kind: StepKind?, val set: Int, val sets: Int,
    )
    private fun TimerSnapshot.view() = View(stepIndex, stepLabel, isWork, stepSecondsLeft, totalSecondsLeft, finished, stepKind, setNumber, totalSets)

    @Test fun replaysEveryStepsRowOfTheDoseTableLikeStepClock() {
        var checked = 0
        for (r in DosePlannerTest().table) {
            val plan = DosePlanner.plan(r.key, r.dose) as? TimerPlan.Steps ?: continue
            val clock = StepClock(plan)
            val core = steps(plan)
            val name = "${r.key} / ${r.dose}"
            assertEquals(name, clock.start(0), core.start(0).filter { it !is TimerCue.Speak })
            assertEquals(name, clock.snapshot(0).view(), core.snapshot(0).view())
            var t = 0L
            while (t <= clock.totalMs + 1_000) {
                t += 100
                assertEquals("$name at $t", clock.tick(t), core.tick(t).filter { it !is TimerCue.Speak && it !is TimerCue.Rep })
                assertEquals("$name at $t", clock.snapshot(t).view(), core.snapshot(t).view())
            }
            assertTrue(name, core.isFinished)
            assertFalse(name, core.isRunning)
            checked++
        }
        assertEquals(33, checked)
    }

    @Test fun ofRoutesRepsToTheEngineCoreAndUsesTheSavedOverride() {
        assertThrows(IllegalArgumentException::class.java) { TimerCore.of(TimerPlan.Reps(3, 10, false)) }
        assertTrue(TimerCore.of(TimerPlan.Steps(listOf(com.elasticninja.trainer.engine.Step("Go", 5, true)))) is StepClock)
        assertTrue(TimerCore.of(TimerPlan.CountUp(60), squat) is StepClock)
        val core = TimerCore.of(TimerPlan.Reps(2, 3, false), squat, mapOf("p:sq" to TimingOverride(restSeconds = 30)), "p")
        assertTrue(core is EngineCore)
        core.start(0)
        assertEquals(30, core.snapshot(0).restSeconds)
        // No override: the 20 s default rest between rep sets, not the exercise's 45 s.
        val plain = TimerCore.of(TimerPlan.Reps(2, 3, false), squat)
        plain.start(0)
        assertEquals(StepCompiler.DEFAULT_REP_REST_SECONDS, plain.snapshot(0).restSeconds)
    }

    @Test fun repPlanCountsRepsAndSpeaksThemViaTheScript() {
        val core = reps(sets = 2, reps = 3)
        assertEquals(listOf("Get ready. Squat. Set 1 of 2. 3 reps."), spoken(core.start(0)))
        assertEquals(StepKind.GET_READY, core.snapshot(0).stepKind)
        val cues = core.collect(100, 5_000 + 6_000 + 20_000 + 6_000 + 500)
        val repCues = cues.map { it.second }.filterIsInstance<TimerCue.Rep>()
        assertEquals(listOf(1, 2, 3, 1, 2, 3), repCues.map { it.rep })
        assertTrue(repCues.all { it.of == 3 })
        // Each rep cue is spoken as its number, at its 2 s boundary.
        assertEquals(TimerCue.Speak("1", flush = false), cues.first { it.first == 7_000L && it.second is TimerCue.Speak }.second)
        assertEquals(TimerCue.Speak("2", flush = true), cues.first { it.first == 9_000L && it.second is TimerCue.Speak }.second)
        // Kinds in order: ready beeps, work start, reps, rest (with its beeps), work, reps, the end.
        val kinds = cues.map { it.second }.filter { it !is TimerCue.Speak }.map { it::class.simpleName }
        assertEquals(
            listOf("Beep", "Beep", "Beep", "StepChange", "Rep", "Rep", "StepChange", "Rep", "Beep", "Beep", "Beep", "StepChange", "Rep", "Rep", "Rep", "Finished"),
            kinds,
        )
        val lines = spoken(cues.map { it.second })
        assertTrue(lines.any { it.startsWith("Rest. Next:") && "last set" in it })
        assertEquals("Done.", lines.last())
        assertEquals(TimerCue.Finished, cues.last().second)
        assertTrue(core.isFinished)
    }

    @Test fun repSnapshotHasSetRepAndItemInfo() {
        val core = reps(sets = 2, reps = 3, perSide = true)
        core.start(0)
        core.tick(5_000 + 2_000)
        val s = core.snapshot(7_000)
        assertEquals("Set 1 of 2, left side", s.stepLabel)
        assertEquals(StepKind.WORK, s.stepKind)
        assertEquals(1, s.rep)
        assertEquals(3, s.targetReps)
        assertEquals(1 to 4, s.setNumber to s.totalSets)
        assertEquals(0 to 2, s.itemIndex to s.itemCount)
        assertEquals("sq", s.exerciseId)
        assertTrue(s.restAdjustable)
    }

    @Test fun skipAndPreviousMoveBetweenSteps() {
        val plan = DosePlanner.plan("x", "3 × 30 sec") as TimerPlan.Steps
        val core = steps(plan)
        core.start(0)
        assertEquals("Get ready", core.snapshot(0).stepLabel)
        val skipped = core.skip(1_000)
        assertEquals(TimerCue.StepChange(1, true), skipped.first())
        assertEquals("Set 1 of 3", core.snapshot(1_000).stepLabel)
        core.skip(2_000)
        assertEquals("Rest", core.snapshot(2_000).stepLabel)
        core.skip(3_000)
        assertEquals("Set 2 of 3", core.snapshot(3_000).stepLabel)
        // Right after a step starts, previous goes back to the step before the last item.
        core.previous(3_500)
        assertEquals("Set 1 of 3", core.snapshot(3_500).stepLabel)
        // Later in a step, previous restarts it.
        core.tick(10_000)
        core.previous(10_000)
        assertEquals(30, core.snapshot(10_000).stepSecondsLeft)
        // Skipping through to the end finishes the run once.
        repeat(10) { core.skip(11_000) }
        assertTrue(core.isFinished)
        assertFalse(core.isRunning)
        assertNull(core.msUntilNextCue(11_000))
    }

    @Test fun skipWhilePausedStaysPaused() {
        val core = reps(sets = 2, reps = 3)
        core.start(0)
        core.stop(1_000)
        core.skip(2_000)
        val s = core.snapshot(50_000)
        assertFalse(s.running)
        assertEquals(6, s.stepSecondsLeft)
    }

    @Test fun restEditBetweenRepSetsPersistsAndAppliesLive() {
        val core = reps(sets = 2, reps = 3)
        core.start(0)
        core.collect(100, 11_000) // through set 1 into the rest
        assertEquals(StepKind.REST, core.snapshot(11_000).stepKind)
        assertEquals(RestEdit("sq", 30, persist = true), core.adjustRest(10, 11_000).edit)
        assertEquals(30, core.snapshot(11_000).restSeconds)
        assertEquals(30, core.snapshot(11_000).stepSecondsLeft)
        assertEquals(RestEdit("sq", 25, persist = true), core.adjustRest(-5, 11_000).edit)
        assertEquals(RestEdit("sq", 0, persist = true), core.adjustRest(-100, 11_000).edit)
    }

    @Test fun restEditDuringTheSwitchBetweenSidesDoesNotPersist() {
        val core = reps(sets = 1, reps = 2, perSide = true)
        core.start(0)
        core.collect(100, 5_000 + 4_000)
        assertEquals(StepKind.SWITCH, core.snapshot(9_000).stepKind)
        assertEquals(RestEdit("sq", 30, persist = false), core.adjustRest(10, 9_000).edit)
    }

    @Test fun restEditDuringCompiledNonWorkRestsDoesNotPersist() {
        val each = steps(DosePlanner.plan("x", "2 × 30 sec each") as TimerPlan.Steps)
        each.start(0)
        assertNull("Get ready is a standalone hold with no rest", each.adjustRest(10, 0).edit)
        each.skip(0) // Set 1, first side
        each.skip(0) // Switch sides
        assertEquals(StepKind.SWITCH, each.snapshot(0).stepKind)
        assertEquals(false, each.adjustRest(5, 0).edit?.persist)
        each.skip(0) // second side
        each.skip(0) // Rest between timed sets: the page's timing, not the rep rest
        assertEquals(StepKind.REST, each.snapshot(0).stepKind)
        assertEquals(false, each.adjustRest(5, 0).edit?.persist)

        val easy = steps(DosePlanner.plan("x", "3 × 30 sec, 30 sec easy") as TimerPlan.Steps)
        easy.start(0)
        easy.skip(0)
        easy.skip(0)
        assertEquals(StepKind.EASY, easy.snapshot(0).stepKind)
        assertEquals(false, easy.adjustRest(5, 0).edit?.persist)
    }

    @Test fun resultIsGivenOncePerRunAndAgainAfterARestart() {
        val core = reps(sets = 2, reps = 3)
        core.start(0)
        assertNull(core.takeResult())
        core.collect(100, 40_000)
        assertTrue(core.isFinished)
        val result = core.takeResult()!!
        assertEquals("g2", result.groupId)
        assertEquals("sq", result.exerciseId)
        assertTrue(result.completed)
        assertEquals(listOf(ExerciseLog("sq", 2, 6, 12, skipped = false)), result.exercises)
        assertEquals(32, result.activeSeconds)
        assertNull(core.takeResult())
        // Starting after the end runs again from zero, with a fresh result.
        assertEquals("Get ready. Squat. Set 1 of 2. 3 reps.", spoken(core.start(50_000)).single())
        assertFalse(core.isFinished)
        assertEquals(0L, core.snapshot(50_000).elapsedMs)
        core.skip(50_000)
        repeat(4) { core.skip(50_000) }
        assertTrue(core.isFinished)
        assertFalse(core.takeResult()!!.completed)
        assertNull(core.takeResult())
    }

    @Test fun nextCueIsTheNextRepOrWholeSecond() {
        val core = reps(sets = 1, reps = 3)
        core.start(0)
        assertEquals(1_000L, core.msUntilNextCue(0))
        assertEquals(400L, core.msUntilNextCue(4_600))
        core.tick(5_000)
        assertEquals(1_000L, core.msUntilNextCue(5_000)) // 6 s left: next whole second before the 2 s rep
        core.stop(5_500)
        assertNull(core.msUntilNextCue(5_500))
    }

    @Test fun nextCueAfterAStopStartCycleComesFromTheTimeLeftAtPause() {
        val core = reps(sets = 1, reps = 3)
        core.start(0)
        core.tick(5_000)
        val before = core.msUntilNextCue(5_500)!!
        core.stop(5_500)
        assertNull(core.msUntilNextCue(30_000))
        core.start(60_000)
        assertEquals(before, core.msUntilNextCue(60_000))
        assertEquals(before - 100, core.msUntilNextCue(60_100))
    }

    @Test fun beforeStartAndAfterResetTheFirstStepShowsItsOwnTime() {
        val repRun = reps(sets = 2, reps = 3)
        assertEquals(StepKind.GET_READY, repRun.snapshot(0).stepKind)
        assertEquals(5, repRun.snapshot(0).stepSecondsLeft) // the 5 s Get ready, not the 6 s of work
        repRun.start(0)
        repRun.collect(100, 9_000)
        repRun.reset()
        assertEquals(5, repRun.snapshot(9_000).stepSecondsLeft)
        assertEquals("Get ready", repRun.snapshot(9_000).stepLabel)

        val single = steps(DosePlanner.plan("x", "30 sec") as TimerPlan.Steps)
        assertEquals(30, single.snapshot(0).stepSecondsLeft)
        val multi = steps(DosePlanner.plan("x", "3 × 30 sec") as TimerPlan.Steps)
        assertEquals(5, multi.snapshot(0).stepSecondsLeft) // the plan's own Get ready step
    }

    @Test fun aStepChangeCrossedByARestEditIsReturnedAtOnce() {
        val core = reps(sets = 2, reps = 3)
        core.start(0)
        core.collect(100, 26_000) // rest began at 11 s; 15 s of it are gone
        val change = core.adjustRest(-10, 26_000) // 10 s, shorter than the elapsed 15 s: ends now
        assertEquals(10, change.edit?.restSeconds)
        assertTrue(change.cues.any { it is TimerCue.StepChange && it.isWork })
        assertEquals(StepKind.WORK, core.snapshot(26_000).stepKind)
        assertEquals(emptyList<TimerCue>(), core.tick(26_000).filter { it is TimerCue.StepChange })
    }

    @Test fun snapshotAndNextCueNeverHoldCuesBack() {
        val core = reps(sets = 1, reps = 3)
        core.start(0)
        core.snapshot(6_000)
        assertEquals(0L, core.msUntilNextCue(6_000)) // projected past the end of Get ready
        // The step change crossed is still returned by the next tick, not swallowed by snapshot.
        assertTrue(core.tick(6_000).any { it is TimerCue.StepChange })
    }

    @Test fun restDeltaIsClampedWithoutOverflow() {
        val core = reps(sets = 2, reps = 3)
        core.start(0)
        assertEquals(StepCompiler.MAX_REST_SECONDS, core.adjustRest(Int.MAX_VALUE, 0).edit?.restSeconds)
        assertEquals(0, core.adjustRest(Int.MIN_VALUE, 0).edit?.restSeconds)
        assertNull(TimerCore.restDelta(null))
        assertNull(TimerCore.restDelta(0))
        assertEquals(600, TimerCore.restDelta(Int.MAX_VALUE))
        assertEquals(-600, TimerCore.restDelta(Int.MIN_VALUE))
        assertEquals(15, TimerCore.restDelta(15))
    }

    @Test fun previousDuringGetReadyDoesNotSkipToWork() {
        val repRun = reps(sets = 2, reps = 3)
        repRun.start(0)
        repRun.tick(3_000)
        assertEquals(emptyList<TimerCue>(), repRun.previous(3_000))
        assertEquals(StepKind.GET_READY, repRun.snapshot(3_000).stepKind)
        assertEquals(2, repRun.snapshot(3_000).stepSecondsLeft)

        // A compiled plan's Get ready step is item 0: previous restarts it.
        val multi = steps(DosePlanner.plan("x", "3 × 30 sec") as TimerPlan.Steps)
        multi.start(0)
        multi.tick(3_000)
        multi.previous(3_000)
        assertEquals("Get ready", multi.snapshot(3_000).stepLabel)
        assertEquals(5, multi.snapshot(3_000).stepSecondsLeft)
    }

    @Test fun previousGraceIsTwoSecondsExactly() {
        fun atSet2(after: Long): String? {
            val core = steps(DosePlanner.plan("x", "3 × 30 sec") as TimerPlan.Steps)
            core.start(0)
            core.skip(0); core.skip(0); core.skip(0) // Set 2 of 3 starts at 0
            core.tick(after)
            core.previous(after)
            return core.snapshot(after).stepLabel
        }
        assertEquals("Set 1 of 3", atSet2(2_000)) // within the grace: back to the previous step
        assertEquals("Set 2 of 3", atSet2(2_001)) // past it: restart this one
    }

    @Test fun wakeLockCoversTheTimeLeftPlusAMarginOnlyWhileRunning() {
        val core = reps(sets = 2, reps = 3)
        assertNull(TimerCore.wakeLockMsFor(core.snapshot(0)))
        core.start(0)
        assertEquals(37_000L + TimerCore.WAKE_LOCK_MARGIN_MS, TimerCore.wakeLockMsFor(core.snapshot(0)))
        core.collect(100, 12_000) // in the 20 s rest
        core.adjustRest(300, 12_000)
        // 300 s more rest: the lock must be re-acquired for the longer run.
        assertEquals(37_000L - 12_000 + 300_000 + TimerCore.WAKE_LOCK_MARGIN_MS, TimerCore.wakeLockMsFor(core.snapshot(12_000)))
        core.stop(12_000)
        assertNull(TimerCore.wakeLockMsFor(core.snapshot(12_000)))
    }
}
