package com.elasticninja.trainer.engine

import com.elasticninja.trainer.engine.EngineEvent.Countdown
import com.elasticninja.trainer.engine.EngineEvent.PhaseStarted
import com.elasticninja.trainer.engine.EngineEvent.Rep
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StepCompilerTest {
    private val ex = Exercise(id = "x", name = "X", howTo = "", defaultRepSeconds = 2.0, defaultRestSeconds = 45)

    private data class Seg(val label: String, val seconds: Int, val isWork: Boolean, val kind: StepKind)

    /** Runs a compiled plan on an injected clock, one tick per second, and reads back each phase as a step. */
    private fun replay(steps: List<Step>): List<Seg> {
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        val engine = SessionEngine(plan, readyMs = 0)
        assertEquals(steps.sumOf { it.seconds } * 1000L, engine.state.estimatedRemainingMs)
        val starts = mutableListOf<Pair<Long, Triple<String, StepKind, Boolean>>>()
        var doneAt = -1L
        fun read(now: Long, events: List<EngineEvent>) {
            for (e in events) {
                if (e !is PhaseStarted) continue
                when (e.phase) {
                    Phase.WORK -> starts += now to Triple(e.item!!.label!!, e.item!!.stepKind!!, true)
                    Phase.REST -> starts += now to Triple(e.item!!.restLabel!!, e.item!!.restKind!!, false)
                    Phase.DONE -> doneAt = now
                    Phase.READY -> error("READY must be skipped")
                }
            }
        }
        read(0, engine.start(0))
        var now = 0L
        while (doneAt < 0 && now < 3_600_000) { now += 1_000; read(now, engine.tick(now)) }
        assertEquals(steps.sumOf { it.seconds } * 1000L, doneAt)
        assertEquals(doneAt, engine.state.sessionElapsedMs)
        val ends = starts.drop(1).map { it.first } + doneAt
        return starts.zip(ends) { (at, s), end ->
            val (label, kind, phaseWork) = s
            // A standalone non-work hold runs in WORK phase; its kind says it is not work.
            Seg(label, ((end - at) / 1000).toInt(), phaseWork && kind.isWork, kind)
        }
    }

    @Test fun everyStepsPlanInThePageReplaysWithTheSameLabelsSecondsAndWork() {
        var checked = 0
        for (r in DosePlannerTest().table) {
            val p = DosePlanner.plan(r.key, r.dose) as? TimerPlan.Steps ?: continue
            assertEquals("${r.key} / ${r.dose}", p.steps.map { Seg(it.label, it.seconds, it.isWork, it.kind) }, replay(p.steps))
            checked++
        }
        assertEquals(33, checked) // every Steps row in the 72-row table
    }

    @Test fun nonWorkStepsBecomeRestsExceptWhenLeadingOrTrailing() {
        val steps = (DosePlanner.plan("inter", "5 × 30 sec hard, 90 sec easy") as TimerPlan.Steps).steps
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf(StepKind.GET_READY, StepKind.WORK, StepKind.WORK, StepKind.WORK, StepKind.WORK, StepKind.WORK, StepKind.EASY),
            plan.map { it.stepKind })
        assertEquals(listOf(0, 90, 90, 90, 90, 0, 0), plan.map { it.restSeconds })
        assertEquals("Easy 5 of 5", plan.last().label)
        assertEquals(90, plan.last().holdSeconds)
        assertTrue(plan.all { it.exercise.kind == ExerciseKind.HOLD && it.sets == 1 })
    }

    @Test fun singleGoStartsAtOnceWithNoReadyEvent() {
        val engine = SessionEngine(StepCompiler.compile(ex, DosePlanner.plan("warm", "4 min") as TimerPlan.Steps), readyMs = 0)
        val first = engine.start(0)
        assertEquals(1, first.size)
        assertEquals(Phase.WORK, (first.single() as PhaseStarted).phase)
        assertEquals("Go", engine.state.item!!.label)
        assertEquals(240_000L, engine.state.phaseDurationMs)
    }

    @Test fun oneTwoAndThreeSecondStepsGiveTheCountdownsThatFit() {
        val engine = SessionEngine(
            StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("a", 1, true), Step("b", 2, true), Step("c", 3, true)))), readyMs = 0,
        )
        val events = engine.start(0) + (1..6).flatMap { engine.tick(it * 1_000L) }
        assertEquals(listOf(1, 2, 1, 3, 2, 1), events.filterIsInstance<Countdown>().map { it.secondsLeft })
    }

    @Test fun nonWorkStepOverTheRestClampStandsAlone() {
        val steps = listOf(Step("a", 30, true), Step("long", 601, false), Step("b", 30, true), Step("max", 600, false), Step("c", 30, true))
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf("a", "long", "b", "c"), plan.map { it.label })
        assertEquals(listOf(0, 0, 600, 0), plan.map { it.restSeconds })
        assertEquals(601, plan[1].holdSeconds)
        assertEquals(StepKind.REST, plan[1].stepKind)
        assertEquals(steps.map { Seg(it.label, it.seconds, it.isWork, it.kind) }, replay(steps))
    }

    @Test fun zeroSecondNonWorkStepIsDropped() {
        val steps = listOf(Step("g", 0, false, StepKind.GET_READY), Step("a", 30, true), Step("r", 0, false), Step("b", 30, true), Step("e", 0, false, StepKind.EASY))
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf("a", "b"), plan.map { it.label })
        assertEquals(listOf(0, 0), plan.map { it.restSeconds })
        assertEquals(listOf(null, null), plan.map { it.restLabel })
    }

    @Test fun consecutiveNonWorkStepsGiveARestThenAStandaloneHold() {
        val steps = listOf(Step("a", 10, true), Step("r", 5, false), Step("s", 6, false, StepKind.SWITCH), Step("b", 10, true))
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf("a", "s", "b"), plan.map { it.label })
        assertEquals(listOf("r", null, null), plan.map { it.restLabel })
        assertEquals(listOf(StepKind.WORK, StepKind.SWITCH, StepKind.WORK), plan.map { it.stepKind })
        assertEquals(steps.map { Seg(it.label, it.seconds, it.isWork, it.kind) }, replay(steps))
    }

    @Test fun leadingNonWorkThenAnotherNonWorkBothStandAlone() {
        val steps = listOf(Step("g", 5, false, StepKind.GET_READY), Step("r", 6, false), Step("a", 10, true))
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf("g", "r", "a"), plan.map { it.label })
        assertEquals(listOf(StepKind.GET_READY, StepKind.REST, StepKind.WORK), plan.map { it.stepKind })
        assertTrue(plan.all { it.restSeconds == 0 && it.restLabel == null })
        assertEquals(steps.map { Seg(it.label, it.seconds, it.isWork, it.kind) }, replay(steps))
    }

    @Test fun nonWorkStepsWithNoWorkAfterThemStandAlone() {
        val steps = listOf(Step("a", 10, true), Step("r", 5, false), Step("e", 7, false, StepKind.EASY))
        val plan = StepCompiler.compile(ex, TimerPlan.Steps(steps))
        assertEquals(listOf("a", "r", "e"), plan.map { it.label })
        assertEquals(steps.map { Seg(it.label, it.seconds, it.isWork, it.kind) }, replay(steps))
    }

    @Test fun skipGetReadyAndPreviousWithinTheGraceWindowOnACompiledPlan() {
        val plan = StepCompiler.compile(ex, DosePlanner.plan("calfh", "4 × 30 sec") as TimerPlan.Steps)
        val engine = SessionEngine(plan, readyMs = 0)
        assertEquals(listOf(PhaseStarted(Phase.WORK, plan[0], 1)), engine.start(0))
        assertEquals(listOf(PhaseStarted(Phase.WORK, plan[1], 1)), engine.skip(1_000)) // Get ready has no rest
        assertEquals(listOf(PhaseStarted(Phase.WORK, plan[0], 1)), engine.previous(2_000)) // 1 s in: back a step
        assertEquals(listOf(PhaseStarted(Phase.WORK, plan[0], 1)), engine.previous(2_500)) // first item restarts
        engine.skip(3_000)
        assertEquals(listOf(PhaseStarted(Phase.WORK, plan[1], 1)), engine.previous(6_000)) // 3 s in: restart
        assertEquals("Set 1 of 4", engine.state.item!!.label)
        assertEquals(6_000L, engine.state.sessionElapsedMs)
    }

    @Test fun logsForAPartlySkippedCompiledPlan() {
        val plan = StepCompiler.compile(ex, DosePlanner.plan("rsq", "2 × 30 sec") as TimerPlan.Steps)
        val engine = SessionEngine(plan, readyMs = 0)
        engine.start(0)
        engine.skip(1_000)   // Get ready cut short after 1 s
        engine.tick(31_000)  // Set 1 runs in full, then its rest
        engine.skip(35_000)  // rest skipped
        engine.skip(45_000)  // Set 2 cut short after 10 s
        assertEquals(Phase.DONE, engine.state.phase)
        assertEquals(
            listOf(ExerciseLog("x", 0, 0, 1, true), ExerciseLog("x", 1, 0, 30, false), ExerciseLog("x", 0, 0, 10, true)),
            engine.logs(),
        )
    }

    @Test fun perSideRepPlanRunsLeftThenRightAndMergesReps() {
        val plan = StepCompiler.compile(ex, TimerPlan.Reps(2, 2, perSide = true))
        val engine = SessionEngine(plan, readyMs = 0)
        val events = (engine.start(0) + engine.tick(100_000)).map {
            when (it) {
                is PhaseStarted -> "${it.phase} ${it.item?.side} ${it.setNumber}"
                is Rep -> "rep ${it.rep}/${it.of}"
                is Countdown -> "cd ${it.secondsLeft}"
                EngineEvent.Finished -> "finished"
            }
        }
        val countdown = listOf("cd 3", "cd 2", "cd 1")
        val reps = listOf("rep 1/2", "rep 2/2")
        assertEquals(
            listOf("WORK left 1") + reps + "REST left 1" + countdown +
                "WORK left 2" + reps + "REST left 2" + countdown + // the switch between sides
                "WORK right 1" + reps + "REST right 1" + countdown +
                "WORK right 2" + reps + "DONE null 2" + "finished",
            events,
        )
        assertEquals((4 * 2 * 2 + 3 * 20) * 1000L, engine.state.sessionElapsedMs)
        assertEquals(listOf(ExerciseLog("x", 2, 8, 16, false)), ExerciseLogs.mergeSides(plan, engine.logs()))
    }

    @Test fun repPlanUsesRepCountingWithTwentySecondDefaultRest() {
        val plan = StepCompiler.compile(ex, TimerPlan.Reps(3, 10, perSide = false))
        assertEquals(listOf(PlanItem(ex.copy(kind = ExerciseKind.REPS), 3, 10, 30, 2.0, 20)), plan)
        val engine = SessionEngine(plan, readyMs = 0)
        val events = engine.start(0) + engine.tick(10_000_000)
        assertEquals(30, events.count { it is Rep })
        assertEquals((3 * 10 * 2 + 2 * 20) * 1000L, engine.state.sessionElapsedMs)
        assertEquals(30, engine.logs().single().repsCompleted)
    }

    @Test fun repPlanPerSideSplitsLeftThenRight() {
        val plan = StepCompiler.compile(ex, TimerPlan.Reps(2, 8, perSide = true))
        assertEquals(listOf("left", "right"), plan.map { it.side })
        assertEquals(listOf(20, 20), plan.map { it.restSeconds })
        assertTrue(plan.all { it.sets == 2 && it.reps == 8 && it.exercise.perSide })
    }

    @Test fun repPlanUserPaceAndRestStillWin() {
        val item = StepCompiler.compile(ex, TimerPlan.Reps(3, 10, perSide = false), TimingOverride(repSeconds = 4.0, restSeconds = 60)).single()
        assertEquals(4.0, item.repSeconds, 0.0)
        assertEquals(60, item.restSeconds)
        val nan = StepCompiler.compile(ex, TimerPlan.Reps(3, 10, perSide = false), TimingOverride(repSeconds = Double.NaN)).single()
        assertEquals(2.0, nan.repSeconds, 0.0)
        assertEquals(20, nan.restSeconds)
    }

    @Test fun repPlanLooksUpTheSavedOverrideForItsProgramme() {
        val saved = mapOf("d28:x" to TimingOverride(restSeconds = 50), "x" to TimingOverride(repSeconds = 5.0), "other:x" to TimingOverride(9.0, 9))
        val item = StepCompiler.compile(ex, TimerPlan.Reps(3, 10, perSide = false), saved, "d28", groupId = "g").single()
        assertEquals(5.0, item.repSeconds, 0.0) // the bare v1 pace fills the keyed gap
        assertEquals(50, item.restSeconds)
        assertEquals("g", item.groupId)
        assertEquals(20, StepCompiler.compile(ex, TimerPlan.Reps(3, 10, perSide = false), emptyMap(), "d28").single().restSeconds)
    }
}
