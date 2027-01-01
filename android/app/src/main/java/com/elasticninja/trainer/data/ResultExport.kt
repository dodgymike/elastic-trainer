package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.upload.UploadFeatures
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Builds the payload that may leave the device (D5, D28; contract v0.2 in docs/backend-api.md section 4).
 * Only UPLOAD_FIELDS are included; results the backend would reject are left out locally and reported.
 */
object ResultExport {
    val UPLOAD_FIELDS: Set<String> = setOf(
        "resultId", "sessionId", "programmeId", "startedAtEpochMs", "finishedAtEpochMs",
        "activeSeconds", "completed", "activity", "exercises",
    )
    val EXERCISE_UPLOAD_FIELDS: Set<String> = setOf(
        "exerciseId", "setsCompleted", "repsCompleted", "workSeconds", "skipped",
    )

    /** Days done (D46, section 5a): one change's fields, and the clear body's. `programmeId` is in the path. */
    val PROGRESS_CHANGE_FIELDS: Set<String> = setOf("day", "done", "changedAtEpochMs")
    val PROGRESS_CLEAR_FIELDS: Set<String> = setOf("clearedAtEpochMs")
    const val MAX_PROGRESS_CHANGES = 400
    const val MAX_DAY = 999

    /** Model fields deliberately kept on the device. `id` is uploaded, renamed to `resultId` (D28). */
    internal val EXCLUDED: Set<String> = emptySet()

    /** Uploaded fields that are not model fields: `activity` comes from where the result is kept (D44). */
    internal val DERIVED: Set<String> = setOf("activity")

    /** The contract's `activity` values (section 4); a result sent without it counts as training (D44). */
    const val ACTIVITY_TRAINING = "training"
    const val ACTIVITY_POST_RUN = "post_run"
    val ACTIVITIES: Set<String> = setOf(ACTIVITY_TRAINING, ACTIVITY_POST_RUN)

