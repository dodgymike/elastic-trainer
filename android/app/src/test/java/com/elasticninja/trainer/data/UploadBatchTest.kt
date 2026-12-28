package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** Contract v0.2 (docs/backend-api.md section 4): batch shape, local value checks, chunking and the shared golden file. */
class UploadBatchTest {
    private val now = 1_767_000_000_000L
    private fun ok(id: String = "r1") = TestFixtures.result(id).copy(startedAtEpochMs = now - 60_000, finishedAtEpochMs = now)
    private fun reason(r: SessionResult) = ResultExport.check(r, now)

    @Test fun validResultPasses() = assertNull(reason(ok()))

    @Test fun idsMustBeShortAndPlain() {
        assertNull(reason(ok("a".repeat(64))))
        assertNull(reason(ok("Ab9._:-")))
        assertEquals("bad_result_id", reason(ok("a".repeat(65))))
        assertEquals("bad_result_id", reason(ok("")))
        assertEquals("bad_result_id", reason(ok("has space")))
        assertEquals("bad_result_id", reason(ok("slash/id")))
        assertEquals("bad_session_id", reason(ok().copy(sessionId = "é")))
        assertEquals("bad_programme_id", reason(ok().copy(programmeId = "")))
        assertEquals("bad_exercise_id", reason(ok().copy(exercises = listOf(ExerciseLog("x y", 1, 1, 1, false)))))
    }

    @Test fun numbersMustBeNonNegative() {
        assertEquals("negative_number", reason(ok().copy(activeSeconds = -1)))
        assertEquals("negative_number", reason(ok().copy(startedAtEpochMs = -1)))
        assertEquals("negative_number", reason(ok().copy(exercises = listOf(ExerciseLog("a", -1, 0, 0, false)))))
        assertEquals("negative_number", reason(ok().copy(exercises = listOf(ExerciseLog("a", 0, -1, 0, false)))))
        assertEquals("negative_number", reason(ok().copy(exercises = listOf(ExerciseLog("a", 0, 0, -1, false)))))
    }

    @Test fun exerciseCountsWithinTheBackendLimits() {
        fun ex(sets: Int = 0, reps: Int = 0, work: Int = 0) = ok().copy(exercises = listOf(ExerciseLog("a", sets, reps, work, false)))
        assertNull(reason(ex(sets = 1_000, reps = 100_000, work = 86_400)))
        assertEquals("sets_too_large", reason(ex(sets = 1_001)))
        assertEquals("reps_too_large", reason(ex(reps = 100_001)))
        assertEquals("work_seconds_too_large", reason(ex(work = 86_401)))
    }

    @Test fun activeSecondsAtMostADay() {
        assertNull(reason(ok().copy(activeSeconds = 86_400)))
        assertEquals("active_seconds_too_large", reason(ok().copy(activeSeconds = 86_401)))
    }

    @Test fun startedNotAfterFinishedAndNotFarInTheFuture() {
        assertNull(reason(ok().copy(startedAtEpochMs = now, finishedAtEpochMs = now)))
        assertEquals("started_after_finished", reason(ok().copy(startedAtEpochMs = now + 1, finishedAtEpochMs = now)))
        assertNull(reason(ok().copy(finishedAtEpochMs = now + ResultExport.DAY_MS)))
        assertEquals("in_future", reason(ok().copy(finishedAtEpochMs = now + ResultExport.DAY_MS + 1)))
    }

    @Test fun atMostAHundredExercises() {
        val log = ExerciseLog("a", 1, 1, 1, false)
        assertNull(reason(ok().copy(exercises = List(100) { log })))
        assertEquals("too_many_exercises", reason(ok().copy(exercises = List(101) { log })))
    }

    @Test fun failingResultsAreLeftOutAndReported() {
        val plan = ResultExport.toUploadBatches(listOf(ok("a"), ok("b").copy(activeSeconds = -5), ok("c")), now)
        assertEquals(listOf(ResultExport.LocalReject("b", "negative_number")), plan.rejected)
        assertEquals(listOf("a", "c"), plan.batches.single().resultIds)
        assertFalse(plan.batches.single().body.contains("\"b\""))
    }

    @Test fun batchesHoldAtMostFifty() {
        val plan = ResultExport.toUploadBatches(List(120) { ok("r$it") }, now)
        assertEquals(listOf(50, 50, 20), plan.batches.map { it.resultIds.size })
        plan.batches.forEach { assertEquals(it.resultIds.size, results(it).size) }
        assertEquals(List(120) { "r$it" }, plan.batches.flatMap { it.resultIds })
    }

    @Test fun batchesStayUnderTheBodyLimit() {
        val big = List(100) { ExerciseLog("e".repeat(64), 1_000, 100_000, 86_400, false) }
        val plan = ResultExport.toUploadBatches(List(50) { ok("r$it").copy(exercises = big) }, now)
        assertTrue(plan.batches.size > 1)
        plan.batches.forEach { assertTrue(it.body.toByteArray().size <= ResultExport.MAX_BODY_BYTES) }
        assertEquals(50, plan.batches.sumOf { it.resultIds.size })
    }

    @Test fun repeatedResultIdIsSentOnce() =
        assertEquals(listOf("a"), ResultExport.toUploadBatches(listOf(ok("a"), ok("a")), now).batches.single().resultIds)

