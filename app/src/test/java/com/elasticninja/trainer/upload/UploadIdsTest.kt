package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.ProgrammeCatalog
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.TestFixtures
import com.elasticninja.trainer.data.clearAllProgress
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** D28: ids from plans loaded from a file are swapped for stable random ids before upload; built-in ids are not. */
class UploadIdsTest {
    private val now = 1_767_000_000_000L
    private val dir: File = createTempDirectory("uploadids").toFile()
    private val builtIn = setOf("d28", ProgrammeCatalog.FIVE_WEEK_ID)
    private val contract = Regex("^[A-Za-z0-9._:-]{1,64}$")
    private val format = Regex("^x-[A-Za-z0-9_-]{22}$")

    private fun result(id: String, programme: String, session: String, vararg exercises: String) = SessionResult(
        id, programme, session, now - 60_000, now, 50, true, exercises.map { ExerciseLog(it, 1, 10, 40, false) },
    )

    private fun ids(r: SessionResult) = listOf(r.programmeId, r.sessionId) + r.exercises.map { it.exerciseId }

    @Test fun randomIdsMatchTheContract() {
        repeat(200) {
            val id = randomUploadId()
            assertTrue(id, format.matches(id))
            assertTrue(id, contract.matches(id))
        }
        assertEquals(200, (1..200).map { randomUploadId() }.toSet().size)
    }

    @Test fun builtInResultsAreUntouched() {
        val r = result("r1", "d28", "day-1", "e1", "e2")
        val map = UploadIdMap()
        assertSame(r, map.map(r, builtIn = true))
        assertFalse(map.changed)
    }

    @Test fun importedIdsAreSwappedAndResultIdKept() {
        val r = result("r1", "my-plan", "w1d1", "squat", "plank")
        val m = UploadIdMap().map(r, builtIn = false)
        assertEquals("r1", m.id)
        ids(m).forEach { assertTrue(it, format.matches(it)) }
        assertTrue(ids(r).intersect(ids(m).toSet()).isEmpty())
        assertEquals(r.copy(programmeId = "", sessionId = "", exercises = r.exercises.map { it.copy(exerciseId = "") }),
            m.copy(programmeId = "", sessionId = "", exercises = m.exercises.map { it.copy(exerciseId = "") }))
    }

    @Test fun sameIdInSameProgrammeIsStable() {
        val map = UploadIdMap()
        val a = map.map(result("r1", "my-plan", "w1d1", "squat"), false)
        val b = map.map(result("r2", "my-plan", "w1d1", "squat", "plank"), false)
        assertEquals(a.programmeId, b.programmeId)
        assertEquals(a.sessionId, b.sessionId)
        assertEquals(a.exercises[0].exerciseId, b.exercises[0].exerciseId)
        assertNotEquals(b.exercises[0].exerciseId, b.exercises[1].exerciseId)
        // A single timer run uses the exercise id as its session id; within one programme they stay equal.
        assertEquals(a.exercises[0].exerciseId, map.map(result("r3", "my-plan", "squat"), false).sessionId)
    }

    @Test fun programmesNeverShareIds() {
        val map = UploadIdMap()
        val a = map.map(result("r1", "plan-a", "w1d1", "squat"), false)
        val b = map.map(result("r2", "plan-b", "w1d1", "squat"), false)
        assertTrue(ids(a).intersect(ids(b).toSet()).isEmpty())
    }

    @Test fun aRepeatedRandomIdIsDrawnAgain() {
        val draws = ArrayDeque(listOf("x-1", "x-1", "x-2", "x-2", "x-3"))
        val m = UploadIdMap(newId = { draws.removeFirst() }).map(result("r1", "p", "s", "e"), false)
        assertEquals(listOf("x-1", "x-2", "x-3"), ids(m))
    }

