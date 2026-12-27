package com.elasticninja.trainer.ui

import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.ui.session.SessionText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionSidesAndPaceTest {

    private fun item(name: String, sets: Int = 2, perSide: Boolean = false, side: String? = null) = PlanItem(
        exercise = Exercise(id = name.lowercase(), name = name, howTo = "", kind = ExerciseKind.REPS, perSide = perSide),
        sets = sets, reps = 10, holdSeconds = 0, repSeconds = 3.0, restSeconds = 30, side = side,
    )

    private fun state(phase: Phase, item: PlanItem, next: PlanItem?, set: Int) = EngineState(
        phase = phase, itemIndex = 0, itemCount = 2, item = item, nextItem = next,
        setNumber = set, totalSets = item.sets, currentRep = 0, targetReps = item.reps,
        phaseElapsedMs = 0, phaseDurationMs = 30_000, sessionElapsedMs = 0, estimatedRemainingMs = 0, paused = false,
    )

    private val left = item("Side plank", perSide = true, side = "left")
    private val right = item("Side plank", perSide = true, side = "right")
    private val squats = item("Squats")

    @Test fun labelShowsSide() {
        assertEquals("Side plank · Left side", SessionText.exerciseLabel(left))
        assertEquals("Squats", SessionText.exerciseLabel(squats))
    }

    @Test fun eachSideOnlyForUnsplitPerSide() {
        assertEquals("Set 1 of 2", SessionText.setLine(left, 1, 2))
        assertEquals("Set 1 of 2 · each side", SessionText.setLine(item("Lunges", perSide = true), 1, 2))
        assertEquals("", SessionText.setLine(item("Squats", sets = 1), 1, 1))
        assertEquals("", SessionText.setLine(item("Side plank", sets = 1, perSide = true, side = "left"), 1, 1))
        assertEquals("Each side", SessionText.setLine(item("Lunges", sets = 1, perSide = true), 1, 1))
    }

    @Test fun restBeforeRightHalfSaysSwitchSides() {
        val next = SessionText.upNext(state(Phase.REST, left, right, set = 2))!!
        assertEquals("Switch sides: Side plank · Right side", next.heading)
        assertEquals(1, next.setNumber)
        assertSame(right, next.item)
    }

    @Test fun restBetweenSetsAndBetweenExercises() {
        val between = SessionText.upNext(state(Phase.REST, left, right, set = 1))!!
        assertEquals("Up next: Side plank · Left side", between.heading)
        assertEquals(2, between.setNumber)
        assertEquals("Up next: Squats", SessionText.upNext(state(Phase.REST, right, squats, set = 2))!!.heading)
        assertNull(SessionText.upNext(state(Phase.WORK, left, right, set = 1)))
    }

    @Test fun paceTargetsUpcomingItemOnlyInRestBeforeIt() {
        val upcoming = SessionText.paceTarget(state(Phase.REST, squats, right, set = 2))!!
        assertSame(right, upcoming.item)
        assertTrue(upcoming.upcoming)
        assertEquals("For Side plank · Right side", SessionText.paceFor(upcoming))

        val sameItem = SessionText.paceTarget(state(Phase.REST, squats, right, set = 1))!!
        assertSame(squats, sameItem.item)
        assertFalse(sameItem.upcoming)
        assertNull(SessionText.paceFor(sameItem))

        assertSame(squats, SessionText.paceTarget(state(Phase.WORK, squats, right, set = 2))!!.item)
        assertSame(squats, SessionText.paceTarget(state(Phase.REST, squats, null, set = 2))!!.item)
    }

    @Test fun saveErrorMessage() {
        assertEquals("Couldn't save: disk full", SaveErrors.message("disk full"))
        assertEquals("Couldn't save: unknown error", SaveErrors.message(""))
    }
}
