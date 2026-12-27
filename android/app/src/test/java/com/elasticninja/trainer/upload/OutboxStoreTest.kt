package com.elasticninja.trainer.upload

import com.elasticninja.trainer.account.FakeCipher
import com.elasticninja.trainer.account.FilePendingLogoutStore
import com.elasticninja.trainer.account.PendingLogout
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.FileTrainerRepository
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.RealFileOps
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
        assertTrue(a.enqueue("r1", "u1", UploadSettings("u1")))
        assertTrue(a.enqueue("r2", "u2", UploadSettings("u2")))
        assertTrue(a.signOut("u2"))
        val b = store()
        assertEquals(listOf("r1"), b.pendingFor("u1").map { it.resultId })
        assertEquals(mapOf("u2" to now), b.state().signedOutAtEpochMs)
    }

    @Test fun nothingIsWrittenWhenNothingIsQueued() = runTest {
        assertTrue(store().enqueue("r1", null, UploadSettings("u1")))
        assertTrue(store().enqueue("r1", "u1", UploadSettings.OFF))
        assertFalse(File(dir, OutboxStore.FILE).exists())
    }

    @Test fun theFileHoldsIdsAndCodesOnly() = runTest {
        val s = store()
        s.enqueue("r1", "u1", UploadSettings("u1"))
        s.onOutcome("u1", listOf("r1"), UploadOutcome.Rejected("Some long sentence from a server"))
        val text = File(dir, OutboxStore.FILE).readText()
        assertFalse(text.contains("sentence"))
        assertTrue(text.contains("\"lastError\":\"rejected\""))
    }

    @Test fun outcomesArePersistedAndSignalled() = runTest {
        val s = store()
        s.enqueue("r1", "u1", UploadSettings("u1"))
        assertEquals(UploadSignal.RefreshThenRetry, s.onOutcome("u1", listOf("r1"), UploadOutcome.Unauthorized))
        assertEquals(UploadSignal.WaitUntil(now + 5_000), s.onOutcome("u1", listOf("r1"), UploadOutcome.RateLimited(5)))
        assertTrue(store().dueFor("u1", UploadSettings("u1")).isEmpty())
        now += 5_000
        assertEquals(listOf("r1"), store().dueFor("u1", UploadSettings("u1")).map { it.resultId })
        assertEquals(UploadSignal.Continue, s.onOutcome("u1", listOf("r1"), UploadOutcome.Accepted))
        assertTrue(store().state().entries.isEmpty())
    }

    @Test fun purgesRunThroughTheStore() = runTest {
        val s = store()
        s.enqueue("r1", "u1", UploadSettings("u1"))
        s.enqueue("r2", "u2", UploadSettings("u2"))
        s.enqueue("r3", "u3", UploadSettings("u3"))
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
        assertTrue(s.enqueue("r1", "u1", UploadSettings("u1")))
        assertEquals(1, store().state().entries.size)
    }

    @Test fun clearAllRemovesTheFileTempAndSetAsideCopies() = runTest {
        val s = store()
        s.enqueue("r1", "u1", UploadSettings("u1"))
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
        outbox.enqueue("r1", "u1", UploadSettings("u1"))
        assertFalse(clearAllProgress(programmes, repo, confirm = false, outbox = outbox))
        assertEquals(1, store().state().entries.size)
        assertTrue(clearAllProgress(programmes, repo, confirm = true, outbox = outbox))
        assertTrue(store().state().entries.isEmpty())
        assertFalse(File(dir, OutboxStore.FILE).exists())
    }

    @Test fun clearAllProgressKeepsALogoutWaitingToBeRetried() = runTest {
        // A logout revokes only its own token family; forgetting it would leave that family alive for 60 days (D34).
        val repo = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
        repo.load()
        val programmes = ProgrammeStore(File(filesDir, StorageLayout.PROGRAMMES_DIR), root = filesDir)
        val logouts = FilePendingLogoutStore(noBackup, FakeCipher())
        logouts.save(listOf(PendingLogout("refresh-demo", 1L)))
        val ids = UploadIdStore(UploadIdStore.location(noBackup, filesDir))
        assertTrue(clearAllProgress(programmes, repo, confirm = true, outbox = store(), uploadIds = ids))
        assertEquals(listOf(PendingLogout("refresh-demo", 1L)), logouts.load())
    }

    @Test fun theOutboxNeverLivesUnderFilesDir() {
        assertFalse(dir.toPath().startsWith(filesDir.canonicalFile.toPath()))
        assertEquals(File(noBackup, OutboxStore.DIR).canonicalFile, dir)
        assertThrows(IllegalArgumentException::class.java) { OutboxStore.location(File(filesDir, "nb"), filesDir) }
        assertThrows(IllegalArgumentException::class.java) { OutboxStore.location(File(filesDir, "../files"), filesDir) }
    }

    @Test fun theAppBuildsTheOutboxAndConsentFromNoBackupFilesDir() {
        val src = File("src/main/java/com/elasticninja/trainer/TrainerApplication.kt").readText()
        assertTrue(src.contains("OutboxStore(OutboxStore.location(app.noBackupFilesDir, app.filesDir))"))
        assertTrue(src.contains("UploadSettingsStore(UploadSettingsStore.location(app.noBackupFilesDir, app.filesDir))"))
        assertEquals("one outbox", 1, Regex("OutboxStore\\(OutboxStore\\.location").findAll(src).count())
        assertEquals("one consent store", 1, Regex("UploadSettingsStore\\(UploadSettingsStore\\.location").findAll(src).count())
        assertEquals("built nowhere else", 1, Regex("UploadSettingsStore\\(").findAll(src).count())
    }

    /** Fails deletes (and, if asked, writes) of files named [name]. */
    private class Stuck(private val name: String, private val writesFail: Boolean = false) : FileOps by RealFileOps {
        override fun delete(file: File) = if (file.name == name) false else file.delete()
        override fun writeSynced(file: File, text: String) {
            if (writesFail) throw java.io.IOException("full")
            RealFileOps.writeSynced(file, text)
        }
    }

    @Test fun anOutboxFileThatWontDeleteIsEmptiedSoNothingComesBack() = runTest {
        val s = OutboxStore(dir, { now }, Random(1), Stuck(OutboxStore.FILE))
        s.enqueue("r1", "u1", UploadSettings("u1"))
        assertTrue(s.clearAll())
        assertTrue(s.state().entries.isEmpty())
        assertTrue("after a restart", store().state().entries.isEmpty())
    }

    @Test fun ifTheFileCanBeNeitherDeletedNorEmptiedTheClearFailsAndSaysSo() = runTest {
        store().enqueue("r1", "u1", UploadSettings("u1"))
        val s = OutboxStore(dir, { now }, Random(1), Stuck(OutboxStore.FILE, writesFail = true))
        assertEquals(1, s.state().entries.size)
        assertFalse(s.clearAll())
        assertEquals("the cache still matches the file", 1, s.state().entries.size)
    }

    @Test fun consentIsSavedForOneAccountAndOffKeepsEntries() = runTest {
        val consentDir = UploadSettingsStore.location(noBackup, filesDir)
        val c = UploadSettingsStore(consentDir)
        assertEquals(UploadSettings.OFF, c.get())
        assertFalse("nobody signed in", c.enable(""))
        assertTrue(c.enable("u1"))
        val again = UploadSettingsStore(consentDir).get()
        assertTrue(again.uploadEnabledFor("u1"))
        assertFalse("another account sees it off", again.uploadEnabledFor("u2"))
        val s = store()
        s.enqueue("r1", "u1", again)
        assertTrue(c.disable())
        val off = UploadSettingsStore(consentDir).get()
        assertTrue(s.dueFor("u1", off).isEmpty())
        assertEquals("kept, unsent", 1, s.pendingFor("u1").size)
        assertTrue(c.enable("u1"))
        assertEquals("resumes for the same account", 1, s.dueFor("u1", c.get()).size)
        assertFalse(consentDir.toPath().startsWith(filesDir.canonicalFile.toPath()))
        assertThrows(IllegalArgumentException::class.java) { UploadSettingsStore.location(File(filesDir, "nb"), filesDir) }
    }

    @Test fun aRemovedAccountTurnsItsConsentOffButNotAnotherAccounts() = runTest {
        val consentDir = UploadSettingsStore.location(noBackup, filesDir)
        val c = UploadSettingsStore(consentDir)
        assertTrue(c.enable("u1"))
        assertTrue(c.onAccountRemoved("u2"))
        assertTrue("another account's removal leaves it", UploadSettingsStore(consentDir).get().uploadEnabledFor("u1"))
        assertTrue(c.onAccountRemoved("u1"))
        assertEquals(UploadSettings.OFF, UploadSettingsStore(consentDir).get())
        assertTrue(c.onAccountRemoved(""))
    }

    @Test fun staleConsentTempFilesAreSweptOnFirstRead() = runTest {
        val consentDir = UploadSettingsStore.location(noBackup, filesDir)
        val tmp = File(consentDir, UploadSettingsStore.TMP_DIR).apply { mkdirs() }
        val stale = File(tmp, "${UploadSettingsStore.FILE}1.tmp").apply { writeText("x"); setLastModified(0L) }
        val fresh = File(tmp, "${UploadSettingsStore.FILE}2.tmp").apply { writeText("x"); setLastModified(now) }
        UploadSettingsStore(consentDir, nowMs = { now + 1 }).get()
        assertFalse(stale.exists())
        assertTrue("a temp file younger than ten minutes may belong to a write in progress", fresh.exists())
    }

    @Test fun aCorruptConsentFileMeansOff() = runTest {
        val consentDir = UploadSettingsStore.location(noBackup, filesDir).apply { mkdirs() }
        File(consentDir, UploadSettingsStore.FILE).writeText("{ nope")
        assertEquals(UploadSettings.OFF, UploadSettingsStore(consentDir).get())
    }

    private fun userJson(extra: String) = """{"programmeId":"snowboard-5wk","startEpochDay":19990,"eventEpochDay":20030,
        |"results":[${com.elasticninja.trainer.data.AppJson.encodeToString(com.elasticninja.trainer.model.SessionResult.serializer(), TestFixtures.result())}],
        |"name":"Sam","keepScreenOn":false,"timerNoticeAsked":true$extra}""".trimMargin()

    @Test fun aUserFileFromBeforeTheOutboxLoadsWithEverythingKept() = runTest {
        for (extra in listOf("", ""","upload":{"uploadEnabled":true}""")) {
            File(filesDir, StorageLayout.USER_FILE).writeText(userJson(extra))
            val r = FileTrainerRepository(filesDir, { TestFixtures.seedText }, { 20000L })
            r.load()
            val u = r.data.value!!.user
            assertEquals(19990L, u.startEpochDay)
            assertEquals(20030L, u.eventEpochDay)
            assertEquals("Sam", u.name)
            assertFalse(u.keepScreenOn)
            assertTrue(u.timerNoticeAsked)
            assertEquals(1, u.results.size)
            assertFalse("an old user.json never turns uploads on",
                UploadSettingsStore(UploadSettingsStore.location(noBackup, filesDir)).get().uploadEnabledFor("u1"))
            assertTrue(r.setName("Sam"))
            assertFalse(File(filesDir, StorageLayout.USER_FILE).readText().contains("upload"))
        }
    }

    @Test fun storageFullEntriesSurviveARestartAndAreClearedLikeOthers() = runTest {
        val a = store()
        a.enqueue("r1", "u1", UploadSettings("u1"))
        a.enqueue("r2", "u2", UploadSettings("u2"))
        a.onOutcome("u1", listOf("r1"), UploadOutcome.StorageFull)
        a.onOutcome("u2", listOf("r2"), UploadOutcome.StorageFull)
        val b = store()
        assertTrue(b.pendingFor("u1").single().storageFull)
        assertTrue(b.dueFor("u1", UploadSettings("u1")).isEmpty())
        assertTrue(b.accountGone("u1"))
        assertTrue(store().pendingFor("u1").isEmpty())
        assertTrue(store().pendingFor("u2").single().storageFull)
        assertTrue(store().clearAll())
        assertTrue(store().state().entries.isEmpty())
    }

    @Test fun releaseStorageFullMakesThemDueAgain() = runTest {
        val a = store()
        a.enqueue("r1", "u1", UploadSettings("u1"))
        a.onOutcome("u1", listOf("r1"), UploadOutcome.StorageFull)
        assertTrue(a.releaseStorageFull())
        assertEquals(listOf("r1"), store().dueFor("u1", UploadSettings("u1")).map { it.resultId })
        a.onOutcome("u1", listOf("r1"), UploadOutcome.StorageFull)
        assertTrue(a.signIn("u1"))
        assertFalse(store().pendingFor("u1").single().storageFull)
    }

    @Test fun anOldFormatFileWithoutStorageFullLoadsAndIsStillDue() = runTest {
        dir.mkdirs()
        File(dir, OutboxStore.FILE).writeText(
            """{"entries":[{"resultId":"r1","userId":"u1","queuedAtEpochMs":1000,"attempts":0,"nextAttemptAtEpochMs":1000,""" +
                """"lastError":null,"held":false},{"resultId":"r2","userId":"u1","queuedAtEpochMs":1001,"attempts":1,""" +
                """"nextAttemptAtEpochMs":1001,"lastError":"rejected","held":true}],"signedOutAtEpochMs":{}}""",
        )
        val s = store()
        assertTrue(s.state().entries.none { it.storageFull })
        assertEquals(listOf("r1"), s.dueFor("u1", UploadSettings("u1")).map { it.resultId })
        assertTrue(s.pendingFor("u1").single { it.resultId == "r2" }.held)
    }
}
