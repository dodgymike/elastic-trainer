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
        val big = List(100) { ExerciseLog("e".repeat(64), 999_999, 999_999, 86_400, false) }
        val plan = ResultExport.toUploadBatches(List(50) { ok("r$it").copy(exercises = big) }, now)
        assertTrue(plan.batches.size > 1)
        plan.batches.forEach { assertTrue(it.body.toByteArray().size <= ResultExport.MAX_BODY_BYTES) }
        assertEquals(50, plan.batches.sumOf { it.resultIds.size })
    }

    @Test fun repeatedResultIdIsSentOnce() =
        assertEquals(listOf("a"), ResultExport.toUploadBatches(listOf(ok("a"), ok("a")), now).batches.single().resultIds)

    @Test fun emptyInputGivesNoBatches() {
        assertTrue(ResultExport.toUploadBatches(emptyList(), now).batches.isEmpty())
        assertEquals("""{"results":[]}""", ResultExport.toUploadBatch(emptyList(), now).body)
    }

    @Test(expected = IllegalArgumentException::class)
    fun singleBatchRefusesMoreThanFifty() { ResultExport.toUploadBatch(List(51) { ok("r$it") }, now) }

    /**
     * Shared with the backend's tests. Built from the synthetic docs/examples/quick-test.json with fixed fake ids and
     * times. To regenerate after an intended change, copy app/build/upload-batch.actual.json (written on a mismatch)
     * over docs/examples/upload-batch.json.
     */
    @Test fun goldenBatchFromTheExamplePlan() {
        val bundle = AppJson.decodeFromString<ProgrammeBundle>(File("../docs/examples/quick-test.json").readText())
        val p = bundle.programme
        val day = p.sessions.first()
        val t0 = 1_767_000_000_000L
        fun rid(n: Int) = "00000000-0000-4000-8000-00000000000$n"
        val singles = day.items.mapIndexed { i, item ->
            val start = t0 + i * 600_000L
            SessionResult(rid(i + 1), p.id, item.exerciseId, start, start + 120_000, 100, true,
                listOf(ExerciseLog(item.exerciseId, 2, if (i == 0) 6 else 0, 90, false)))
        }
        val start = t0 + 3_600_000L
        val wholeDay = SessionResult(rid(3), p.id, day.id, start, start + 300_000, 240, false,
            day.items.mapIndexed { i, item -> ExerciseLog(item.exerciseId, if (i == 0) 2 else 0, if (i == 0) 6 else 0, if (i == 0) 120 else 0, i != 0) })
        val bad = SessionResult(rid(4), p.id, day.id, start, start - 1, 0, false, emptyList()) // never sent
        val plan = ResultExport.toUploadBatches(singles + wholeDay + bad, nowMs = t0 + ResultExport.DAY_MS)
        assertEquals(listOf(ResultExport.LocalReject(rid(4), "started_after_finished")), plan.rejected)
        val actual = Json.parseToJsonElement(plan.batches.single().body)
        val pretty = Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), actual) + "\n"
        val golden = File("../docs/examples/upload-batch.json")
        if (!golden.exists() || Json.parseToJsonElement(golden.readText()) != actual) {
            File("build/upload-batch.actual.json").apply { parentFile.mkdirs(); writeText(pretty) }
            fail("docs/examples/upload-batch.json does not match the batch. If the change is intended, copy " +
                "app/build/upload-batch.actual.json over it (the backend's tests share it).")
        }
    }

    private fun results(b: ResultExport.UploadBatch) = Json.parseToJsonElement(b.body).jsonObject["results"]!!.jsonArray
}