    const val MAX_BATCH = 50
    const val MAX_BODY_BYTES = 256 * 1024
    const val MAX_EXERCISES = 100
    const val MAX_ID_LENGTH = 64
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val MAX_ACTIVE_SECONDS = 24 * 60 * 60
    const val MAX_SETS = 1_000
    const val MAX_REPS = 100_000
    const val MAX_WORK_SECONDS = 24 * 60 * 60
    private val ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,$MAX_ID_LENGTH}$")

    /** True when [id] matches the contract's id pattern (`[A-Za-z0-9._:-]{1,64}`). */
    internal fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)

    /** A result left out locally; [reason] is a machine code, never the result's content. */
    data class LocalReject(val resultId: String, val reason: String)

    /** One request body (`{"results":[...]}`) and the result ids it carries, in order. */
    data class UploadBatch(val body: String, val resultIds: List<String>)

    data class UploadPlan(val batches: List<UploadBatch>, val rejected: List<LocalReject>)

    /** The reason the backend would reject [r], or null when it passes the contract's value checks. */
    fun check(r: SessionResult, nowMs: Long): String? = when {
        !ID_PATTERN.matches(r.id) -> "bad_result_id"
        !ID_PATTERN.matches(r.sessionId) -> "bad_session_id"
        !ID_PATTERN.matches(r.programmeId) -> "bad_programme_id"
        r.startedAtEpochMs < 0 || r.finishedAtEpochMs < 0 || r.activeSeconds < 0 -> "negative_number"
        r.activeSeconds > MAX_ACTIVE_SECONDS -> "active_seconds_too_large"
        r.startedAtEpochMs > r.finishedAtEpochMs -> "started_after_finished"
        r.finishedAtEpochMs > nowMs + DAY_MS -> "in_future"
        r.exercises.size > MAX_EXERCISES -> "too_many_exercises"
        r.exercises.any { !ID_PATTERN.matches(it.exerciseId) } -> "bad_exercise_id"
        r.exercises.any { it.setsCompleted < 0 || it.repsCompleted < 0 || it.workSeconds < 0 } -> "negative_number"
        r.exercises.any { it.setsCompleted > MAX_SETS } -> "sets_too_large"
        r.exercises.any { it.repsCompleted > MAX_REPS } -> "reps_too_large"
        r.exercises.any { it.workSeconds > MAX_WORK_SECONDS } -> "work_seconds_too_large"
        else -> null
    }

    /**
     * Splits [results] into request bodies of at most [MAX_BATCH] results and [maxBodyBytes] bytes, leaving out
     * (and reporting) those that fail [check] or alone exceed the cap (`too_large`). For a repeated result id only the
     * first copy counts (sent or rejected), matching the backend's first-upload-wins rule. [activityOf] gives each
     * result's `activity`; null (while [UploadFeatures.SEND_ACTIVITY] is off) sends none, as before (D44).
     */
    fun toUploadBatches(
        results: List<SessionResult>, nowMs: Long, maxBodyBytes: Int = MAX_BODY_BYTES,
        activityOf: ((SessionResult) -> String)? = null,
    ): UploadPlan {
        val rejected = ArrayList<LocalReject>()
        val batches = ArrayList<UploadBatch>()
        var current = ArrayList<Pair<String, JsonObject>>()
        var bytes = 0
        val seen = HashSet<String>()
        fun flush() {
            if (current.isEmpty()) return
            batches += UploadBatch(body(current.map { it.second }), current.map { it.first })
            current = ArrayList()
            bytes = 0
        }
        for (r in results) {
            if (!seen.add(r.id)) continue
            val activity = activityOf?.invoke(r)
            val reason = check(r, nowMs) ?: "invalid_activity".takeIf { activity != null && activity !in ACTIVITIES }
            if (reason != null) { rejected += LocalReject(r.id, reason); continue }
            val obj = resultJson(r, activity)
            val size = obj.toString().toByteArray(Charsets.UTF_8).size + 1 // + the comma
            if (WRAPPER_BYTES + size - 1 > maxBodyBytes) { rejected += LocalReject(r.id, "too_large"); continue }
            if (current.size == MAX_BATCH || (current.isNotEmpty() && WRAPPER_BYTES + bytes + size - 1 > maxBodyBytes)) flush()
            current += r.id to obj
            bytes += size
        }
        flush()
        return UploadPlan(batches, rejected)
    }

    /**
     * Test/export only (keep-list shape, no local checks). Upload code must use UploadPrep.prepare (via
     * AppContainer.prepareUpload), which swaps imported ids before calling [toUploadBatches] (D28). Every result is
     * shown with an activity ([activityOf], training by default), as the app sends once SEND_ACTIVITY is on.
     */
    fun toUploadJson(results: List<SessionResult>, activityOf: (SessionResult) -> String = { ACTIVITY_TRAINING }): String =
        JsonArray(results.map { resultJson(it, activityOf(it)) }).toString()

    private fun body(objects: List<JsonObject>): String = JsonObject(mapOf("results" to JsonArray(objects))).toString()

    private const val WRAPPER_BYTES = 14 // {"results":[]}

    /** Built by hand, never by serialising the model, so new fields cannot leak by accident. */
    private fun resultJson(r: SessionResult, activity: String?) = JsonObject(listOfNotNull(
        "resultId" to JsonPrimitive(r.id),
        "sessionId" to JsonPrimitive(r.sessionId),
        "programmeId" to JsonPrimitive(r.programmeId),
        "startedAtEpochMs" to JsonPrimitive(r.startedAtEpochMs),
        "finishedAtEpochMs" to JsonPrimitive(r.finishedAtEpochMs),
        "activeSeconds" to JsonPrimitive(r.activeSeconds),
        "completed" to JsonPrimitive(r.completed),
        activity?.let { "activity" to JsonPrimitive(it) },
        "exercises" to JsonArray(r.exercises.map { e ->
            JsonObject(mapOf(
                "exerciseId" to JsonPrimitive(e.exerciseId),
                "setsCompleted" to JsonPrimitive(e.setsCompleted),
                "repsCompleted" to JsonPrimitive(e.repsCompleted),
                "workSeconds" to JsonPrimitive(e.workSeconds),
                "skipped" to JsonPrimitive(e.skipped),
            ))
        }),
    ).toMap())
}
