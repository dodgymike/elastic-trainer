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

    @Test fun corruptUserFileIsQuarantinedAndReseeded() = runTest {
        repo().load()
        File(dir, "user.json").writeText("{not json")
        val r = repo()
        r.load()
        assertTrue(File(dir, "user.json.corrupt").exists())
        assertEquals(20000L, r.data.value!!.user.startEpochDay)
    }

    @Test fun corruptBundleFileIsQuarantinedAndReseeded() = runTest {
        repo().load()
        File(dir, "bundle.json").writeText("")
        val r = repo()
        r.load()
        assertTrue(File(dir, "bundle.json.corrupt").exists())
        assertEquals(15, r.data.value!!.bundle.programme.sessions.size)
    }

    @Test fun overrideMergesNonNullFields() = runTest {
        val r = repo()
        r.load()
        r.saveOverride("squat", TimingOverride(repSeconds = 2.0))
        r.saveOverride("squat", TimingOverride(restSeconds = 60))
        assertEquals(TimingOverride(2.0, 60), r.data.value!!.user.overrides["squat"])
        r.saveOverride("squat", TimingOverride(repSeconds = 4.0))
        assertEquals(TimingOverride(4.0, 60), r.data.value!!.user.overrides["squat"])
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
        assertEquals(setOf("bundle.json", "user.json"), dir.list()!!.toSet())
    }
}
