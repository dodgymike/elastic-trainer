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
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** D28: ids from plans loaded from a file are swapped for stable random ids before upload; built-in ids are not. */
class UploadIdsTest {
    private val now = 1_767_000_000_000L
    private val dir: File = createTempDirectory("uploadids").toFile()
    private val seed = AppJson.decodeFromString(ProgrammeBundle.serializer(), TestFixtures.seedText)
    private val builtIn = mapOf("d28" to setOf("day-1", "e1", "e2"), ProgrammeCatalog.FIVE_WEEK_ID to BuiltInIds.v1(seed))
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
            val bundle = AppJson.decodeFromString(ProgrammeBundle.serializer(), File("../../docs/examples/$name").readText())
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
        builtIn.keys.forEach { assertFalse(it, lost.isBuiltIn(it)) }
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
        assertEquals("the set-aside copy goes once the flag is saved", emptyList<String>(), quarantined())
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
        assertEquals(emptyList<String>(), quarantined())
    }

    @Test fun theSetAsideCopyStaysWhenTheFlagCannotBeSaved() = runTest {
        tableFile.parentFile.mkdirs()
        tableFile.writeText("{not json")
        val ops = object : FileOps by RealFileOps {
            override fun writeSynced(file: File, text: String) = throw java.io.IOException("read-only")
        }
        assertTrue(runCatching { UploadIdStore(tableFile, ops).table() }.exceptionOrNull() is java.io.IOException)
        assertEquals(1, quarantined().size)
        assertTrue(UploadIdStore(tableFile).table().recordLost)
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

    // --- review round: built in only for known ids; imports recorded before they commit ---

    private fun bodyOf(r: List<SessionResult>, origin: ProgrammeOrigin) =
        UploadPrep.prepare(r, UploadIdMap(), origin, now).batches.joinToString("") { it.body }

    @Test fun unknownIdsUnderABuiltInProgrammeAreSwappedWithAnEmptyTable() {
        val origin = ProgrammeOrigin.of(builtIn, UploadIdTable())
        val r = result("r1", ProgrammeCatalog.FIVE_WEEK_ID, "author-session", "squat", "author-exercise")
        assertFalse(origin.isBuiltIn(r))
        val body = bodyOf(listOf(r), origin)
        listOf(ProgrammeCatalog.FIVE_WEEK_ID, "author-session", "author-exercise", "squat").forEach {
            assertFalse(it, body.contains("\"$it\""))
        }
        val own = result("r2", ProgrammeCatalog.FIVE_WEEK_ID, "w1d1", "squat", "plank")
        assertTrue(origin.isBuiltIn(own))
        assertTrue(bodyOf(listOf(own), origin).contains("\"exerciseId\":\"plank\""))
    }

    /** A restore brings back user.json (old import results) but never the table, which is in noBackupFilesDir. */
    @Test fun restoredImportResultsWithoutATableAreSwapped() = runTest {
        val files = File(dir, "files")
        val imported = AppJson.decodeFromString(ProgrammeBundle.serializer(), File("../../docs/examples/quick-test.json").readText())
        val reused = imported.copy(programme = imported.programme.copy(id = ProgrammeCatalog.FIVE_WEEK_ID))
        val repo = FileTrainerRepository(files, { TestFixtures.seedText }, { 20000L })
        repo.load()
        assertTrue(repo.importBundle(AppJson.encodeToString(ProgrammeBundle.serializer(), reused)) is com.elasticninja.trainer.data.ImportResult.Ok)
        val p = reused.programme
        p.sessions.forEachIndexed { i, s -> repo.recordResult(result("res-$i", p.id, s.id, *s.items.map { it.exerciseId }.toTypedArray())) }
        // New phone: the same user.json, no table, and the import is not counted as current (the unrecorded case).
        val restored = FileTrainerRepository(files, { TestFixtures.seedText }, { 20000L })
        restored.load()
        val results = restored.data.value!!.user.results
        assertEquals(p.sessions.size, results.size)
        val store = UploadIdStore(File(File(dir, "new-phone"), UploadIdStore.FILE))
        val body = store.prepare(results, { ProgrammeOrigin.of(builtIn, it) }, now).batches.joinToString("") { it.body }
        results.flatMap(::ids).toSet().forEach { assertFalse(it, body.contains("\"$it\"")) }
        assertEquals(results.map { it.id }.toSet(), Regex("res-\\d+").findAll(body).map { it.value }.toSet())
    }

    @Test fun anImportIsRecordedBeforeItCommits() = runTest {
        val store = UploadIdStore(tableFile)
        val repo = FileTrainerRepository(File(dir, "files"), { TestFixtures.seedText }, { 20000L }, recordImport = store::markImported)
        repo.load()
        assertTrue(repo.importBundle(File("../../docs/examples/small-plan.json").readText()) is com.elasticninja.trainer.data.ImportResult.Ok)
        assertEquals(setOf("my-plan"), store.table().imported)
    }

    @Test fun anImportIsRefusedWhenItCannotBeRecorded() = runTest {
        val repo = FileTrainerRepository(File(dir, "files"), { TestFixtures.seedText }, { 20000L },
            recordImport = { throw java.io.IOException("disk full") })
        repo.load()
        val before = repo.data.value
        val r = repo.importBundle(File("../../docs/examples/small-plan.json").readText())
        assertTrue(r is com.elasticninja.trainer.data.ImportResult.Invalid)
        assertEquals(before, repo.data.value)
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, FileTrainerRepository(File(dir, "files"), { TestFixtures.seedText }, { 20000L })
            .also { it.load() }.data.value!!.bundle.programme.id)
    }

    @Test fun clearAllMarksTheLoadedImportAgain() = runTest {
        val files = File(dir, "files")
        val ids = UploadIdStore(tableFile)
        val repo = FileTrainerRepository(files, { TestFixtures.seedText }, { 20000L }, recordImport = ids::markImported)
        repo.load()
        repo.importBundle(File("../../docs/examples/small-plan.json").readText())
        val store = ProgrammeStore(File(files, "programmes"), root = files)
        assertTrue(clearAllProgress(store, repo, confirm = true, uploadIds = ids))
        assertEquals(setOf("my-plan"), ids.table().imported)
    }

    @Test fun clearAllFailsWhenTheLoadedImportCannotBeMarkedAgain() = runTest {
        val files = File(dir, "files")
        val writes = java.util.concurrent.atomic.AtomicBoolean(true)
        val ops = object : FileOps by RealFileOps {
            override fun writeSynced(file: File, text: String) {
                if (!writes.get()) throw java.io.IOException("read-only")
                RealFileOps.writeSynced(file, text)
            }
        }
        val ids = UploadIdStore(tableFile, ops)
        val repo = FileTrainerRepository(files, { TestFixtures.seedText }, { 20000L }, recordImport = ids::markImported)
        repo.load()
        repo.importBundle(File("../../docs/examples/small-plan.json").readText())
        writes.set(false)
        val store = ProgrammeStore(File(files, "programmes"), root = files)
        assertFalse(clearAllProgress(store, repo, confirm = true, uploadIds = ids))
    }

    @Test fun builtInIdsMatchTheAppsOwnFormats() {
        assertEquals(com.elasticninja.trainer.data.TimerResults.TIMER_SESSION, BuiltInIds.TIMER_SESSION)
        assertEquals("day3.item2", BuiltInIds.groupId(3, 2))
        val panel = File("src/main/java/com/elasticninja/trainer/ui/home/TimerPanelModel.kt").readText()
        assertTrue(panel.contains("val groupId: String get() = \"day\$dayIndex.item\$position\""))
        assertTrue(BuiltInIds.v1(seed).containsAll(seed.programme.sessions.map { it.id } + seed.exercises.map { it.id }))
    }

    @Test fun designerKnownIdsAreItsExerciseKeysAndGroupIds() {
        val ex = com.elasticninja.trainer.model.v2.Exercise(key = "k1", kind = "reps", name = "n", howTo = "h")
        val p = com.elasticninja.trainer.model.v2.Programme("d28", "t", listOf(Week("w", days = listOf(
            Day(0, "d", 10, false, listOf(Item("k1", "3x10"), Item("k2", "30s"))),
        ))), mapOf("k1" to ex))
        assertEquals(setOf("k1", "k2", "day0.item0", "day0.item1", BuiltInIds.TIMER_SESSION), BuiltInIds.designer(p))
    }

    /** Only UploadIds.kt may build upload bodies, so no caller can skip the id swap (D28). */
    @Test fun onlyUploadIdsCallsToUploadBatches() {
        val call = Regex("""(?<!fun )\btoUploadBatches\(""")
        val callers = File("src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { call.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(listOf("UploadIds.kt"), callers)
    }

    @Test fun postRunResultsKeepTheirCodesAndSendPostRunOnlyWithTheFlag() {
        val routine = mapOf("post-run-v1" to setOf("full", "short", "pr-walk")) + builtIn
        val pr = result("pr1", "post-run-v1", "full", "pr-walk")
        val day = result("r1", "d28", "day-1", "e1")
        val on = UploadPrep.prepare(listOf(pr, day), UploadIdMap(), ProgrammeOrigin(routine, emptySet()), now, sendActivity = true)
            .batches.single().body
        assertTrue(on, on.contains("\"programmeId\":\"post-run-v1\""))
        assertTrue(on, on.contains("\"activity\":\"post_run\""))
        assertTrue(on, on.contains("\"activity\":\"training\""))
        val off = UploadPrep.prepare(listOf(pr, day), UploadIdMap(), ProgrammeOrigin(routine, emptySet()), now, sendActivity = false)
            .batches.single().body
        assertFalse(off, off.contains("activity"))
    }

    @Test fun withTheFlagOffAPostRunResultIsHeldLocallyNotSentUnlabelled() {
        val routine = mapOf("post-run-v1" to setOf("full", "pr-walk")) + builtIn
        val pr = result("pr1", "post-run-v1", "full", "pr-walk")
        val day = result("r1", "d28", "day-1", "e1")
        val ids = UploadIdMap()
        val plan = UploadPrep.prepare(listOf(pr, day), ids, ProgrammeOrigin(routine, emptySet()), now, sendActivity = false)
        assertEquals(listOf(com.elasticninja.trainer.data.ResultExport.LocalReject("pr1", "activity_off")), plan.rejected)
        assertEquals(listOf("r1"), plan.batches.single().resultIds)
        assertFalse(plan.batches.single().body.contains("post-run-v1"))
        assertFalse(ids.changed)
        // An import that reused the id is training, so it still goes (with swapped ids).
        val imported = UploadPrep.prepare(listOf(pr), UploadIdMap(), ProgrammeOrigin(routine, setOf("post-run-v1")), now, sendActivity = false)
        assertTrue(imported.rejected.isEmpty())
    }

    @Test fun anImportReusingThePostRunIdIsTrainingWithSwappedIds() {
        val routine = mapOf("post-run-v1" to setOf("full", "pr-walk"))
        val r = result("pr1", "post-run-v1", "full", "pr-walk")
        assertEquals("training", UploadPrep.activity(r, ProgrammeOrigin(routine, setOf("post-run-v1"))))
        assertEquals("training", UploadPrep.activity(r.copy(sessionId = "made-up"), ProgrammeOrigin(routine, emptySet())))
        assertEquals("post_run", UploadPrep.activity(r, ProgrammeOrigin(routine, emptySet())))
        val body = UploadPrep.prepare(listOf(r), UploadIdMap(), ProgrammeOrigin(routine, setOf("post-run-v1")), now, sendActivity = true)
            .batches.single().body
        assertFalse(body, body.contains("post-run-v1"))
    }

    @Test fun builtInRoutineIdsAreItsSessionKeysAndExerciseCodes() {
        val loaded = com.elasticninja.trainer.data.routine.RoutineLoader.load(File("src/main/assets/programmes/post-run-v1.json").readText())!!
        val known = BuiltInIds.routine(loaded.routine)
        assertTrue(known.containsAll(setOf("full", "short", "pr-walk", "pr-bridge", "pr-balance")))
        assertEquals(loaded.routine.sessions.size + loaded.routine.exercises.size, known.size)
    }

    // --- the days-done path id (D46) ---

    private val anyOrigin = { _: UploadIdTable -> ProgrammeOrigin(builtIn, emptySet()) }

    @Test fun progressIdReturnsAnExistingSwapWithoutSaving() = runTest {
        val ids = UploadIdStore(tableFile)
        ids.prepare(listOf(result("r1", "my-plan", "w1d1", "squat")), anyOrigin, now)
        val swap = ids.table().programmes.getValue("my-plan")
        val before = tableFile.readText()
        assertEquals(swap, ids.progressProgrammeId("my-plan", anyOrigin, save = false))
        assertEquals(swap, ids.progressProgrammeId("my-plan", anyOrigin, save = true))
        assertEquals(before, tableFile.readText())
        assertEquals("d28", ids.progressProgrammeId("d28", anyOrigin, save = false)) // built in: its own id
    }

    @Test fun progressIdWithoutSaveNeverMakesANewSwap() = runTest {
        val ids = UploadIdStore(tableFile)
        assertNull(ids.progressProgrammeId("new-plan", anyOrigin, save = false))
        assertFalse(tableFile.exists())
        ids.prepare(listOf(result("r1", "my-plan", "w1d1", "squat")), anyOrigin, now)
        val before = tableFile.readText()
        assertNull(ids.progressProgrammeId("new-plan", anyOrigin, save = false))
        assertEquals(before, tableFile.readText()) // the table is untouched
    }

    @Test fun progressIdWithSaveSavesTheNewSwapBeforeReturningIt() = runTest {
        val id = UploadIdStore(tableFile).progressProgrammeId("new-plan", anyOrigin, save = true)!!
        assertTrue(format.matches(id))
        assertEquals(id, UploadIdStore(tableFile).table().programmes["new-plan"]) // a fresh store reads it from disk
        assertEquals(id, UploadIdStore(tableFile).progressProgrammeId("new-plan", anyOrigin, save = false))
    }
}