    // First copy wins (as on the backend): an id is either sent once or rejected once, never both.
    @Test fun repeatedIdValidThenInvalidIsSentOnly() {
        val plan = ResultExport.toUploadBatches(listOf(ok("a"), ok("a").copy(activeSeconds = -1)), now)
        assertEquals(listOf("a"), plan.batches.single().resultIds)
        assertTrue(plan.rejected.isEmpty())
    }

    @Test fun repeatedIdInvalidThenValidIsRejectedOnly() {
        val plan = ResultExport.toUploadBatches(listOf(ok("a").copy(activeSeconds = -1), ok("a")), now)
        assertTrue(plan.batches.isEmpty())
        assertEquals(listOf(ResultExport.LocalReject("a", "negative_number")), plan.rejected)
    }

    // Regression: fewer than 50 results over the cap must still all be sent, split across bodies.
    @Test fun underFiftyResultsOverTheCapAreAllSent() {
        val big = List(100) { ExerciseLog("e".repeat(64), 1_000, 100_000, 86_400, false) }
        val input = List(20) { ok("r$it").copy(exercises = big) }
        assertTrue(input.sumOf { ResultExport.toUploadJson(listOf(it)).length } > ResultExport.MAX_BODY_BYTES)
        val plan = ResultExport.toUploadBatches(input, now)
        assertTrue(plan.batches.size > 1)
        assertTrue(plan.rejected.isEmpty())
        assertEquals(input.map { it.id }, plan.batches.flatMap { it.resultIds })
        plan.batches.forEach { assertTrue(it.body.toByteArray().size <= ResultExport.MAX_BODY_BYTES) }
    }

    @Test fun singleResultOverTheCapIsRejectedAsTooLarge() {
        val small = ok("s")
        val cap = ResultExport.toUploadBatches(listOf(small), now).batches.single().body.toByteArray().size
        val plan = ResultExport.toUploadBatches(listOf(small, ok("big").copy(exercises = List(3) { ExerciseLog("a", 1, 1, 1, false) })), now, cap)
        assertEquals(listOf("s"), plan.batches.single().resultIds)
        assertEquals(cap, plan.batches.single().body.toByteArray().size)
        assertEquals(listOf(ResultExport.LocalReject("big", "too_large")), plan.rejected)
    }

    @Test fun emptyInputGivesNoBatches() {
        val plan = ResultExport.toUploadBatches(emptyList(), now)
        assertTrue(plan.batches.isEmpty() && plan.rejected.isEmpty())
    }

    /**
     * Shared with the backend's tests. Built from the synthetic docs/examples/quick-test.json with fixed fake ids and
     * times. To regenerate after an intended change, copy android/app/build/upload-batch.actual.json (written on a mismatch)
     * over docs/examples/upload-batch.json.
     */
    @Test fun goldenBatchFromTheExamplePlan() {
        val bundle = AppJson.decodeFromString<ProgrammeBundle>(File("../../docs/examples/quick-test.json").readText())
        val p = bundle.programme
        val day = p.sessions.first()
        val t0 = 1_767_000_000_000L
        fun rid(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
        val singles = day.items.mapIndexed { i, item ->
            val start = t0 + i * 600_000L
            SessionResult(rid(i + 1), p.id, item.exerciseId, start, start + 120_000, 100, true,
                listOf(ExerciseLog(item.exerciseId, 2, if (i == 0) 6 else 0, 90, false)))
        }
        val start = t0 + 3_600_000L
        val wholeDay = SessionResult(rid(singles.size + 1), p.id, day.id, start, start + 300_000, 240, false,
            day.items.mapIndexed { i, item -> ExerciseLog(item.exerciseId, if (i == 0) 2 else 0, if (i == 0) 6 else 0, if (i == 0) 120 else 0, i != 0) })
        val bad = SessionResult(rid(singles.size + 2), p.id, day.id, start, start - 1, 0, false, emptyList()) // never sent
        // An invented after-run session (D44): the built-in routine's ids, activity post_run.
        val afterRun = SessionResult(rid(singles.size + 3), "post-run-v1", "short", start + 600_000, start + 960_000, 330, false,
            listOf(ExerciseLog("pr-calf-straight", 2, 0, 60, false), ExerciseLog("pr-hip-kneel", 0, 0, 0, true)))
        val plan = ResultExport.toUploadBatches(singles + wholeDay + bad + afterRun, nowMs = t0 + ResultExport.DAY_MS,
            activityOf = { if (it.programmeId == "post-run-v1") ResultExport.ACTIVITY_POST_RUN else ResultExport.ACTIVITY_TRAINING })
        assertEquals(listOf(ResultExport.LocalReject(bad.id, "started_after_finished")), plan.rejected)
        val actual = Json.parseToJsonElement(plan.batches.single().body)
        val pretty = Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), actual) + "\n"
        val golden = File("../../docs/examples/upload-batch.json")
        if (!golden.exists() || Json.parseToJsonElement(golden.readText()) != actual) {
            File("build/upload-batch.actual.json").apply { parentFile.mkdirs(); writeText(pretty) }
            fail("docs/examples/upload-batch.json does not match the batch. If the change is intended, copy " +
                "android/app/build/upload-batch.actual.json over it (the backend's tests share it).")
        }
    }

    private fun results(b: ResultExport.UploadBatch) = Json.parseToJsonElement(b.body).jsonObject["results"]!!.jsonArray
}
