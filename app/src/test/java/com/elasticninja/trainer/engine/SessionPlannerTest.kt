package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.PlannedSession
import com.elasticninja.trainer.model.SessionItem
import com.elasticninja.trainer.model.TimingOverride
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionPlannerTest {
    private val squat = Exercise(
        id = "squat", name = "Squat", howTo = "", defaultSets = 3, defaultReps = 10,
        defaultHoldSeconds = 30, defaultRepSeconds = 3.0, defaultRestSeconds = 45,
    )
    private val exercises = mapOf("squat" to squat)

    private fun session(vararg items: SessionItem) = PlannedSession("s", 1, 1, "Day 1", items = items.toList())

    @Test fun exerciseDefaultsApplyWhenNothingElseIsSet() {
        val item = SessionPlanner.plan(session(SessionItem("squat")), exercises, emptyMap()).single()
        assertEquals(PlanItem(squat, 3, 10, 30, 3.0, 45), item)
    }

    @Test fun userOverrideBeatsExerciseDefault() {
        val item = SessionPlanner.plan(
            session(SessionItem("squat")), exercises,
            mapOf("squat" to TimingOverride(repSeconds = 2.0, restSeconds = 20)),
        ).single()
        assertEquals(2.0, item.repSeconds, 0.0)
        assertEquals(20, item.restSeconds)
    }

    @Test fun sessionItemSetsRepsHoldButUserRestWins() {
        val item = SessionPlanner.plan(
            session(SessionItem("squat", sets = 5, reps = 8, holdSeconds = 40, restSeconds = 90)), exercises,
            mapOf("squat" to TimingOverride(repSeconds = 2.0, restSeconds = 20)),
        ).single()
        assertEquals(PlanItem(squat, 5, 8, 40, 2.0, 20), item)
    }

    @Test fun itemRestUsedWhenUserHasNoRestOverride() {
        val item = SessionPlanner.plan(
            session(SessionItem("squat", restSeconds = 90)), exercises,
            mapOf("squat" to TimingOverride(repSeconds = 2.0)),
        ).single()
        assertEquals(90, item.restSeconds)
    }

    @Test fun unknownExerciseIdsAreDropped() {
        val plan = SessionPlanner.plan(
            session(SessionItem("nope"), SessionItem("squat"), SessionItem("ghost")), exercises, emptyMap(),
        )
        assertEquals(listOf("squat"), plan.map { it.exercise.id })
    }
}
