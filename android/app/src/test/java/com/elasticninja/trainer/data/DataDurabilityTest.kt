package com.elasticninja.trainer.data

import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.TimingOverride
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** ET-19 durability, the v1 upgrade (ET-34) and per-programme overrides (ET-29 a, b, f). */
@OptIn(ExperimentalCoroutinesApi::class)
class DataDurabilityTest {
    private val dir: File = createTempDirectory("durable").toFile()
    private var today = 20000L
    private val p = "snowboard-5wk"

    /** Process death: an Error is not caught by the repository's IOException handling or rollback. */
    private class SimulatedCrash : Error("simulated crash")

    /** Real file ops that record each step and can die before the [crashAtMove]th rename (1-based). */
    private class ScriptedOps(var crashAtMove: Int = 0) : FileOps {
        val log = mutableListOf<String>()
        private var moves = 0
        override fun writeSynced(file: File, text: String) = RealFileOps.writeSynced(file, text)
        override fun moveAtomic(from: File, to: File) {
            if (++moves == crashAtMove) throw SimulatedCrash()
            RealFileOps.moveAtomic(from, to)
            log += "move:${to.name}"
        }
        override fun syncDir(dir: File) {
            log += "sync:${dir.name}"
        }
    }

    private fun repo(ops: FileOps = RealFileOps) = FileTrainerRepository(dir, { TestFixtures.seedText }, { today }, ops)

    private fun bundleJson(id: String = "p") = AppJson.encodeToString(ProgrammeBundle.serializer(), TestFixtures.bundle(id))

    // --- ET-19 (1): import is atomic ---

