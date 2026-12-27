package com.elasticninja.trainer.data.routine

import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.StorageLayout
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The post-run log (D40): its own file, survives a restart, never part of programme progress. */
class RoutineLogTest {
    private val files: File = Files.createTempDirectory("routine-log").toFile()
    private val dir = File(files, StorageLayout.PROGRAMMES_DIR)
    private fun log() = RoutineLog(dir, root = files)

    private fun result(id: String, at: Long, session: String = "full", completed: Boolean = true) = SessionResult(
        id = id, programmeId = RoutineLoader.POST_RUN_ID, sessionId = session, startedAtEpochMs = at - 60_000,
        finishedAtEpochMs = at, activeSeconds = 60, completed = completed,
        exercises = listOf(ExerciseLog("pr-bridge", 2, 20, 60, skipped = false), ExerciseLog("pr-walk", 0, 0, 0, skipped = true)),
    )

    private val programme = Programme(
        id = "fx", title = "Fixture",
        weeks = listOf(Week(name = "W1", text = "", days = listOf(Day(0, "Day one", 10, false, listOf(Item("a", "1 × 30 sec")))))),
        exercises = mapOf("a" to Exercise("a", "stretch", "Move A", "How")),
    )

    @Test fun savedSessionsSurviveARestart() = runBlocking {
        val first = log()
        assertTrue(first.load().isEmpty())
        assertTrue(first.record(result("a", 1_000)))
        assertTrue(first.record(result("b", 2_000, session = "short", completed = false)))
        val reopened = log()
        assertEquals(listOf("a", "b"), reopened.load().map { it.id })
        assertEquals(result("b", 2_000, session = "short", completed = false), reopened.records.value.last())
    }

    @Test fun aRetriedSaveReplacesNotDuplicates() = runBlocking {
        val l = log()
        l.record(result("a", 1_000, completed = false))
        l.record(result("a", 3_000))
        assertEquals(1, log().load().size)
        assertEquals(3_000L, log().load().single().finishedAtEpochMs)
    }

    @Test fun keepsOnlyTheNewestUpToTheCap() = runBlocking {
        val l = RoutineLog(dir, root = files, maxRecords = 3)
        (1..5).forEach { l.record(result("r$it", it * 1_000L)) }
        assertEquals(listOf("r3", "r4", "r5"), log().load().map { it.id })
    }

    @Test fun aCorruptFileIsSetAsideAndANewLogStarts() = runBlocking {
        dir.mkdirs()
        File(dir, RoutineLog.FILE).writeText("{ not json")
        val l = log()
        assertTrue(l.load().isEmpty())
        assertTrue(File(files, StorageLayout.QUARANTINE_DIR).listFiles().orEmpty().any { it.name.startsWith(RoutineLog.FILE) })
        assertTrue(l.record(result("a", 1_000)))
        assertEquals(1, log().load().size)
    }

    @Test fun clearRemovesTheLog() = runBlocking {
        val l = log()
        l.record(result("a", 1_000))
        assertTrue(l.clear())
        assertTrue(l.records.value.isEmpty())
        assertFalse(File(dir, RoutineLog.FILE).exists())
        assertTrue(log().load().isEmpty())
    }

    @Test fun neverTouchesProgrammeProgressAndTheyShareTheFolder() = runBlocking {
        val store = ProgrammeStore(dir, root = files)
        val before = store.load(programme)
        assertTrue(before.state.done.isEmpty())
        log().record(result("a", 1_000))
        // Programme progress is unchanged by a post-run session: no day done, nothing ticked.
        val after = ProgrammeStore(dir, root = files).load(programme)
        assertEquals(before, after)
        // And the programme store's own Clear all leaves the log for the app's Clear all to remove.
        store.save(programme, ProgrammeProgress(ProgressState(programmeId = "fx", done = setOf(0))))
        assertTrue(store.clearAll(confirm = true))
        assertEquals(1, log().load().size)
        assertTrue(ProgrammeStore(dir, root = files).load(programme).state.done.isEmpty())
    }

    @Test fun clearAlsoRemovesSetAsideAndTempCopies() = runBlocking {
        dir.mkdirs()
        File(dir, RoutineLog.FILE).writeText("{ not json")
        val l = log()
        l.load() // sets the corrupt file aside
        val tmp = File(files, StorageLayout.TMP_DIR).apply { mkdirs() }
        File(tmp, RoutineLog.FILE + "123.tmp").writeText("left by a crash")
        l.record(result("a", 1_000))
        assertTrue(l.clear())
        listOf(dir, File(files, StorageLayout.QUARANTINE_DIR), tmp).forEach { d ->
            assertTrue(d.path, d.listFiles().orEmpty().none { it.name.startsWith(RoutineLog.FILE) })
        }
    }

    @Test fun anOversizeFileIsSetAsideUnread() = runBlocking {
        dir.mkdirs()
        val f = File(dir, RoutineLog.FILE)
        f.writeText(" ".repeat((RoutineLog.MAX_FILE_BYTES + 1).toInt()))
        assertTrue(log().load().isEmpty())
        assertFalse(f.exists())
        assertTrue(File(files, StorageLayout.QUARANTINE_DIR).listFiles().orEmpty().any { it.name.startsWith(RoutineLog.FILE) })
    }

    @Test fun anUnreadableFileIsNeverOverwritten() = runBlocking {
        log().record(result("a", 1_000))
        val failingReads = object : com.elasticninja.trainer.data.FileOps by com.elasticninja.trainer.data.RealFileOps {
            override fun readText(file: File): String = throw java.io.IOException("read failed")
        }
        val l = RoutineLog(dir, failingReads, root = files)
        assertFalse(l.record(result("b", 2_000)))
        assertFalse(l.remove("a"))
        // The file still holds the first session.
        assertEquals(listOf("a"), log().load().map { it.id })
    }

    @Test fun removeDropsOneSession() = runBlocking {
        val l = log()
        l.record(result("a", 1_000)); l.record(result("b", 2_000))
        assertTrue(l.remove("a"))
        assertTrue(l.remove("missing"))
        assertEquals(listOf("b"), log().load().map { it.id })
    }

    @Test fun deleteAllProgressClearsTheLogKeptWithProgress() {
        // Source pin, like BackupRulesTest: the app's Clear all clears this log, which lives in the backed-up folder.
        val app = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(Regex("""val routineLog = RoutineLog\(File\(app\.filesDir, StorageLayout\.PROGRAMMES_DIR\)""").containsMatchIn(app))
        val clear = app.substringAfter("suspend fun clearAllProgress(").substringBefore("\n    }\n")
        assertTrue(clear.contains("routineLog.clear()"))
    }

    @Test fun theSeenFlagIsKeptAcrossInstances() {
        val f = File(files, SeenFlag.POST_RUN_SAFETY_FILE)
        assertFalse(SeenFlag(f).seen())
        assertTrue(SeenFlag(f).markSeen())
        assertTrue(SeenFlag(f).seen())
    }
}
