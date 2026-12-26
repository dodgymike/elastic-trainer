package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.TimingOverride
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class FileTrainerRepositoryTest {
    private val dir: File = createTempDirectory("trainer").toFile()
    private var today = 20000L
    private fun repo() = FileTrainerRepository(dir, { TestFixtures.seedText }, { today })
    private val P = "snowboard-5wk"

    @Test fun firstLoadSeedsAndSetsDates() = runTest {
        val r = repo()
        assertNull(r.data.value)
        r.load()
        val d = r.data.value!!
        assertEquals("snowboard-5wk", d.bundle.programme.id)
        assertEquals(today, d.user.startEpochDay)
        assertEquals(today + 35, d.user.eventEpochDay)
        assertTrue(File(dir, "bundle.json").exists() && File(dir, "user.json").exists())
    }

    @Test fun changesPersistAcrossInstances() = runTest {
        val a = repo()
        a.load()
        a.setEventDate(21000L)
        a.recordResult(TestFixtures.result())
        today = 30000L
        val b = repo()
        b.load()
        assertEquals(21000L, b.data.value!!.user.eventEpochDay)
        assertEquals(20000L, b.data.value!!.user.startEpochDay)
        assertEquals(1, b.data.value!!.user.results.size)
    }

    @Test fun timerNoticeFlagDefaultsOffAndSurvivesARestart() = runTest {
        val a = repo()
        a.load()
        assertFalse(a.data.value!!.user.timerNoticeAsked)
        assertTrue(a.markTimerNoticeAsked())
        val b = repo()
        b.load()
        assertTrue(b.data.value!!.user.timerNoticeAsked)
    }

    @Test fun corruptUserFileIsQuarantinedAndReseeded() = runTest {
        repo().load()
        File(dir, "user.json").writeText("{not json")
        val r = repo()
        r.load()
        assertTrue(File(dir, StorageLayout.QUARANTINE_DIR).list()!!.any { it.startsWith("user.json.corrupt-") })
        assertEquals(20000L, r.data.value!!.user.startEpochDay)
    }

    @Test fun corruptBundleFileIsQuarantinedAndReseeded() = runTest {
        repo().load()
        File(dir, "bundle.json").writeText("")
        val r = repo()
        r.load()
        assertTrue(File(dir, StorageLayout.QUARANTINE_DIR).list()!!.any { it.startsWith("bundle.json.corrupt-") })
        assertEquals(15, r.data.value!!.bundle.programme.sessions.size)
    }

    @Test fun overrideMergesNonNullFields() = runTest {
        val r = repo()
        r.load()
        r.saveOverride(P, "squat", TimingOverride(repSeconds = 2.0))
        r.saveOverride(P, "squat", TimingOverride(restSeconds = 60))
        assertEquals(TimingOverride(2.0, 60), r.data.value!!.user.overrides["$P:squat"])
        r.saveOverride(P, "squat", TimingOverride(repSeconds = 4.0))
        assertEquals(TimingOverride(4.0, 60), r.data.value!!.user.overrides["$P:squat"])
    }

    @Test fun recordResultReplacesById() = runTest {
        val r = repo()
        r.load()
        r.recordResult(TestFixtures.result("a", completed = false))
        r.recordResult(TestFixtures.result("b", sessionId = "w1d2"))
        r.recordResult(TestFixtures.result("a", completed = true))
        val results = r.data.value!!.user.results
        assertEquals(2, results.size)
        assertTrue(results.single { it.id == "a" }.completed)
    }

    @Test fun writeBeforeLoadStillLoadsFirst() = runTest {
        val r = repo()
        r.setEventDate(12345L)
        assertEquals(12345L, r.data.value!!.user.eventEpochDay)
    }

    @Test fun noTempFilesLeftBehind() = runTest {
        val r = repo()
        r.load()
        r.recordResult(TestFixtures.result())
        assertEquals(setOf("bundle.json", "user.json", StorageLayout.TMP_DIR), dir.list()!!.toSet())
        assertEquals(0, File(dir, StorageLayout.TMP_DIR).list()!!.size)
    }

    @Test fun repeatedCorruptionKeepsEarlierQuarantineFiles() = runTest {
        repo().load()
        File(dir, "user.json").writeText("{bad1")
        repo().load()
        Thread.sleep(5)
        File(dir, "user.json").writeText("{bad2")
        repo().load()
        assertEquals(2, File(dir, StorageLayout.QUARANTINE_DIR).list()!!.count { it.startsWith("user.json.corrupt-") })
    }

    @Test fun writeFailureIsSurfacedAndLeavesDataUnchanged() = runTest {
        val r = repo()
        r.load()
        val before = r.data.value
        // Replace user.json with a non-empty directory so the atomic move fails.
        File(dir, "user.json").delete()
        File(dir, "user.json").mkdir()
        File(dir, "user.json/keep").writeText("x")
        assertEquals(false, r.recordResult(TestFixtures.result()))  // R1: caller must not treat it as saved
        r.setEventDate(1L)
        r.saveOverride(P, "squat", TimingOverride(repSeconds = 2.0))
        assertEquals(before, r.data.value)
        assertNotNull(r.writeError.value)
        File(dir, "user.json/keep").delete()
        File(dir, "user.json").delete()
        r.setEventDate(777L)
        assertNull(r.writeError.value)
        assertEquals(true, r.recordResult(TestFixtures.result()))
        assertEquals(777L, r.data.value!!.user.eventEpochDay)
    }

    @Test fun unwritableDirectoryDoesNotThrow() = runTest {
        val r = repo()
        r.load()
        val before = r.data.value
        dir.setWritable(false)
        try {
            if (!dir.canWrite()) { // skipped when running as root
                r.setEventDate(5L)
                assertNotNull(r.writeError.value)
                assertEquals(before, r.data.value)
            }
        } finally { dir.setWritable(true) }
    }
}
