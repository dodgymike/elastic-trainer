package com.elasticninja.trainer.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Builds the days-done bodies that may leave the device (D46; contract v0.3 in docs/backend-api.md section 5a).
 * Pure: takes only sets of day indexes, never a ProgressState, so its other properties cannot leak. The path's
 * programme id comes from UploadPrep.progressProgrammeId (the results' id swap, D28).
 */
object ProgressExport {
    /** One day's change: [done] true when newly done, false when sent as done before but no longer done. */
    data class Change(val day: Int, val done: Boolean)

    /** One `{"changes":[...]}` body and the changes it carries, in day order. */
    data class ChangesBatch(val body: String, val changes: List<Change>)

    /**
     * Changes from [previouslySent] (the days last sent as done) to [done], all stamped [nowMs], sorted by day and
     * split into bodies of at most [ResultExport.MAX_PROGRESS_CHANGES]. Days outside 0..[ResultExport.MAX_DAY] are
     * dropped silently (the server would refuse the whole request); none means an empty list.
     */
    fun changes(previouslySent: Set<Int>, done: Set<Int>, nowMs: Long): List<ChangesBatch> {
        val added = done.filter { inRange(it) && it !in previouslySent }.map { Change(it, true) }
        val removed = previouslySent.filter { inRange(it) && it !in done }.map { Change(it, false) }
        return batches((added + removed).sortedBy { it.day }, nowMs)
    }

    /**
     * The first agreement's backfill: `done: true` for each day in [done], all stamped [agreedAtMs] (D46).
     * Split into several bodies past [ResultExport.MAX_PROGRESS_CHANGES] (400) days done; the contract's one
     * request holds for any real programme.
     */
    fun backfill(done: Set<Int>, agreedAtMs: Long): List<ChangesBatch> = changes(emptySet(), done, agreedAtMs)

    /** A queued change with the phone time it was noticed (D46). */
    data class Stamped(val day: Int, val done: Boolean, val changedAtMs: Long)

    /** One `{"changes":[...]}` body of queued changes, each with its own stamp. */
    data class StampedBatch(val body: String, val changes: List<Stamped>)

    /** Bodies for queued [changes]: one per day (the last given wins), in day order, split past 400; days out of range dropped. */
    fun stamped(changes: List<Stamped>): List<StampedBatch> =
        changes.filter { inRange(it.day) }.associateBy { it.day }.values.sortedBy { it.day }
            .chunked(ResultExport.MAX_PROGRESS_CHANGES).map { chunk ->
                StampedBatch(JsonObject(mapOf("changes" to JsonArray(chunk.map { changeJson(it.day, it.done, it.changedAtMs) }))).toString(), chunk)
            }

    /** The `POST /v1/progress/{programmeId}/clear` body for "Delete all progress". */
    fun clearBody(clearedAtMs: Long): String =
        JsonObject(mapOf("clearedAtEpochMs" to JsonPrimitive(clearedAtMs))).toString()

    private fun inRange(day: Int) = day in 0..ResultExport.MAX_DAY

    private fun batches(changes: List<Change>, nowMs: Long): List<ChangesBatch> =
        changes.chunked(ResultExport.MAX_PROGRESS_CHANGES).map { chunk ->
            ChangesBatch(JsonObject(mapOf("changes" to JsonArray(chunk.map { changeJson(it.day, it.done, nowMs) }))).toString(), chunk)
        }

    /** Built by hand, field by field, so only PROGRESS_CHANGE_FIELDS can appear. */
    private fun changeJson(day: Int, done: Boolean, atMs: Long) = JsonObject(mapOf(
        "day" to JsonPrimitive(day),
        "done" to JsonPrimitive(done),
        "changedAtEpochMs" to JsonPrimitive(atMs),
    ))
}
