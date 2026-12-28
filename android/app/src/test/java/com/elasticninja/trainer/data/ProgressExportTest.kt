package com.elasticninja.trainer.data

import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.upload.ProgrammeOrigin
import com.elasticninja.trainer.upload.UploadIdMap
import com.elasticninja.trainer.upload.UploadIdTable
import com.elasticninja.trainer.upload.UploadPrep
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** D46: the days-done upload bodies carry only the keep-list fields, and the programme id path gets the D28 swap. */
class ProgressExportTest {
    private val now = 1_767_000_000_000L

    private fun parse(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject
    private fun changesOf(b: ProgressExport.ChangesBatch): JsonArray = parse(b.body)["changes"]!!.jsonArray
    private fun all(bs: List<ProgressExport.ChangesBatch>) = bs.flatMap { it.changes }

    @Test fun bodiesHaveExactlyTheKeepListKeys() {
        val bs = ProgressExport.changes(setOf(3), setOf(1, 2), now)
        assertEquals(1, bs.size)
        val top = parse(bs[0].body)
        assertEquals(setOf("changes"), top.keys)
        val arr = changesOf(bs[0])
        assertEquals(3, arr.size)
        arr.forEach { assertEquals(ResultExport.PROGRESS_CHANGE_FIELDS, it.jsonObject.keys) }
        assertEquals(ResultExport.PROGRESS_CLEAR_FIELDS, parse(ProgressExport.clearBody(now)).keys)
        assertEquals(now, parse(ProgressExport.clearBody(now))["clearedAtEpochMs"]!!.jsonPrimitive.long)
    }

    @Test fun progressStateFieldsAreAReviewedSet() {
        val names = (0 until ProgressState.serializer().descriptor.elementsCount)
            .map { ProgressState.serializer().descriptor.getElementName(it) }.toSet()
        assertEquals(setOf("programmeId", "ticks", "done", "startDate", "weights", "tests", "own", "custom", "pain"), names)
    }

    @Test fun otherProgressPropertiesNeverReachTheBodies() {
        val s = ProgressState(
            programmeId = "SECRET-PROGRAMME-ID", ticks = mapOf(7 to setOf(4242)), done = setOf(5, 6, 7),
            startDate = "2031-02-03", weights = mapOf(7 to mapOf("WKEY" to "WEIGHT-77kg")),
            tests = mapOf("TESTKEY" to listOf("TESTSCORE-91", "", "")), own = setOf(8181),
            custom = listOf(CustomAchievement("CUSTOM-TEXT-XYZ", true)),
            pain = mapOf(7 to PainEntry(9, 8, "PAINNOTE-OUCH")),
        )
        val bodies = ProgressExport.changes(emptySet(), s.done, now).map { it.body } +
            ProgressExport.backfill(s.done, now).map { it.body } + ProgressExport.clearBody(now)
        val forbidden = listOf(
            "SECRET-PROGRAMME-ID", "programmeId", "ticks", "4242", "startDate", "2031-02-03", "weights", "WKEY",
            "WEIGHT-77kg", "tests", "TESTKEY", "TESTSCORE-91", "own", "8181", "custom", "CUSTOM-TEXT-XYZ", "pain",
            "PAINNOTE-OUCH", "area1", "note",
        )
        bodies.forEach { b -> forbidden.forEach { assertFalse("$it in $b", b.contains(it)) } }
        ProgressExport.changes(emptySet(), s.done, now).forEach { b ->
            changesOf(b).forEach { assertEquals(ResultExport.PROGRESS_CHANGE_FIELDS, it.jsonObject.keys) }
        }
    }

    // --- id swap ---

    private val origin = ProgrammeOrigin(mapOf("d28" to setOf("day-1")), emptySet())

    @Test fun importedProgrammeGetsTheSameIdAsItsResults() {
        var n = 0
        val ids = UploadIdMap(UploadIdTable()) { "x-gen${n++}" }
        val pid = UploadPrep.progressProgrammeId("my-plan", ids, origin)
        assertNotNull(pid)
        assertNotEquals("my-plan", pid)
        assertTrue(ids.changed)
        val r = SessionResult("r1", "my-plan", "s", now - 1000, now, 5, true, emptyList())
        val plan = UploadPrep.prepare(listOf(r), ids, origin, now)
        assertTrue(plan.batches.joinToString { it.body }.contains(pid!!))
        assertFalse(plan.batches.joinToString { it.body }.contains("my-plan"))
        assertEquals(pid, UploadPrep.progressProgrammeId("my-plan", ids, origin))
    }

    @Test fun builtInIdStaysAndNothingChanges() {
        val ids = UploadIdMap()
        assertEquals("d28", UploadPrep.progressProgrammeId("d28", ids, origin))
        assertFalse(ids.changed)
    }

    @Test fun lostRecordSwapsEvenABuiltInId() {
        val lost = ProgrammeOrigin.of(mapOf("d28" to setOf("day-1")), UploadIdTable(recordLost = true))
        val ids = UploadIdMap(UploadIdTable(recordLost = true))
        val pid = UploadPrep.progressProgrammeId("d28", ids, lost)
        assertNotNull(pid)
        assertNotEquals("d28", pid)
        assertTrue(ids.changed)
    }

    @Test fun illegalBuiltInIdReturnsNullAndValidOneIsUnchanged() {
        for (bad in listOf("p 28", "a/b", "a".repeat(65), "")) {
            val o = ProgrammeOrigin(mapOf(bad to setOf("day-1")), emptySet())
            assertNull("[$bad]", UploadPrep.progressProgrammeId(bad, UploadIdMap(), o))
        }
        val ok = "A.b_c:d-9"
        val o = ProgrammeOrigin(mapOf(ok to setOf("day-1"), "a".repeat(64) to setOf("d")), emptySet())
        assertEquals(ok, UploadPrep.progressProgrammeId(ok, UploadIdMap(), o))
        assertEquals("a".repeat(64), UploadPrep.progressProgrammeId("a".repeat(64), UploadIdMap(), o))
    }

    @Test fun keepListIsPinnedToLiterals() {
        assertEquals("A new field needs a DECISIONS.md entry (D46)", setOf("day", "done", "changedAtEpochMs"), ResultExport.PROGRESS_CHANGE_FIELDS)
        assertEquals("A new field needs a DECISIONS.md entry (D46)", setOf("clearedAtEpochMs"), ResultExport.PROGRESS_CLEAR_FIELDS)
    }

    private fun type(e: kotlinx.serialization.json.JsonElement): String {
        val p = e as? kotlinx.serialization.json.JsonPrimitive ?: return e::class.simpleName!!
        return when {
            p is kotlinx.serialization.json.JsonNull -> "null"
            p.isString -> "string"
            p.content == "true" || p.content == "false" -> "boolean"
            else -> "number"
        }
    }

    @Test fun bodyHasTheSameStructureAsTheSharedExample() {
        val golden = parse(File("../../docs/examples/progress-changes.json").readText())
        val mine = parse(ProgressExport.changes(emptySet(), setOf(3, 4), now).single().body)
        assertEquals(golden.keys, mine.keys)
        val g = golden["changes"]!!.jsonArray.map { it.jsonObject }
        val m = mine["changes"]!!.jsonArray.map { it.jsonObject }
        val gShape = g.map { o -> o.mapValues { type(it.value) } }.toSet()
        assertEquals(1, gShape.size)
        assertEquals(mapOf("day" to "number", "done" to "boolean", "changedAtEpochMs" to "number"), gShape.single())
        m.forEach { o -> assertEquals(gShape.single(), o.mapValues { type(it.value) }) }
    }

    // --- diff ---

    @Test fun newlyDoneAndUndoneAreMarkedUnchangedAbsent() {
        val c = all(ProgressExport.changes(setOf(1, 2, 3), setOf(2, 3, 4), now))
        assertEquals(listOf(ProgressExport.Change(1, false), ProgressExport.Change(4, true)), c)
    }

    @Test fun emptyDiffIsEmptyList() {
        assertTrue(ProgressExport.changes(setOf(1, 2), setOf(1, 2), now).isEmpty())
        assertTrue(ProgressExport.changes(emptySet(), emptySet(), now).isEmpty())
    }

    @Test fun stampedWithNowSortedAndUnique() {
        val bs = ProgressExport.changes(setOf(30, 10), setOf(20, 5, 15), now)
        val arr = changesOf(bs.single())
        val days = arr.map { it.jsonObject["day"]!!.jsonPrimitive.int }
        assertEquals(listOf(5, 10, 15, 20, 30), days)
        assertEquals(days.toSet().size, days.size)
        arr.forEach { assertEquals(now, it.jsonObject["changedAtEpochMs"]!!.jsonPrimitive.long) }
        assertEquals(listOf(true, false, true, true, false), arr.map { it.jsonObject["done"]!!.jsonPrimitive.boolean })
    }

    @Test fun daysOutsideRangeAreDropped() {
        val c = all(ProgressExport.changes(setOf(-1, 1000), setOf(-1, 0, 999, 1000, 1001, -5), now))
        assertEquals(listOf(0, 999), c.map { it.day })
        assertTrue(ProgressExport.changes(emptySet(), setOf(-1, 1000), now).isEmpty())
    }

    // --- splitting ---

    @Test fun splitsAtFourHundred() {
        fun sizes(n: Int) = ProgressExport.changes(emptySet(), (0 until n).toSet(), now).map { changesOf(it).size }
        assertEquals(listOf(400), sizes(400))
        assertEquals(listOf(400, 1), sizes(401))
        assertEquals(listOf(400, 400, 200), sizes(1000))
        val days = all(ProgressExport.changes(emptySet(), (0 until 1000).toSet(), now)).map { it.day }
        assertEquals((0 until 1000).toList(), days)
    }

    // --- backfill ---

    @Test fun backfillSendsEachDayDoneAtAgreementTime() {
        val bs = ProgressExport.backfill(setOf(9, 2, 4), 1234L)
        val arr = changesOf(bs.single())
        assertEquals(listOf(2, 4, 9), arr.map { it.jsonObject["day"]!!.jsonPrimitive.int })
        arr.forEach {
            assertTrue(it.jsonObject["done"]!!.jsonPrimitive.boolean)
            assertEquals(1234L, it.jsonObject["changedAtEpochMs"]!!.jsonPrimitive.long)
        }
        assertTrue(ProgressExport.backfill(emptySet(), 1L).isEmpty())
    }
}
