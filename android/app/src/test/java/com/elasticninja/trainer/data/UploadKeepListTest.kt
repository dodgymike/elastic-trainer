package com.elasticninja.trainer.data

import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.timer.CompletedRun
import com.elasticninja.trainer.timer.RunResult
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Health-adjacent progress (weights, scores, custom achievements, ticks) is stored locally and never uploaded (D5, D11).
 * The key walk and the pinned field sets are what prevent leaks; the ZZ markers are a sanity check.
 */
class UploadKeepListTest {
    /** The richest progress available; extend it whenever ProgressState gains a field. */
    private fun richProgressFixture() = ProgressState(
        programmeId = "d28", ticks = mapOf(1 to setOf(0, 2)), done = setOf(1), startDate = "2026-01-05",
        weights = mapOf(1 to mapOf("home:squat" to "ZZWEIGHT")),
        tests = mapOf("ZZTESTKEY" to listOf("ZZSCORE1", "ZZSCORE2", "ZZSCORE3")),
        own = setOf(3), custom = listOf(CustomAchievement("ZZCUSTOM", true)),
        pain = mapOf(1 to PainEntry(area1 = 7, area2 = 3, note = "ZZPAINNOTE")),
    )
    private val progress = richProgressFixture()
    private val secrets = listOf("ZZWEIGHT", "ZZSCORE", "ZZTESTKEY", "ZZCUSTOM", "2026-01-05", "startDate",
        "weights", "tests", "custom", "ticks", "own", "done", "pain", "notes", "name", "area1", "area2", "note", "ZZPAINNOTE",
        "achievements", "scores")
    private val markers = listOf("ZZWEIGHT", "ZZSCORE", "ZZCUSTOM", "ZZTESTKEY", "ZZPAINNOTE", "ZZNAME")

    private suspend fun results(): List<SessionResult> {
        val repo = FileTrainerRepository(createTempDirectory("keep").toFile(), { TestFixtures.seedText }, { 20000L })
        val run = CompletedRun("ZZRESULTID", RunResult("g1", "squat", 95, true,
            listOf(ExerciseLog("squat", 2, 20, 60, false))), 1000L, 2000L)
        assertTrue(TimerResults(repo) { "d28" }.persist(run))
        assertTrue(repo.setName("ZZNAME")) // the local-only name sits in user.json next to the results (D21)
        return repo.data.value!!.user.results + TestFixtures.result("r2")
    }

    @Test fun uploadHasExactlyTheKeepListAndNoProgressValues() = runTest {
        // Progress exists next to the results but is not an input to the export.
        val stored = AppJson.encodeToString(ProgressState.serializer(), progress)
        assertTrue(stored.contains("ZZWEIGHT") && stored.contains("ZZCUSTOM") &&
            stored.contains("ZZPAINNOTE") && stored.contains("\"pain\"")) // the fixture really holds them
        val text = ResultExport.toUploadJson(results())
        val arr = Json.parseToJsonElement(text).jsonArray
        assertEquals(2, arr.size)
        arr.forEach { r ->
            assertEquals(ResultExport.UPLOAD_FIELDS, r.jsonObject.keys)
            r.jsonObject["exercises"]!!.jsonArray.forEach {
                assertEquals(ResultExport.EXERCISE_UPLOAD_FIELDS, it.jsonObject.keys)
            }
        }
        val keys = mutableSetOf<String>()
        fun walk(e: JsonElement) { when (e) {
            is JsonObject -> e.forEach { (k, v) -> keys += k; walk(v) }
            is JsonArray -> e.forEach(::walk)
            else -> {}
        } }
        walk(Json.parseToJsonElement(text))
        assertEquals(ResultExport.UPLOAD_FIELDS + ResultExport.EXERCISE_UPLOAD_FIELDS, keys)
        for (s in secrets) assertFalse("upload must not contain $s", text.contains("\"$s\"") || text.contains(s + "\""))
        for (s in markers) assertFalse(text.contains(s))
        assertEquals("ZZRESULTID", arr[0].jsonObject["resultId"]!!.jsonPrimitive.content) // the run id, by design (D28)
    }

    @Test fun uploadBatchHoldsOnlyTheKeepList() = runTest {
        val all = results()
        // As the app sends once UploadFeatures.SEND_ACTIVITY is on: every result names its activity (D44).
        val plan = ResultExport.toUploadBatches(all, nowMs = 10_000L, activityOf = { ResultExport.ACTIVITY_TRAINING })
        assertTrue(plan.rejected.isEmpty())
        val batch = plan.batches.single()
        val root = Json.parseToJsonElement(batch.body).jsonObject
        assertEquals(setOf("results"), root.keys)
        val arr = root["results"]!!.jsonArray
        assertEquals(all.map { it.id }, batch.resultIds)
        assertEquals(all.size, arr.size)
        arr.forEach { r ->
            assertEquals(ResultExport.UPLOAD_FIELDS, r.jsonObject.keys)
            r.jsonObject["exercises"]!!.jsonArray.forEach { assertEquals(ResultExport.EXERCISE_UPLOAD_FIELDS, it.jsonObject.keys) }
        }
        for (s in secrets) assertFalse("batch must not contain $s", batch.body.contains("\"$s\""))
        for (s in markers) assertFalse(batch.body.contains(s))
    }

    @Test fun keepListFieldSetIsPinned() {
        assertEquals(setOf("resultId", "sessionId", "programmeId", "startedAtEpochMs", "finishedAtEpochMs",
            "activeSeconds", "completed", "activity", "exercises"), ResultExport.UPLOAD_FIELDS)
        assertEquals(setOf("exerciseId", "setsCompleted", "repsCompleted", "workSeconds", "skipped"),
            ResultExport.EXERCISE_UPLOAD_FIELDS)
    }
}
