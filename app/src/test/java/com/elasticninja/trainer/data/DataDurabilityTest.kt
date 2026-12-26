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
        assertEquals(setOf("bundle.json", "user.json"), dir.list()!!.toSet())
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
}
