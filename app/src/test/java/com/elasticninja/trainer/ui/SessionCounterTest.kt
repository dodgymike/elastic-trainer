package com.elasticninja.trainer.ui

import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.ui.session.SessionText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionCounterTest {

    private fun item(id: String, side: String? = null, sets: Int = 2) =
        PlanItem(Exercise(id, id, "how", perSide = side != null), sets, 10, 0, 3.0, 30, side)

    private val plan = listOf(item("a"), item("b", "left"), item("b", "right"), item("c"))

    private fun state(phase: Phase, index: Int, set: Int, paused: Boolean = false) = EngineState(
        phase = phase, itemIndex = index, itemCount = plan.size, item = plan[index], nextItem = plan.getOrNull(index + 1),
        setNumber = set, totalSets = plan[index].sets, currentRep = 0, targetReps = 10,
        phaseElapsedMs = 0, phaseDurationMs = 0, sessionElapsedMs = 0, estimatedRemainingMs = 0, paused = paused,
    )

    @Test fun counterCountsSidePairOnce() {
        assertEquals("Exercise 1 of 3", SessionText.exerciseCounter(plan, state(Phase.WORK, 0, 1)))
        assertEquals("Exercise 2 of 3", SessionText.exerciseCounter(plan, state(Phase.WORK, 1, 1)))
        assertEquals("Exercise 2 of 3", SessionText.exerciseCounter(plan, state(Phase.WORK, 2, 1)))
        assertEquals("Exercise 3 of 3", SessionText.exerciseCounter(plan, state(Phase.WORK, 3, 2)))
    }

    @Test fun restBetweenExercisesShowsTheNextOne() {
        assertEquals(0, SessionText.shownIndex(state(Phase.REST, 0, 1)))  // between sets
        assertEquals(1, SessionText.shownIndex(state(Phase.REST, 0, 2)))  // before "b"
        assertEquals("Exercise 2 of 3", SessionText.exerciseCounter(plan, state(Phase.REST, 0, 2)))
        assertEquals("Exercise 3 of 3", SessionText.exerciseCounter(plan, state(Phase.REST, 2, 2)))
    }

    @Test fun oneLabelWhenPaused() {
        assertEquals("Paused · Rest", SessionText.phaseLabel(Phase.REST, paused = true))
        assertEquals("Paused · Work", SessionText.phaseLabel(Phase.WORK, paused = true))
        assertEquals("Rest", SessionText.phaseLabel(Phase.REST, paused = false))
        assertEquals("Get ready", SessionText.phaseLabel(Phase.READY, paused = false))
        assertNull(SessionText.phaseLabel(Phase.WORK, paused = false))
    }

    @Test fun restStepperHiddenOnlyForZeroRestSingleSet() {
        assertFalse(SessionText.showRestStepper(item("a", sets = 1), 0))
        assertTrue(SessionText.showRestStepper(item("a", sets = 2), 0))
        assertTrue(SessionText.showRestStepper(item("a", sets = 1), 30))
    }
}