    @Test fun crashBetweenTheTwoImportMovesIsFinishedOnNextLoadWithoutResettingDates() = runTest {
        repo().apply { load(); recordResult(TestFixtures.result()) }
        // Moves: 1 journal, 2 bundle, 3 user. Die after the bundle is in place, before user.json.
        val ops = ScriptedOps(crashAtMove = 3)
        assertThrows(SimulatedCrash::class.java) { kotlinx.coroutines.runBlocking { repo(ops).importBundle(bundleJson()) } }
        assertTrue(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
        today = 30000L
        val r = repo()
        r.load()
        val d = r.data.value!!
        assertEquals("p", d.bundle.programme.id)
        assertEquals("p", d.user.programmeId)
        assertEquals("dates come from the import, not the restart", 20000L, d.user.startEpochDay)
        assertEquals(1, d.user.results.size)
        assertFalse(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
    }

    @Test fun crashBeforeTheJournalCommitLeavesTheOldProgramme() = runTest {
        repo().apply { load(); setEventDate(21000L) }
        assertThrows(SimulatedCrash::class.java) {
            kotlinx.coroutines.runBlocking { repo(ScriptedOps(crashAtMove = 1)).importBundle(bundleJson()) }
        }
        today = 30000L
        val r = repo()
        r.load()
        assertEquals(p, r.data.value!!.bundle.programme.id)
        assertEquals(21000L, r.data.value!!.user.eventEpochDay)
        assertEquals(20000L, r.data.value!!.user.startEpochDay)
    }

    @Test fun successfulImportLeavesNoJournal() = runTest {
        val r = repo()
        r.load()
        assertTrue(r.importBundle(bundleJson()) is ImportResult.Ok)
        assertEquals(setOf("bundle.json", "user.json", StorageLayout.TMP_DIR), dir.list()!!.toSet())
        assertEquals(0, File(dir, StorageLayout.TMP_DIR).list()!!.size)
    }

    // --- ET-19 (2): directory fsync after every rename ---

    @Test fun everyRenameIsFollowedByADirectorySync() = runTest {
        val ops = ScriptedOps()
        val r = repo(ops)
        r.load()
        r.setEventDate(21000L)
        r.importBundle(bundleJson())
        val moves = ops.log.indices.filter { ops.log[it].startsWith("move:") }
        assertTrue(moves.size >= 5)
        moves.forEach { assertEquals("sync:${dir.name}", ops.log.getOrNull(it + 1)) }
    }

    // --- ET-19 (3): a repeated save error is a new event ---

    @Test fun repeatedIdenticalWriteErrorsAreDistinctEvents() = runTest {
        val r = repo()
        r.load()
        File(dir, "user.json").delete()
        File(dir, "user.json").mkdir()
        File(dir, "user.json/keep").writeText("x")
        val seen = mutableListOf<WriteError?>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { r.writeError.toList(seen) }
        r.setEventDate(1L)
        r.setEventDate(2L)
        job.cancel()
        val errors = seen.filterNotNull()
        assertEquals(2, errors.size)
        assertEquals(errors[0].message, errors[1].message)
        assertNotEquals(errors[0].id, errors[1].id)
    }

    // --- v1 upgrade ---

    private fun installV1() {
        dir.mkdirs()
        File(dir, "bundle.json").writeText(TestFixtures.seedText)
        File("src/test/resources/v1/user.json").copyTo(File(dir, "user.json"))
    }

    @Test fun v1UserKeepsDatesResultsAndOverridesUnderTheFiveWeekId() = runTest {
        installV1()
        today = 30000L
        val r = repo()
        r.load()
        val user = r.data.value!!.user
        assertEquals(p, user.programmeId)
        assertEquals(19990L, user.startEpochDay)
        assertEquals(20030L, user.eventEpochDay)
        assertEquals(listOf("v1-result-1"), user.results.map { it.id })
        assertEquals(840, user.results.single().activeSeconds)
        assertEquals(
            mapOf("$p:squat" to TimingOverride(2.5, null), "$p:plank" to TimingOverride(null, 60)),
            user.overrides,
        )
        // Upgrade is written once and is idempotent.
        val again = repo()
        again.load()
        assertEquals(user, again.data.value!!.user)
        // The summary and the runner still see the old choices.
        val d = again.data.value!!
        val session = d.bundle.programme.sessions.first { it.id == "w1d1" }
        val plan = SessionPlanner.plan(session, d.exercisesById, d.user.overrides, p)
        assertEquals(2.5, plan.first { it.exercise.id == "squat" }.repSeconds, 0.0)
        assertEquals(60, plan.first { it.exercise.id == "plank" }.restSeconds)
        assertEquals(1, ProgressSummary.from(d, 30000L).sessionsDone)
    }

    @Test fun v1MigrationIsPureAndKeepsAKeyedValueFirst() {
        val user = AppJson.decodeFromString<com.elasticninja.trainer.model.UserState>(File("src/test/resources/v1/user.json").readText())
        val withKeyed = user.copy(overrides = user.overrides + ("$p:squat" to TimingOverride(restSeconds = 30)))
        val out = V1Migration.migrate(withKeyed, p)
        assertEquals(TimingOverride(2.5, 30), out.overrides["$p:squat"])
        assertEquals(out, V1Migration.migrate(out, p))
        assertEquals(user.results, out.results)
    }

    // --- per-programme overrides ---

    @Test fun firstKeyedWriteKeepsTheV1PaceWhenOnlyRestChanges() = runTest {
        installV1()
        val r = repo()
        r.load()
        assertTrue(r.saveOverride(p, "squat", TimingOverride(restSeconds = 45)))
        assertEquals(TimingOverride(2.5, 45), r.data.value!!.user.overrides["$p:squat"])
    }

    @Test fun overridesOfTwoProgrammesStayApart() = runTest {
        val r = repo()
        r.load()
        r.saveOverride(p, "squat", TimingOverride(repSeconds = 2.0))
        r.saveOverride("other", "squat", TimingOverride(restSeconds = 10))
        val o = r.data.value!!.user.overrides
        assertEquals(TimingOverride(2.0, null), o["$p:squat"])
        assertEquals(TimingOverride(null, 10), o["other:squat"])
        assertNull(o["squat"])
    }

    @Test fun importKeepsKeyedOverridesWhoseExerciseStillExists() = runTest {
        val r = repo()
        r.load()
        r.saveOverride(p, "a", TimingOverride(2.0, 20))
        r.saveOverride("p", "a", TimingOverride(4.0, 40))
        r.saveOverride(p, "squat", TimingOverride(2.0, 20))
        r.importBundle(bundleJson("p"))
        val o = r.data.value!!.user.overrides
        assertEquals(setOf("$p:a", "p:a"), o.keys)
        val d = r.data.value!!
        val plan = SessionPlanner.plan(d.bundle.programme.sessions.first(), d.exercisesById, o, "p")
        assertEquals(4.0, plan.first().repSeconds, 0.0)
    }

    // --- review fixes: a journal that outlives its import is never replayed ---

    /** Real file ops whose deletes of [failDeletes] and moves onto [failMovesTo] fail while [on]. */
    private class FailingOps(val failDeletes: Set<String> = emptySet(), val failMovesTo: Set<String> = emptySet()) : FileOps {
        var on = true
        var moveFailuresLeft = Int.MAX_VALUE
        override fun writeSynced(file: File, text: String) = RealFileOps.writeSynced(file, text)
        override fun moveAtomic(from: File, to: File) {
            if (on && to.name in failMovesTo && moveFailuresLeft-- > 0) throw java.io.IOException("move refused")
            RealFileOps.moveAtomic(from, to)
        }
        override fun syncDir(dir: File) = Unit
        override fun delete(file: File): Boolean = if (on && file.name in failDeletes) false else file.delete()
    }

    @Test fun aJournalLeftAfterASuccessfulImportIsNotReplayedOverLaterProgress() = runTest {
        val ops = FailingOps(failDeletes = setOf(FileTrainerRepository.IMPORT_JOURNAL))
        val r = repo(ops)
        r.load()
        assertTrue(r.importBundle(bundleJson()) is ImportResult.Ok)
        assertTrue(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
        assertTrue(r.recordResult(TestFixtures.result("after-import", programmeId = "p")))
        r.setEventDate(25000L)
        repeat(2) {
            val again = repo()
            again.load()
            val user = again.data.value!!.user
            assertEquals(listOf("after-import"), user.results.map { it.id })
            assertEquals(25000L, user.eventEpochDay)
        }
        assertFalse(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
    }

    @Test fun aFailedRestoreKeepsTheJournalButNeverReplaysOverLaterProgress() = failedRollback(moveFailures = Int.MAX_VALUE)

    @Test fun aFailedRollbackDeleteKeepsTheJournalButNeverReplaysOverLaterProgress() = failedRollback(moveFailures = 1)

    private fun failedRollback(moveFailures: Int) = runTest {
        repo().load()
        val ops = FailingOps(failDeletes = setOf(FileTrainerRepository.IMPORT_JOURNAL), failMovesTo = setOf("user.json"))
        ops.moveFailuresLeft = moveFailures
        val r = repo(ops)
        r.load()
        ops.on = true
        val res = r.importBundle(bundleJson())
        assertTrue(res is ImportResult.Invalid)
        assertEquals(listOf(FileTrainerRepository.IMPORT_PENDING), (res as ImportResult.Invalid).errors)
        assertTrue(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
        assertEquals(p, r.data.value!!.bundle.programme.id)
        ops.on = false
        assertTrue(r.recordResult(TestFixtures.result("kept")))
        val again = repo()
        again.load()
        assertEquals(p, again.data.value!!.bundle.programme.id)
        assertEquals(listOf("kept"), again.data.value!!.user.results.map { it.id })
        assertFalse(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
    }

    @Test fun aJournalWithAnInvalidBundleIsQuarantinedNotApplied() = runTest {
        repo().load()
        val bad = TestFixtures.bundle("p").let { it.copy(exercises = it.exercises.take(1)) } // sessions name a missing exercise
        val user = com.elasticninja.trainer.model.UserState("p", 1, 2, importId = "x")
        val journal = FileTrainerRepository.ImportJournal(bad, user, FileTrainerRepository.hashOf(File(dir, "user.json").readText()))
        File(dir, FileTrainerRepository.IMPORT_JOURNAL).writeText(AppJson.encodeToString(FileTrainerRepository.ImportJournal.serializer(), journal))
        val r = repo()
        r.load()
        assertEquals(p, r.data.value!!.bundle.programme.id)
        assertTrue(File(dir, StorageLayout.QUARANTINE_DIR).list()!!.any { it.startsWith("${FileTrainerRepository.IMPORT_JOURNAL}.corrupt-") })
    }

    @Test fun importKeepsOtherProgrammesOverridesUntouched() = runTest {
        val r = repo()
        r.load()
        r.saveOverride("d28", "x", TimingOverride(3.0, 25))
        r.saveOverride(p, "squat", TimingOverride(2.0, 20))
        r.importBundle(bundleJson("p"))
        val o = r.data.value!!.user.overrides
        assertEquals(TimingOverride(3.0, 25), o["d28:x"])
        assertNull("the outgoing v1 plan's override for an exercise the new bundle lacks goes", o["$p:squat"])
    }

    @Test fun clearProgressNeedsConfirmRemovesResultsResetsStartAndKeepsEventDateAndOverrides() = runTest {
        val r = repo()
        r.load()
        r.setEventDate(25000L)
        r.recordResult(TestFixtures.result())
        r.saveOverride(p, "squat", TimingOverride(2.0, 20))
        assertFalse(r.clearProgress(confirm = false))
        assertEquals(1, r.data.value!!.user.results.size)
        today = 20010L
        assertTrue(r.clearProgress(confirm = true))
        for (user in listOf(r.data.value!!.user, repo().also { it.load() }.data.value!!.user)) {
            assertTrue(user.results.isEmpty())
            assertEquals("start date resets to today", 20010L, user.startEpochDay)
            assertEquals("event date is kept", 25000L, user.eventEpochDay)
            assertEquals("overrides are preferences, kept", TimingOverride(2.0, 20), user.overrides["$p:squat"])
        }
    }

    @Test fun clearProgressDeletesOldCopiesOfTheUserStateOnly() = runTest {
        val r = repo()
        r.load()
        val q = File(dir, StorageLayout.QUARANTINE_DIR).apply { mkdirs() }
        val t = File(dir, StorageLayout.TMP_DIR).apply { mkdirs() }
        val gone = listOf(
            File(q, "user.json.corrupt-1"), File(q, "${FileTrainerRepository.IMPORT_JOURNAL}.corrupt-2"),
            File(dir, FileTrainerRepository.IMPORT_JOURNAL), File(t, "user.json99.tmp"), File(t, "import.journal77.tmp"),
        )
        val kept = listOf(File(q, "bundle.json.corrupt-3"), File(q, "progress-d28.json.corrupt-4"), File(t, "bundle.json99.tmp"))
        (gone + kept).forEach { it.writeText("x") }
        assertTrue(r.clearProgress(confirm = true))
        gone.forEach { assertFalse(it.name, it.exists()) }
        kept.forEach { assertTrue(it.name, it.exists()) }
    }

    @Test fun aFailedLeftoverDeleteIsReportedButTheClearStillSucceeds() = runTest {
        val ops = FailingOps(failDeletes = setOf("user.json.corrupt-1"))
        val r = repo(ops)
        r.load()
        r.recordResult(TestFixtures.result())
        File(dir, StorageLayout.QUARANTINE_DIR).mkdirs()
        File(dir, "${StorageLayout.QUARANTINE_DIR}/user.json.corrupt-1").writeText("x")
        assertTrue(r.clearProgress(confirm = true))
        assertTrue(r.data.value!!.user.results.isEmpty())
        assertNotNull(r.writeError.value)
    }

    // --- ET-52: journal read errors and the byte cap ---

    @Test fun aJournalReadErrorLeavesTheJournalForRetry() = runTest {
        repo().apply { load(); recordResult(TestFixtures.result()) }
        // Moves: 1 journal, 2 bundle. Die after the journal commits, before anything else moves.
        assertThrows(SimulatedCrash::class.java) { kotlinx.coroutines.runBlocking { repo(ScriptedOps(crashAtMove = 2)).importBundle(bundleJson()) } }
        val journal = File(dir, FileTrainerRepository.IMPORT_JOURNAL)
        val unreadable = object : FileOps by RealFileOps {
            override fun readText(file: File): String =
                if (file.name == FileTrainerRepository.IMPORT_JOURNAL) throw java.io.IOException("busy") else RealFileOps.readText(file)
        }
        val r = repo(unreadable)
        r.load()
        assertEquals(p, r.data.value!!.bundle.programme.id)
        assertEquals(FileTrainerRepository.REPLAY_RETRY, r.writeError.value!!.message)
        assertTrue(journal.exists())
        assertFalse(File(dir, StorageLayout.QUARANTINE_DIR).list().orEmpty().any { it.startsWith("${FileTrainerRepository.IMPORT_JOURNAL}.") })
        val again = repo()
        again.load()
        assertEquals("the retry finishes the import", "p", again.data.value!!.bundle.programme.id)
        assertEquals(1, again.data.value!!.user.results.size)
        assertFalse(journal.exists())
    }

    @Test fun journalCapIsInUtf8Bytes() {
        val max = FileTrainerRepository.MAX_JOURNAL_BYTES
        assertEquals(BundleValidator.MAX_CHARS * 3 + 1024 * 1024, max)
        val twoByte = "\u00e9".repeat(max / 2)
        assertTrue(FileTrainerRepository.journalFits(twoByte))
        assertFalse("one byte over, though far fewer chars than bytes", FileTrainerRepository.journalFits(twoByte + "a"))
    }

    private fun writeJournalOfBytes(size: Int): File {
        val user = com.elasticninja.trainer.model.UserState("p", 1, 2, importId = "x")
        val prior = FileTrainerRepository.hashOf(File(dir, "user.json").readText())
        val text = AppJson.encodeToString(FileTrainerRepository.ImportJournal.serializer(), FileTrainerRepository.ImportJournal(TestFixtures.bundle("p"), user, prior))
        val padded = text + " ".repeat(size - text.toByteArray(Charsets.UTF_8).size)
        return File(dir, FileTrainerRepository.IMPORT_JOURNAL).apply { writeText(padded) }
    }

    @Test fun aJournalOfExactlyTheCapIsReplayed() = runTest {
        repo().load()
        writeJournalOfBytes(FileTrainerRepository.MAX_JOURNAL_BYTES)
        val r = repo()
        r.load()
        assertEquals("p", r.data.value!!.bundle.programme.id)
    }

    @Test fun aJournalOneByteOverTheCapIsQuarantined() = runTest {
        repo().load()
        val journal = writeJournalOfBytes(FileTrainerRepository.MAX_JOURNAL_BYTES + 1)
        val r = repo()
        r.load()
        assertEquals(p, r.data.value!!.bundle.programme.id)
        assertFalse(journal.exists())
        assertTrue(File(dir, StorageLayout.QUARANTINE_DIR).list()!!.any { it.startsWith("${FileTrainerRepository.IMPORT_JOURNAL}.corrupt-") })
    }

    @Test fun anImportWhoseJournalWouldExceedTheCapIsRefused() = runTest {
        repo().load()
        val user = AppJson.decodeFromString(com.elasticninja.trainer.model.UserState.serializer(), File(dir, "user.json").readText())
        val big = user.copy(results = (1..2000).map { TestFixtures.result("r$it-" + "x".repeat(2100)) })
        File(dir, "user.json").writeText(AppJson.encodeToString(com.elasticninja.trainer.model.UserState.serializer(), big))
        val r = repo()
        r.load()
        val res = r.importBundle(bundleJson())
        assertTrue(res is ImportResult.Invalid)
        assertEquals(listOf(FileTrainerRepository.IMPORT_TOO_LARGE), (res as ImportResult.Invalid).errors)
        assertFalse(File(dir, FileTrainerRepository.IMPORT_JOURNAL).exists())
        assertEquals(p, r.data.value!!.bundle.programme.id)
    }

    @Test fun staleTempFilesAreSweptOnLoad() = runTest {
        dir.mkdirs()
        File(dir, StorageLayout.TMP_DIR).mkdirs()
        val stale = File(dir, "tmp/user.json123.tmp").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 11 * 60_000) }
        val fresh = File(dir, "tmp/user.json456.tmp").apply { writeText("x") }
        repo().load()
        assertFalse(stale.exists())
        assertTrue(fresh.exists())
    }

    @Test fun atMostThreeQuarantinedCopiesAreKept() {
        dir.mkdirs()
        for (t in 1L..5L) {
            File(dir, "user.json").writeText("{bad$t")
            AtomicFiles.quarantine(File(dir, "user.json"), File(dir, StorageLayout.QUARANTINE_DIR), nowMs = t)
        }
        assertEquals(
            setOf("user.json.corrupt-3", "user.json.corrupt-4", "user.json.corrupt-5"),
            File(dir, StorageLayout.QUARANTINE_DIR).list()!!.toSet(),
        )
    }

    // --- ET-63: storage failures show a fixed sentence, never exception text or a path ---

    private class SecretFailOps : FileOps {
        override fun writeSynced(file: File, text: String) {
            throw java.io.IOException("/data/user/0/secret/path")
        }
        override fun moveAtomic(from: File, to: File) = RealFileOps.moveAtomic(from, to)
        override fun syncDir(dir: File) = Unit
    }

    private fun assertPlain(r: ImportResult) {
        assertEquals(listOf(FileTrainerRepository.IMPORT_SAVE_FAILED), (r as ImportResult.Invalid).errors)
        assertFalse(r.errors.joinToString().contains("secret"))
    }

    @Test fun aStorageFailureOnImportGivesTheFixedMessage() = runTest {
        assertPlain(repo(SecretFailOps()).importBundle(bundleJson()))
    }

    @Test fun aSecurityFailureOnImportGivesTheFixedMessage() = runTest {
        val ops = object : FileOps by RealFileOps {
            override fun writeSynced(file: File, text: String) = throw SecurityException("/data/user/0/secret/path")
        }
        assertPlain(repo(ops).importBundle(bundleJson()))
    }

    @Test fun aFailingImportRecorderGivesTheFixedMessage() = runTest {
        val r = FileTrainerRepository(dir, { TestFixtures.seedText }, { today }, RealFileOps,
            recordImport = { throw java.io.IOException("/data/user/0/secret/path") })
        assertPlain(r.importBundle(bundleJson()))
    }
}
