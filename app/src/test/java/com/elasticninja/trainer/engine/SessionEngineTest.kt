package com.elasticninja.trainer.engine

import com.elasticninja.trainer.engine.EngineEvent.Countdown
import com.elasticninja.trainer.engine.EngineEvent.Finished
import com.elasticninja.trainer.engine.EngineEvent.PhaseStarted
import com.elasticninja.trainer.engine.EngineEvent.Rep
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEngineTest {

    private val squat = Exercise(id = "squat", name = "Squat", howTo = "")
    private val lunge = Exercise(id = "lunge", name = "Lunge", howTo = "")
    private val plank = Exercise(id = "plank", name = "Plank", howTo = "", kind = ExerciseKind.HOLD)

    private fun reps(ex: Exercise = squat, sets: Int = 1, reps: Int = 3, repSeconds: Double = 2.0, rest: Int = 10) =
        PlanItem(ex, sets, reps, 0, repSeconds, rest)

    private fun hold(sets: Int = 1, seconds: Int = 10, rest: Int = 10) =
        PlanItem(plank, sets, 0, seconds, 3.0, rest)

    /** Engine started at 0 with READY already skipped, so WORK of item 0 begins at t=0. */
    private fun working(vararg plan: PlanItem): SessionEngine =
        SessionEngine(plan.toList(), readyMs = 0).also { it.start(0) }

    @Test fun readyCountsDownThenStartsWork() {
        val e = SessionEngine(listOf(reps()), readyMs = 5_000)
        assertEquals(listOf(PhaseStarted(Phase.READY, reps(), 1)), e.start(1_000))
        assertEquals(emptyList<EngineEvent>(), e.tick(2_999))
        assertEquals(listOf(Countdown(3)), e.tick(3_000))
        assertEquals(listOf(Countdown(2), Countdown(1)), e.tick(5_000))
        assertEquals(listOf(PhaseStarted(Phase.WORK, reps(), 1)), e.tick(6_000))
        assertEquals(Phase.WORK, e.state.phase)
    }

    @Test fun repEventsFireAtExactBoundaries() {
        val e = working(reps(reps = 3, repSeconds = 2.0))
        assertEquals(emptyList<EngineEvent>(), e.tick(1_999))
        assertEquals(listOf(Rep(1, 3)), e.tick(2_000))
        assertEquals(1, e.state.currentRep)
        assertEquals(emptyList<EngineEvent>(), e.tick(3_999))
        assertEquals(listOf(Rep(2, 3)), e.tick(4_000))
        assertEquals(listOf(Rep(3, 3), PhaseStarted(Phase.DONE, null, 1), Finished), e.tick(6_000))
    }

    @Test fun repPaceChangeMidSetAppliesFromLastRep() {
        val e = working(reps(reps = 3, repSeconds = 2.0))
        e.tick(2_000) // rep 1 at 2s
        e.setRepSeconds(4.0)
        assertEquals(4.0, e.state.item!!.repSeconds, 0.0)
        assertEquals(emptyList<EngineEvent>(), e.tick(5_999))
        assertEquals(listOf(Rep(2, 3)), e.tick(6_000))
        assertEquals(10_000L, e.state.phaseDurationMs)
        assertEquals(emptyList<EngineEvent>(), e.tick(9_999))
        assertEquals(Rep(3, 3), e.tick(10_000).first())
    }

    @Test fun fasterPaceWhoseBoundaryPassedFiresOneRepNow() {
        val e = working(reps(reps = 5, repSeconds = 2.0))
        e.tick(1_900)
        e.setRepSeconds(0.5)
        assertEquals(listOf(Rep(1, 5)), e.tick(1_900))
        assertEquals(emptyList<EngineEvent>(), e.tick(2_399))
        assertEquals(listOf(Rep(2, 5)), e.tick(2_400))
    }

    @Test fun holdCountsDownLastThreeSeconds() {
        val e = working(hold(seconds = 10))
        assertEquals(emptyList<EngineEvent>(), e.tick(6_999))
        assertEquals(listOf(Countdown(3)), e.tick(7_000))
        assertEquals(listOf(Countdown(2)), e.tick(8_000))
        assertEquals(listOf(Countdown(1)), e.tick(9_000))
        assertEquals(listOf(PhaseStarted(Phase.DONE, null, 1), Finished), e.tick(10_000))
        assertEquals(1, e.logs().single().repsCompleted)
        assertEquals(10, e.logs().single().workSeconds)
    }

    @Test fun noRestAfterFinalSetAndRestBetweenItemsUsesFinishingItem() {
        val a = reps(sets = 1, reps = 1, repSeconds = 1.0, rest = 7)
        val b = reps(ex = lunge, sets = 1, reps = 1, repSeconds = 1.0, rest = 99)
        val e = working(a, b)
        val ev = e.tick(1_000)
        assertEquals(PhaseStarted(Phase.REST, a, 1), ev.last())
        assertEquals(7_000L, e.state.phaseDurationMs)
        val end = e.tick(9_000)
        assertEquals(
            listOf(Countdown(3), Countdown(2), Countdown(1), PhaseStarted(Phase.WORK, b, 1), Rep(1, 1),
                PhaseStarted(Phase.DONE, null, 1), Finished),
            end,
        )
    }

    @Test fun zeroRestGoesStraightToNextWork() {
        val e = working(reps(sets = 2, reps = 1, repSeconds = 1.0, rest = 0))
        assertEquals(listOf(Rep(1, 1), PhaseStarted(Phase.WORK, reps(sets = 2, reps = 1, repSeconds = 1.0, rest = 0), 2)),
            e.tick(1_000))
        assertEquals(2, e.state.setNumber)
    }

    @Test fun oneBigTickEmitsEveryEventInOrder() {
        val a = reps(sets = 2, reps = 2, repSeconds = 1.0, rest = 3)
        val e = SessionEngine(listOf(a), readyMs = 3_000)
        e.start(0)
        val ev = e.tick(60_000)
        val expected = listOf(
            Countdown(2), Countdown(1), // Countdown(3) fired at start (READY is exactly 3 s)
            PhaseStarted(Phase.WORK, a, 1), Rep(1, 2), Rep(2, 2),
            PhaseStarted(Phase.REST, a, 1), Countdown(3), Countdown(2), Countdown(1),
            PhaseStarted(Phase.WORK, a, 2), Rep(1, 2), Rep(2, 2),
            PhaseStarted(Phase.DONE, null, 2), Finished,
        )
        assertEquals(expected, ev)
        assertEquals(7_000L, e.state.sessionElapsedMs) // 2 + 3 + 2, READY excluded
        assertEquals(4, e.logs().single().repsCompleted)
    }

    @Test fun pauseFreezesTimeAndExcludesItFromSessionTotal() {
        val e = working(reps(reps = 5, repSeconds = 2.0))
        e.tick(1_000)
        e.pause(1_000)
        assertTrue(e.state.paused)
        assertEquals(emptyList<EngineEvent>(), e.tick(50_000))
        e.resume(51_000)
        assertEquals(emptyList<EngineEvent>(), e.tick(51_999))
        assertEquals(listOf(Rep(1, 5)), e.tick(52_000))
        assertEquals(2_000L, e.state.sessionElapsedMs)
    }

    @Test fun eventsDueAtPauseAreDeliveredAfterResume() {
        val e = working(reps(reps = 5, repSeconds = 2.0))
        e.pause(2_500)
        assertEquals(1, e.state.currentRep)
        assertEquals(emptyList<EngineEvent>(), e.tick(3_000))
        e.resume(10_000)
        assertEquals(listOf(Rep(1, 5)), e.tick(10_000))
    }

    @Test fun skipInWorkLogsPartialRepsAndGoesToRest() {
        val a = reps(sets = 2, reps = 5, repSeconds = 1.0, rest = 10)
        val e = working(a)
        e.tick(2_500)
        assertEquals(listOf(PhaseStarted(Phase.REST, a, 1)), e.skip(2_500))
        val log = e.logs().single()
        assertEquals(0, log.setsCompleted)
        assertEquals(2, log.repsCompleted)
        assertTrue(log.skipped)
    }

    @Test fun skipInReadyAndRestStartsNextWork() {
        val a = reps(sets = 2, reps = 1, repSeconds = 1.0, rest = 30)
        val e = SessionEngine(listOf(a), readyMs = 5_000)
        e.start(0)
        assertEquals(listOf(PhaseStarted(Phase.WORK, a, 1)), e.skip(1_000))
        e.tick(2_000)
        assertEquals(Phase.REST, e.state.phase)
        assertEquals(listOf(PhaseStarted(Phase.WORK, a, 2)), e.skip(4_000))
        assertEquals(listOf(Rep(1, 1), PhaseStarted(Phase.DONE, null, 2), Finished), e.tick(5_000))
        assertEquals(4_000L, e.state.sessionElapsedMs) // from the skipped READY at 1 s to DONE at 5 s
    }

    @Test fun skipLastWorkFinishes() {
        val e = working(reps(reps = 5))
        assertEquals(listOf(PhaseStarted(Phase.DONE, null, 1), Finished), e.skip(100))
        assertEquals(emptyList<EngineEvent>(), e.skip(200))
    }

    @Test fun previousEarlyGoesToPreviousItem() {
        val a = reps(sets = 1, reps = 1, repSeconds = 1.0, rest = 0)
        val b = reps(ex = lunge, sets = 2, reps = 4, repSeconds = 1.0, rest = 0)
        val e = working(a, b)
        e.tick(1_000) // a done, b set 1 started at 1s
        assertEquals(1, e.state.itemIndex)
        assertEquals(listOf(Rep(1, 4)), e.tick(2_500)) // 1.5 s into b: still within the 2 s grace
        assertEquals(listOf(PhaseStarted(Phase.WORK, a, 1)), e.previous(2_500))
        assertEquals(0, e.state.itemIndex)
        e.tick(3_500) // redo a
        e.tick(3_500 + 8_000) // b both sets
        val logs = e.logs()
        assertEquals(1, logs[0].repsCompleted) // not double-counted
        assertEquals(1, logs[0].setsCompleted)
        assertEquals(8, logs[1].repsCompleted)
        assertFalse(logs[1].skipped)
    }

    @Test fun previousAfterProgressRestartsCurrentItem() {
        val a = reps(sets = 1, reps = 1, repSeconds = 1.0, rest = 0)
        val b = reps(ex = lunge, sets = 2, reps = 4, repSeconds = 1.0, rest = 0)
        val e = working(a, b)
        e.tick(1_000 + 4_000 + 1_000) // b set 1 done, set 2 one rep in
        assertEquals(2, e.state.setNumber)
        assertEquals(listOf(PhaseStarted(Phase.WORK, b, 1)), e.previous(6_000))
        assertEquals(1, e.state.itemIndex)
        assertEquals(0, e.logs()[1].repsCompleted)
        e.tick(14_000)
        assertEquals(8, e.logs()[1].repsCompleted)
        assertEquals(2, e.logs()[1].setsCompleted)
    }

    @Test fun previousAtFirstItemRestartsIt() {
        val a = reps(sets = 1, reps = 5, repSeconds = 1.0)
        val e = working(a)
        e.tick(1_000)
        assertEquals(listOf(PhaseStarted(Phase.WORK, a, 1)), e.previous(1_500))
        assertEquals(0, e.state.currentRep)
        assertEquals(0, e.state.itemIndex)
    }

    @Test fun clampsAreApplied() {
        val e = working(reps(reps = 100))
        e.setRepSeconds(0.1)
        assertEquals(0.5, e.state.item!!.repSeconds, 0.0)
        e.setRepSeconds(99.0)
        assertEquals(30.0, e.state.item!!.repSeconds, 0.0)
        e.setRestSeconds(-5)
        assertEquals(0, e.state.item!!.restSeconds)
        e.setRestSeconds(10_000)
        assertEquals(600, e.state.item!!.restSeconds)
    }

    @Test fun setRestDuringRestAppliesToRunningRest() {
        val a = reps(sets = 2, reps = 1, repSeconds = 1.0, rest = 60)
        val e = working(a)
        e.tick(1_000)
        e.tick(11_000) // 10 s into rest
        e.setRestSeconds(20)
        assertEquals(20_000L, e.state.phaseDurationMs)
        assertEquals(listOf(Countdown(3)), e.tick(18_000))
        e.setRestSeconds(5) // already elapsed: ends on next tick, no stale countdowns
        assertEquals(listOf(PhaseStarted(Phase.WORK, a.copy(restSeconds = 5), 2)), e.tick(18_001))
    }

    @Test fun estimatedRemainingEqualsPlanAtStartAndShrinks() {
        val a = reps(sets = 2, reps = 3, repSeconds = 2.0, rest = 10) // 6 + 10 + 6
        val b = hold(sets = 1, seconds = 20, rest = 30)                // a's rest 10, then 20; none after the end
        val e = SessionEngine(listOf(a, b), readyMs = 5_000)
        e.start(0)
        val plan = 5_000L + 6_000 + 10_000 + 6_000 + 10_000 + 20_000
        assertEquals(plan, e.state.estimatedRemainingMs)
        e.tick(8_000)
        assertEquals(plan - 8_000, e.state.estimatedRemainingMs)
        e.tick(30_000)
        assertEquals(plan - 30_000, e.state.estimatedRemainingMs)
        e.tick(plan)
        assertEquals(0L, e.state.estimatedRemainingMs)
        assertEquals(Phase.DONE, e.state.phase)
    }

    @Test fun estimatedRemainingUsesLiveTimings() {
        val e = working(reps(sets = 2, reps = 3, repSeconds = 2.0, rest = 10))
        assertEquals(22_000L, e.state.estimatedRemainingMs)
        e.setRepSeconds(1.0)
        e.setRestSeconds(0)
        assertEquals(6_000L, e.state.estimatedRemainingMs)
    }

    @Test fun workSecondsCountActiveWorkOnly() {
        val e = working(reps(sets = 2, reps = 2, repSeconds = 1.5, rest = 30))
        e.tick(60_000)
        e.tick(70_000)
        val log = e.logs().single()
        assertEquals(6, log.workSeconds)
        assertEquals(2, log.setsCompleted)
        assertFalse(log.skipped)
    }
}
