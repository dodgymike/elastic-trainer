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

    @Test fun perSideExerciseBecomesLeftThenRightWithIdenticalTimings() {
        val lunge = squat.copy(id = "lunge", perSide = true)
        val plan = SessionPlanner.plan(
            session(SessionItem("squat"), SessionItem("lunge", sets = 2, reps = 8, restSeconds = 20), SessionItem("squat")),
            exercises + ("lunge" to lunge), emptyMap(),
        )
        assertEquals(listOf("squat", "lunge", "lunge", "squat"), plan.map { it.exercise.id })
        assertEquals(listOf(null, "left", "right", null), plan.map { it.side })
        assertEquals(plan[1].copy(side = "right"), plan[2])
        assertEquals(PlanItem(lunge, 2, 8, 30, 3.0, 20, side = "left"), plan[1])
    }

    @Test fun nanPaceOverrideFallsBackToExerciseDefault() {
        val item = SessionPlanner.plan(
            session(SessionItem("squat")), exercises, mapOf("squat" to TimingOverride(repSeconds = Double.NaN)),
        ).single()
        assertEquals(3.0, item.repSeconds, 0.0)
    }

    @Test fun overridesAreKeyedPerProgrammeWithTheOldBareKeyAsFallback() {
        val bare = mapOf("squat" to TimingOverride(restSeconds = 11))
        val keyed = bare + mapOf(
            SessionPlanner.overrideKey("home", "squat") to TimingOverride(restSeconds = 22),
            SessionPlanner.overrideKey("gym", "squat") to TimingOverride(restSeconds = 33),
        )
        fun rest(o: Map<String, TimingOverride>, programme: String?) =
            SessionPlanner.plan(session(SessionItem("squat")), exercises, o, programme).single().restSeconds
        assertEquals("home:squat", SessionPlanner.overrideKey("home", "squat"))
        assertEquals(22, rest(keyed, "home"))
        assertEquals(33, rest(keyed, "gym"))
        assertEquals(11, rest(keyed, "other")) // falls back to existing user data
        assertEquals(11, rest(bare, "home"))
        assertEquals(11, rest(keyed, null))
        assertEquals(45, rest(mapOf("gym:squat" to TimingOverride(restSeconds = 33)), "home"))
    }

    @Test fun keyedAndBareOverridesMergeFieldByField() {
        val o = mapOf(
            "squat" to TimingOverride(repSeconds = 2.0, restSeconds = 11),
            "home:squat" to TimingOverride(restSeconds = 22),
            "gym:squat" to TimingOverride(repSeconds = 4.0),
            "nan:squat" to TimingOverride(repSeconds = Double.NaN),
        )
        assertEquals(TimingOverride(repSeconds = 2.0, restSeconds = 22), SessionPlanner.override(o, "home", "squat"))
        assertEquals(TimingOverride(repSeconds = 4.0, restSeconds = 11), SessionPlanner.override(o, "gym", "squat"))
        assertEquals(TimingOverride(repSeconds = 2.0, restSeconds = 11), SessionPlanner.override(o, "nan", "squat"))
        val item = SessionPlanner.plan(session(SessionItem("squat")), exercises, o, "home").single()
        assertEquals(2.0, item.repSeconds, 0.0) // a keyed rest does not hide the bare pace
        assertEquals(22, item.restSeconds)
    }
}
