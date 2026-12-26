package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.StorageLayout
import com.elasticninja.trainer.data.TestFixtures
import com.elasticninja.trainer.data.clearAllProgress
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** The file-backed outbox (D29): persistence, corrupt files, clear-all and where it lives. */
class OutboxStoreTest {
    private val base: File = createTempDirectory("outbox").toFile()
    private val filesDir = File(base, "files").apply { mkdirs() }
    private val noBackup = File(base, "no_backup").apply { mkdirs() }
    private val dir = OutboxStore.location(noBackup, filesDir)
    private var now = 1_000_000L
    private fun store() = OutboxStore(dir, { now }, Random(1))

    @Test fun entriesSurviveARestart() = runTest {
        val a = store()
        assertTrue(a.enqueue("r1", "u1", uploadEnabled = true))
        assertTrue(a.enqueue("r2", "u2", uploadEnabled = true))
        assertTrue(a.signOut("u2"))
        val b = store()
        assertEquals(listOf("r1"), b.pendingFor("u1").map { it.resultId })
        assertEquals(mapOf("u2" to now), b.state().signedOutAtEpochMs)
    }

    @Test fun nothingIsWrittenWhenNothingIsQueued() = runTest {
        assertTrue(store().enqueue("r1", null, uploadEnabled = true))
        assertTrue(store().enqueue("r1", "u1", uploadEnabled = false))
        assertFalse(File(dir, OutboxStore.FILE).exists())
    }

    @Test fun theFileHoldsIdsAndCodesOnly() = runTest {
        val s = store()
        s.enqueue("r1", "u1", uploadEnabled = true)
        s.onOutcome("u1", listOf("r1"), UploadOutcome.Rejected("Some long sentence from a server"))
        val text = File(dir, OutboxStore.FILE).readText()
        assertFalse(text.contains("sentence"))
        assertTrue(text.contains("\"lastError\":\"rejected\""))
    }

    @Test fun outcomesArePersistedAndSignalled() = runTest {
        val s = store()
        s.enqueue("r1", "u1", uploadEnabled = true)
        assertEquals(UploadSignal.RefreshThenRetry, s.onOutcome("u1", listOf("r1"), UploadOutcome.Unauthorized))
        assertEquals(UploadSignal.WaitUntil(now + 5_000), s.onOutcome("u1", listOf("r1"), UploadOutcome.RateLimited(5)))
        assertTrue(store().dueFor("u1").isEmpty())
        now += 5_000
        assertEquals(listOf("r1"), store().dueFor("u1").map { it.resultId })
        assertEquals(UploadSignal.Continue, s.onOutcome("u1", listOf("r1"), UploadOutcome.Accepted))
        assertTrue(store().state().entries.isEmpty())
    }

    @Test fun purgesRunThroughTheStore() = runTest {
        val s = store()
        s.enqueue("r1", "u1", uploadEnabled = true)
        s.enqueue("r2", "u2", uploadEnabled = true)
        s.enqueue("r3", "u3", uploadEnabled = true)
        s.signOut("u1")
        now += Outbox.SIGNED_OUT_KEEP_MS
        s.purgeExpired()
        s.accountGone("u2")
        assertEquals(listOf("r3"), store().state().entries.map { it.resultId })
        s.accountDeleted("u3")
        assertTrue(store().state().entries.isEmpty())
    }

    @Test fun aCorruptFileIsSetAsideAndTheOutboxStartsEmpty() = runTest {
        dir.mkdirs()
        File(dir, OutboxStore.FILE).writeText("{ not json")
        val s = store()
        assertTrue(s.state().entries.isEmpty())
        assertEquals(1, File(dir, OutboxStore.QUARANTINE_DIR).listFiles()!!.size)
        assertTrue(s.enqueue("r1", "u1", uploadEnabled = true))
        assertEquals(1, store().state().entries.size)
    }

    @Test fun clearAllRemovesTheFileTempAndSetAsideCopies() = runTest {
        val s = store()
        s.enqueue("r1", "u1", uploadEnabled = true)
        File(dir, OutboxStore.TMP_DIR).apply { mkdirs() }.resolve("${OutboxStore.FILE}123.tmp").writeText("x")
        File(dir, OutboxStore.QUARANTINE_DIR).apply { mkdirs() }.resolve("${OutboxStore.FILE}.corrupt-1").writeText("x")
        assertTrue(s.clearAll())
        assertTrue(s.state().entries.isEmpty())
        assertEquals(emptyList<File>(), dir.walk().filter { it.isFile }.toList())
    }

    @Test fun clearAllProgressAlsoClearsTheOutbox() = runTest {
        val repo = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
        repo.load()
        repo.recordResult(TestFixtures.result())
        val programmes = ProgrammeStore(File(filesDir, StorageLayout.PROGRAMMES_DIR), root = filesDir)
        val outbox = store()
        outbox.enqueue("r1", "u1", uploadEnabled = true)
        assertFalse(clearAllProgress(programmes, repo, confirm = false, outbox = outbox))
        assertEquals(1, store().state().entries.size)
        assertTrue(clearAllProgress(programmes, repo, confirm = true, outbox = outbox))
        assertTrue(store().state().entries.isEmpty())
        assertFalse(File(dir, OutboxStore.FILE).exists())
    }

    @Test fun theOutboxNeverLivesUnderFilesDir() {
        assertFalse(dir.toPath().startsWith(filesDir.canonicalFile.toPath()))
        assertEquals(File(noBackup, OutboxStore.DIR).canonicalFile, dir)
        assertThrows(IllegalArgumentException::class.java) { OutboxStore.location(File(filesDir, "nb"), filesDir) }
        assertThrows(IllegalArgumentException::class.java) { OutboxStore.location(File(filesDir, "../files"), filesDir) }
    }

    @Test fun theAppBuildsTheOutboxFromNoBackupFilesDir() {
        val src = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(src.contains("OutboxStore(OutboxStore.location(app.noBackupFilesDir, app.filesDir))"))
    }

    @Test fun uploadSettingDefaultsOffAndSurvivesARestartAndAnImport() = runTest {
        val a = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
        a.load()
        assertFalse(a.data.value!!.user.upload.uploadEnabled)
        assertTrue(a.setUploadEnabled(true))
        val b = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
        b.load()
        assertTrue(b.data.value!!.user.upload.uploadEnabled)
        val bundle = com.elasticninja.trainer.data.AppJson.encodeToString(
            com.elasticninja.trainer.model.ProgrammeBundle.serializer(), TestFixtures.bundle(id = "other"),
        )
        assertTrue(b.importBundle(bundle) is com.elasticninja.trainer.data.ImportResult.Ok)
        assertTrue(b.data.value!!.user.upload.uploadEnabled)
        assertTrue(b.setUploadEnabled(false))
        val c = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
        c.load()
        assertFalse(c.data.value!!.user.upload.uploadEnabled)
    }
}