    @Test fun mappingIsStableAcrossReloads() = runTest {
        val file = File(dir, UploadIdStore.FILE)
        val r = listOf(result("r1", "my-plan", "w1d1", "squat"))
        val origin = { _: UploadIdTable -> ProgrammeOrigin(builtIn, emptySet()) }
        val first = UploadIdStore(file).prepare(r, origin, now).batches.single().body
        assertTrue(file.exists())
        val again = UploadIdStore(file).prepare(r, origin, now).batches.single().body
        assertEquals(first, again)
    }

    @Test fun builtInIdsReusedByAnImportCountAsImported() {
        assertTrue(ProgrammeOrigin(builtIn, emptySet()).isBuiltIn(ProgrammeCatalog.FIVE_WEEK_ID))
        assertTrue(ProgrammeOrigin(builtIn, emptySet()).isBuiltIn("d28"))
        assertFalse(ProgrammeOrigin(builtIn, emptySet()).isBuiltIn("my-plan"))
        assertFalse(ProgrammeOrigin(builtIn, setOf(ProgrammeCatalog.FIVE_WEEK_ID)).isBuiltIn(ProgrammeCatalog.FIVE_WEEK_ID))
        assertFalse(ProgrammeOrigin(builtIn, setOf("d28")).isBuiltIn("d28"))
    }

    @Test fun markImportedIsRemembered() = runTest {
        val file = File(dir, UploadIdStore.FILE)
        UploadIdStore(file).markImported(ProgrammeCatalog.FIVE_WEEK_ID)
        assertEquals(setOf(ProgrammeCatalog.FIVE_WEEK_ID), UploadIdStore(file).table().imported)
    }

    /** Golden-style: no original id of a plan loaded from a file appears anywhere in a prepared body. */
    @Test fun noImportedIdAppearsInAPreparedBody() {
        for (name in listOf("small-plan.json", "quick-test.json")) {
            val bundle = AppJson.decodeFromString(ProgrammeBundle.serializer(), File("../docs/examples/$name").readText())
            val p = bundle.programme
            val results = p.sessions.mapIndexed { i, s -> result("res-$i", p.id, s.id, *s.items.map { it.exerciseId }.toTypedArray()) } +
                bundle.exercises.mapIndexed { i, e -> result("single-$i", p.id, e.id, e.id) }
            val plan = UploadPrep.prepare(results, UploadIdMap(), ProgrammeOrigin(builtIn, emptySet()), now)
            assertTrue(plan.rejected.isEmpty())
            val body = plan.batches.joinToString("") { it.body }
            val originals = setOf(p.id) + p.sessions.map { it.id } + bundle.exercises.map { it.id }
            originals.forEach { assertFalse("$name: $it leaked", body.contains("\"$it\"")) }
            assertEquals(results.map { it.id }, plan.batches.flatMap { it.resultIds })
        }
    }

    @Test fun anImportedPlanUsingTheBuiltInIdIsStillSwapped() {
        val r = result("r1", ProgrammeCatalog.FIVE_WEEK_ID, "w1d1", "squat")
        val body = UploadPrep.prepare(listOf(r), UploadIdMap(), ProgrammeOrigin(builtIn, setOf(ProgrammeCatalog.FIVE_WEEK_ID)), now)
            .batches.single().body
        listOf(ProgrammeCatalog.FIVE_WEEK_ID, "w1d1", "squat").forEach { assertFalse(it, body.contains("\"$it\"")) }
        val plain = UploadPrep.prepare(listOf(r), UploadIdMap(), ProgrammeOrigin(builtIn, emptySet()), now).batches.single().body
        assertTrue(plain.contains("\"programmeId\":\"${ProgrammeCatalog.FIVE_WEEK_ID}\""))
    }

    @Test fun clearAllRemovesTheMap() = runTest {
        val files = File(dir, "files")
        val file = File(File(dir, "no_backup"), UploadIdStore.FILE)
        val ids = UploadIdStore(file)
        ids.prepare(listOf(result("r1", "my-plan", "w1d1", "squat")), { ProgrammeOrigin(builtIn, emptySet()) }, now)
        assertTrue(file.exists())
        val repo = FileTrainerRepository(files, { TestFixtures.seedText }, { 20000L })
        repo.load()
        val store = ProgrammeStore(File(files, "programmes"), root = files)
        assertFalse(clearAllProgress(store, repo, confirm = false, uploadIds = ids))
        assertTrue(file.exists())
        assertTrue(clearAllProgress(store, repo, confirm = true, uploadIds = ids))
        assertFalse(file.exists())
        assertEquals(UploadIdTable(), ids.table())
    }

