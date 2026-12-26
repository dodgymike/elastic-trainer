package com.elasticninja.trainer.engine

import com.elasticninja.trainer.engine.EngineEvent.Countdown
import com.elasticninja.trainer.engine.EngineEvent.PhaseStarted
import com.elasticninja.trainer.engine.EngineEvent.Rep
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.TimingOverride
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test fun countdownFiresOnlyInStepsOfThreeSecondsOrMore() {
        val engine = SessionEngine(
            StepCompiler.compile(ex, TimerPlan.Steps(listOf(Step("a", 2, true), Step("b", 3, true)))), readyMs = 0,
        )
        val events = engine.start(0) + (1..5).flatMap { engine.tick(it * 1_000L) }
        assertEquals(listOf(Countdown(3), Countdown(2), Countdown(1)), events.filterIsInstance<Countdown>())
        assertFalse(events.subList(0, events.indexOfFirst { it is PhaseStarted && it.item?.label == "b" }).any { it is Countdown })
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
}
