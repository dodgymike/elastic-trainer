package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.*
import java.io.File

object TestFixtures {
    val seedText: String = File("src/main/assets/programmes/snowboard-5wk.json").readText()

    fun result(
        id: String = "r1", sessionId: String = "w1d1", completed: Boolean = true,
        programmeId: String = "snowboard-5wk", active: Int = 600, reps: Int = 20,
    ) = SessionResult(
        id, programmeId, sessionId, 1000L, 2000L, active, completed,
        listOf(ExerciseLog("squat", 3, reps, 90, false)),
    )

    fun exercise(id: String, kind: ExerciseKind = ExerciseKind.REPS) = Exercise(
        id = id, name = id, howTo = "x", kind = kind,
        defaultSets = 2, defaultReps = 10, defaultHoldSeconds = 30, defaultRepSeconds = 3.0, defaultRestSeconds = 30,
    )

    fun bundle(
        id: String = "p", weeks: Int = 2, exercises: List<Exercise> = listOf(exercise("a"), exercise("h", ExerciseKind.HOLD)),
        sessions: List<PlannedSession>? = null,
    ) = ProgrammeBundle(
        1, exercises,
        Programme(
            id, "P", "Event", "", weeks,
            sessions ?: listOf(
                PlannedSession("s1", 1, 1, "One", items = listOf(SessionItem("a"))),
                PlannedSession("s2", 1, 2, "Two", items = listOf(SessionItem("h"))),
                PlannedSession("s3", 2, 1, "Three", items = listOf(SessionItem("a"))),
            ),
        ),
    )
}
