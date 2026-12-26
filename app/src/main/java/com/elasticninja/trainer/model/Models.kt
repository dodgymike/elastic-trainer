package com.elasticninja.trainer.model

import kotlinx.serialization.Serializable

/** REPS: counted reps at a rep interval. HOLD: a timed hold (plank, wall-sit). */
@Serializable
enum class ExerciseKind { REPS, HOLD }

@Serializable
data class Exercise(
    val id: String,
    val name: String,
    val howTo: String,
    val cues: List<String> = emptyList(),
    val kind: ExerciseKind = ExerciseKind.REPS,
    val muscleGroup: String = "",
    val perSide: Boolean = false,
    val defaultSets: Int = 3,
    val defaultReps: Int = 10,
    val defaultHoldSeconds: Int = 30,
    val defaultRepSeconds: Double = 3.0,
    val defaultRestSeconds: Int = 45,
)

/** One exercise inside a planned session; nulls fall back to the exercise defaults. */
@Serializable
data class SessionItem(
    val exerciseId: String,
    val sets: Int? = null,
    val reps: Int? = null,
    val holdSeconds: Int? = null,
    val restSeconds: Int? = null,
)

@Serializable
data class PlannedSession(
    val id: String,
    val week: Int,
    val day: Int,
    val title: String,
    val focus: String = "",
    val items: List<SessionItem>,
)

@Serializable
data class Programme(
    val id: String,
    val name: String,
    val event: String,
    val description: String = "",
    val weeks: Int,
    val sessions: List<PlannedSession>,
)

/** The importable unit: an exercise list plus a programme that references it. */
@Serializable
data class ProgrammeBundle(
    val schemaVersion: Int = 1,
    val exercises: List<Exercise>,
    val programme: Programme,
)

/** User-chosen timing for an exercise, remembered across sessions. */
@Serializable
data class TimingOverride(
    val repSeconds: Double? = null,
    val restSeconds: Int? = null,
)

@Serializable
data class ExerciseLog(
    val exerciseId: String,
    val setsCompleted: Int,
    val repsCompleted: Int,
    val workSeconds: Int,
    val skipped: Boolean,
)

@Serializable
data class SessionResult(
    val id: String,
    val programmeId: String,
    val sessionId: String,
    val startedAtEpochMs: Long,
    val finishedAtEpochMs: Long,
    /** Active time: excludes pauses. */
    val activeSeconds: Int,
    val completed: Boolean,
    val exercises: List<ExerciseLog>,
)

@Serializable
data class UserState(
    val programmeId: String,
    val startEpochDay: Long,
    val eventEpochDay: Long,
    val overrides: Map<String, TimingOverride> = emptyMap(),
    val results: List<SessionResult> = emptyList(),
    /** Stamped by the import that wrote this state, so a leftover import journal is never applied twice. */
    val importId: String = "",
    /** Optional name for the title. On this phone only: never an upload field (D5, D21). */
    val name: String = "",
    /** Keep the screen on while a timer runs (D11 owner default: on). */
    val keepScreenOn: Boolean = true,
    /** The lock-screen timer notice was offered once (ET-42), so it is not asked again after a restart. */
    val timerNoticeAsked: Boolean = false,
    /** Upload choices (D28, D29): off until the user turns them on. */
    val upload: UploadSettings = UploadSettings(),
)

/** Signing in uploads nothing; only [uploadEnabled] lets results join the outbox (D28). */
@Serializable
data class UploadSettings(val uploadEnabled: Boolean = false)

/** Everything the UI needs, as one immutable snapshot. */
data class AppData(
    val bundle: ProgrammeBundle,
    val user: UserState,
) {
    val exercisesById: Map<String, Exercise> get() = bundle.exercises.associateBy { it.id }
}
