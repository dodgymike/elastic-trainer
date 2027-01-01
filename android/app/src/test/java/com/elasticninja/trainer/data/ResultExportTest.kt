package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ResultExportTest {
    private val parsed = Json.parseToJsonElement(
        ResultExport.toUploadJson(listOf(TestFixtures.result("local-id-1"), TestFixtures.result("local-id-2")))
    ).jsonArray

    @Test fun resultKeysEqualKeepListExactly() {
        assertEquals(2, parsed.size)
        parsed.forEach { assertEquals(ResultExport.UPLOAD_FIELDS, it.jsonObject.keys) }
    }

    @Test fun exerciseKeysEqualKeepListExactly() {
        parsed.forEach { r ->
            val logs = r.jsonObject["exercises"]!!.jsonArray
            assertTrue(logs.isNotEmpty())
            logs.forEach { assertEquals(ResultExport.EXERCISE_UPLOAD_FIELDS, it.jsonObject.keys) }
        }
    }

    @Test fun resultIdCarriesTheLocalIdUnderItsContractName() {
        parsed.forEach { assertFalse(it.jsonObject.containsKey("id")) }
        assertEquals(listOf("local-id-1", "local-id-2"), parsed.map { it.jsonObject["resultId"]!!.jsonPrimitive.content })
    }

    @Test fun valuesAreCarriedOver() {
        val r = parsed[0].jsonObject
        assertEquals("w1d1", r["sessionId"]!!.jsonPrimitive.content)
        assertEquals(600, r["activeSeconds"]!!.jsonPrimitive.int)
        assertEquals("squat", r["exercises"]!!.jsonArray[0].jsonObject["exerciseId"]!!.jsonPrimitive.content)
    }

    @Test fun emptyListExportsEmptyArray() = assertEquals("[]", ResultExport.toUploadJson(emptyList()))

    // Fails when a field is added to the model without deciding: upload it or exclude it.
    @Test fun everyResultFieldIsEitherUploadedOrExcluded() {
        val fields = SessionResult.serializer().descriptor.let { d -> (0 until d.elementsCount).map(d::getElementName) }.toSet()
        // The model's `id` is uploaded as `resultId` (D28); `activity` is not stored on the model (D44).
        assertEquals(ResultExport.UPLOAD_FIELDS - "resultId" - ResultExport.DERIVED + "id" + ResultExport.EXCLUDED, fields)
        assertEquals(setOf("activity"), ResultExport.DERIVED)
    }

    @Test fun trainingResultsCarryActivityTraining() =
        parsed.forEach { assertEquals("training", it.jsonObject["activity"]!!.jsonPrimitive.content) }

    @Test fun withTheFlagOffBatchesAreAsBeforeWithoutActivity() {
        val plan = ResultExport.toUploadBatches(listOf(TestFixtures.result("r1")), nowMs = Long.MAX_VALUE / 2)
        val r = Json.parseToJsonElement(plan.batches.single().body).jsonObject["results"]!!.jsonArray.single().jsonObject
        assertEquals(ResultExport.UPLOAD_FIELDS - "activity", r.keys)
    }

    @Test fun anUnknownActivityIsLeftOutLocally() {
        val plan = ResultExport.toUploadBatches(listOf(TestFixtures.result("r1")), nowMs = Long.MAX_VALUE / 2, activityOf = { "walk" })
        assertEquals(listOf(ResultExport.LocalReject("r1", "invalid_activity")), plan.rejected)
        assertTrue(plan.batches.isEmpty())
    }

    @Test fun everyExerciseLogFieldIsEitherUploadedOrExcluded() {
        val fields = ExerciseLog.serializer().descriptor.let { d -> (0 until d.elementsCount).map(d::getElementName) }.toSet()
        assertEquals(ResultExport.EXERCISE_UPLOAD_FIELDS + emptySet<String>(), fields)
    }
}
