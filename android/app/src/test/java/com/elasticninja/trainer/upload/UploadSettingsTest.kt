package com.elasticninja.trainer.upload

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** D46: the days-done agreement is separate from uploads and after-run, and is dropped whenever uploads go off. */
class UploadSettingsTest {
    private val dir = Files.createTempDirectory("uset").toFile()
    private var now = 1_000L
    private fun store() = UploadSettingsStore(dir, nowMs = { now })
    private val s = store()

    @After fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun write(json: String) {
        dir.mkdirs()
        File(dir, UploadSettingsStore.FILE).writeText(json)
    }

    @Test fun oldFilesDecodeWithDaysDoneUnset() = runBlocking {
        for (json in listOf(
            """{"enabledForUserId":"u1"}""",
            """{"enabledForUserId":"u1","afterRunForUserId":"u1","afterRunSinceEpochMs":5}""",
        )) {
            write(json)
            val g = store().get()
            assertNull(g.daysDoneForUserId)
            assertNull(g.daysDoneAgreedAtEpochMs)
            assertTrue(g.uploadEnabledFor("u1"))
            assertTrue(g.daysDoneAskFor("u1"))
            assertFalse(g.daysDoneEnabledFor("u1"))
        }
    }

    @Test fun acceptRefusedWhenOffOtherAccountOrBlank() = runBlocking {
        assertFalse(s.acceptDaysDone("u1"))
        assertEquals(UploadSettings.OFF, s.get())
        s.enable("u2")
        assertFalse(s.acceptDaysDone("u1"))
        assertFalse(s.acceptDaysDone(""))
        assertFalse(s.acceptDaysDone(" "))
        assertNull(s.get().daysDoneForUserId)
        assertNull(store().get().daysDoneForUserId)
    }

    @Test fun acceptIsDurableStampedAndKeepsFirstTime() = runBlocking {
        s.enable("u1")
        now = 2_000L
        assertTrue(s.acceptDaysDone("u1"))
        now = 3_000L
        assertTrue(s.acceptDaysDone("u1"))
        for (g in listOf(s.get(), store().get())) {
            assertEquals("u1", g.daysDoneForUserId)
            assertEquals(2_000L, g.daysDoneAgreedAtEpochMs)
            assertTrue(g.daysDoneEnabledFor("u1"))
            assertFalse(g.daysDoneEnabledFor("u2"))
            assertFalse(g.daysDoneEnabledFor(null))
            assertFalse(g.daysDoneAskFor("u1"))
        }
    }

    @Test fun disableAndAccountRemovedClearIt() = runBlocking {
        s.enable("u1"); s.acceptDaysDone("u1")
        assertTrue(s.disable())
        assertNull(store().get().daysDoneForUserId)
        s.enable("u1")
        assertFalse(s.get().daysDoneEnabledFor("u1"))
        assertTrue(s.get().daysDoneAskFor("u1"))

        s.acceptDaysDone("u1")
        assertTrue(s.onAccountRemoved("u1"))
        assertNull(store().get().daysDoneForUserId)
        assertNull(store().get().daysDoneAgreedAtEpochMs)
    }

    @Test fun otherAccountRemovedAndWindowRestartKeepIt() = runBlocking {
        s.enable("u1"); s.acceptDaysDone("u1")
        assertTrue(s.onAccountRemoved("u2"))
        assertTrue(s.get().daysDoneEnabledFor("u1"))
        now = 9_000L
        assertTrue(s.restartAfterRunWindow())
        val g = store().get()
        assertTrue(g.daysDoneEnabledFor("u1"))
        assertEquals(1_000L, g.daysDoneAgreedAtEpochMs)
    }

    @Test fun enableDoesNotGrantIt() = runBlocking {
        s.enable("u1", afterRun = true)
        assertFalse(s.get().daysDoneEnabledFor("u1"))
        s.enable("u1", afterRun = false)
        assertFalse(s.get().daysDoneEnabledFor("u1"))
    }

    @Test fun independentOfAfterRun() = runBlocking {
        s.enable("u1", afterRun = false)
        assertTrue(s.acceptDaysDone("u1"))
        assertFalse(s.get().afterRunEnabledFor("u1"))
        assertTrue(s.get().afterRunAskFor("u1"))

        s.disable(); s.enable("u1", afterRun = false)
        assertTrue(s.acceptAfterRun("u1"))
        assertTrue(s.get().afterRunEnabledFor("u1"))
        assertFalse(s.get().daysDoneEnabledFor("u1"))
        assertTrue(s.get().daysDoneAskFor("u1"))
    }

    @Test fun enableAgainDropsTheAgreement() = runBlocking {
        s.enable("u1"); s.acceptDaysDone("u1")
        s.disable(); s.enable("u1") // only an off-to-on change rebuilds the settings (ET-79)
        assertNull(s.get().daysDoneForUserId)
        assertNull(store().get().daysDoneForUserId)
        assertTrue(s.get().daysDoneAskFor("u1"))

        s.acceptDaysDone("u1")
        s.enable("u2")
        assertNull(store().get().daysDoneForUserId)
        assertFalse(store().get().daysDoneEnabledFor("u2"))
        assertFalse(store().get().daysDoneEnabledFor("u1"))
    }

    @Test fun truncatedFileFailsClosed() = runBlocking {
        write("""{"enabledForUserId":"u1","daysDoneForUserId":"u1" """.trim())
        assertFalse(store().get().daysDoneEnabledFor("u1"))
    }

    @Test fun oversizedFileFailsClosed() = runBlocking {
        val pad = " ".repeat(UploadSettingsStore.MAX_FILE_BYTES.toInt() + 1)
        write("""{"enabledForUserId":"u1",$pad"daysDoneForUserId":"u1"}""")
        assertTrue(File(dir, UploadSettingsStore.FILE).length() > UploadSettingsStore.MAX_FILE_BYTES)
        assertFalse(store().get().daysDoneEnabledFor("u1"))
    }

    @Test fun sendDaysDoneIsOffUntilTheOwnerApproves() {
        assertFalse(UploadFeatures.SEND_DAYS_DONE)
    }

    @Test fun saveOverTheCapIsRefusedAndKeepsTheOldChoice() = runBlocking {
        assertTrue(s.enable("u1"))
        val before = File(dir, UploadSettingsStore.FILE).readText()
        assertFalse(s.enable("u".repeat(UploadSettingsStore.MAX_FILE_BYTES.toInt() + 1)))
        assertEquals(before, File(dir, UploadSettingsStore.FILE).readText())
        assertTrue(s.get().uploadEnabledFor("u1"))
        // A file this store wrote is never over the read cap.
        assertTrue(File(dir, UploadSettingsStore.FILE).length() <= UploadSettingsStore.MAX_FILE_BYTES)
    }
}