    // --- fail closed when the record of imported ids is lost ---

    private val tableFile get() = File(File(dir, "upload"), UploadIdStore.FILE)
    private fun quarantined() = File(tableFile.parentFile, UploadIdStore.QUARANTINE_DIR).listFiles().orEmpty().map { it.name }
    private val builtInResult = result("r1", "d28", "day-1", "e1")

    @Test fun aLostRecordMakesNothingBuiltIn() {
        val lost = ProgrammeOrigin.of(builtIn, UploadIdTable(recordLost = true))
        builtIn.forEach { assertFalse(it, lost.isBuiltIn(it)) }
        assertTrue(ProgrammeOrigin.of(builtIn, UploadIdTable()).isBuiltIn("d28"))
        assertFalse(ProgrammeOrigin.of(builtIn, UploadIdTable(), setOf("d28")).isBuiltIn("d28"))
    }

    @Test fun aCorruptTableIsSetAsideAndFailsClosedUntilClearAll() = runTest {
        tableFile.parentFile.mkdirs()
        tableFile.writeText("{not json")
        val store = UploadIdStore(tableFile, nowMs = { 42L })
        val origin = { t: UploadIdTable -> ProgrammeOrigin.of(builtIn, t) }
        val body = store.prepare(listOf(builtInResult), origin, now).batches.single().body
        listOf("d28", "day-1", "e1").forEach { assertFalse(it, body.contains("\"$it\"")) }
        assertEquals(listOf("${UploadIdStore.FILE}.corrupt-42"), quarantined())
        assertTrue("still lost after a reload", UploadIdStore(tableFile).table().recordLost)
        assertTrue(store.clear())
        assertEquals(emptyList<String>(), quarantined())
        assertFalse(store.table().recordLost)
        assertTrue(store.prepare(listOf(builtInResult), origin, now).batches.single().body.contains("\"programmeId\":\"d28\""))
    }

    @Test fun anOversizeTableIsSetAsideToo() = runTest {
        tableFile.parentFile.mkdirs()
        tableFile.writeText(" ".repeat((UploadIdStore.MAX_FILE_BYTES + 1).toInt()))
        assertTrue(UploadIdStore(tableFile).table().recordLost)
        assertEquals(1, quarantined().size)
    }

    @Test fun aSetAsideCopyWithoutANewTableStillCountsAsLost() = runTest {
        val q = File(tableFile.parentFile, UploadIdStore.QUARANTINE_DIR).apply { mkdirs() }
        File(q, "${UploadIdStore.FILE}.corrupt-7").writeText("x")
        assertFalse(tableFile.exists())
        assertTrue(UploadIdStore(tableFile).table().recordLost)
    }

    @Test fun aTableThatCannotBeReadNowStopsPreparingAndIsKept() = runTest {
        tableFile.parentFile.mkdirs()
        tableFile.writeText(AppJson.encodeToString(UploadIdTable.serializer(), UploadIdTable(imported = setOf("d28"))))
        val failing = object : FileOps by RealFileOps {
            override fun readText(file: File): String = throw java.io.IOException("busy")
        }
        val store = UploadIdStore(tableFile, failing)
        val thrown = runCatching { store.prepare(listOf(builtInResult), { ProgrammeOrigin.of(builtIn, it) }, now) }.exceptionOrNull()
        assertTrue(thrown is java.io.IOException)
        assertTrue(tableFile.exists())
        assertEquals(emptyList<String>(), quarantined())
        assertEquals(setOf("d28"), UploadIdStore(tableFile).table().imported)
    }
}
