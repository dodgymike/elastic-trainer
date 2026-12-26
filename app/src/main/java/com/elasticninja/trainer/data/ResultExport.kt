package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Builds the payload that may leave the device (D5). Only UPLOAD_FIELDS are included. */
object ResultExport {
    val UPLOAD_FIELDS: Set<String> = setOf(
        "sessionId", "programmeId", "startedAtEpochMs", "finishedAtEpochMs",
        "activeSeconds", "completed", "exercises",
    )
    val EXERCISE_UPLOAD_FIELDS: Set<String> = setOf(
        "exerciseId", "setsCompleted", "repsCompleted", "workSeconds", "skipped",
    )

    /** Fields deliberately kept on the device (local-only identifiers). */
    internal val EXCLUDED: Set<String> = setOf("id")

    /** Built by hand, never by serialising the model, so new fields cannot leak by accident. */
    fun toUploadJson(results: List<SessionResult>): String = JsonArray(results.map { r ->
        JsonObject(mapOf(
            "sessionId" to JsonPrimitive(r.sessionId),
            "programmeId" to JsonPrimitive(r.programmeId),
            "startedAtEpochMs" to JsonPrimitive(r.startedAtEpochMs),
            "finishedAtEpochMs" to JsonPrimitive(r.finishedAtEpochMs),
            "activeSeconds" to JsonPrimitive(r.activeSeconds),
            "completed" to JsonPrimitive(r.completed),
            "exercises" to JsonArray(r.exercises.map { e ->
                JsonObject(mapOf(
                    "exerciseId" to JsonPrimitive(e.exerciseId),
                    "setsCompleted" to JsonPrimitive(e.setsCompleted),
                    "repsCompleted" to JsonPrimitive(e.repsCompleted),
                    "workSeconds" to JsonPrimitive(e.workSeconds),
                    "skipped" to JsonPrimitive(e.skipped),
                ))
            }),
        ))
    }).toString()
}
