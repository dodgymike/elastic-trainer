package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult

/** Builds the payload that may leave the device (D5). Only UPLOAD_FIELDS are included. */
object ResultExport {
    val UPLOAD_FIELDS: Set<String> = setOf(
        "sessionId", "programmeId", "startedAtEpochMs", "finishedAtEpochMs",
        "activeSeconds", "completed", "exercises",
    )
    val EXERCISE_UPLOAD_FIELDS: Set<String> = setOf(
        "exerciseId", "setsCompleted", "repsCompleted", "workSeconds", "skipped",
    )

    fun toUploadJson(results: List<SessionResult>): String = TODO("ET-11")
}
