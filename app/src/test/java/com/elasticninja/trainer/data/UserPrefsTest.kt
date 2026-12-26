package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.UserState
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ET-44 / D21: the name and keep-screen-on preferences in user.json. */
class UserPrefsTest {
    private val dir: File = createTempDirectory("prefs").toFile()
    private fun repo() = FileTrainerRepository(dir, { TestFixtures.seedText }, { 20000L })

    @Test fun defaultsAreNoNameAndScreenOn() {
        val u = UserState("p", 1, 2)
        assertEquals("", u.name)
        assertTrue(u.keepScreenOn)
    }

    @Test fun oldUserJsonWithoutTheFieldsDecodesWithDefaults() {
        val old = """{"programmeId":"snowboard-5wk","startEpochDay":1,"eventEpochDay":2,"overrides":{},"results":[],"importId":""}"""
        val u = AppJson.decodeFromString(UserState.serializer(), old)
        assertEquals("", u.name)
        assertTrue(u.keepScreenOn)
        assertEquals(1L, u.startEpochDay)
    }

    @Test fun oldUserJsonOnDiskLoadsWithScreenOn() = runTest {
        repo().load()
        File(dir, "user.json").writeText("""{"programmeId":"snowboard-5wk","startEpochDay":5,"eventEpochDay":40}""")
        val r = repo()
        r.load()
        assertTrue(r.data.value!!.user.keepScreenOn)
        assertEquals(5L, r.data.value!!.user.startEpochDay)
    }

    @Test fun nameAndScreenOnPersistAcrossInstances() = runTest {
        val a = repo()
        a.load()
        assertTrue(a.setName("Demo Rider"))
        assertTrue(a.setKeepScreenOn(false))
        val b = repo()
        b.load()
        assertEquals("Demo Rider", b.data.value!!.user.name)
        assertFalse(b.data.value!!.user.keepScreenOn)
    }

    @Test fun importAndClearAllKeepThePreferences() = runTest {
        val r = repo()
        r.load()
        r.setName("Demo Rider")
        r.setKeepScreenOn(false)
        assertTrue(r.importBundle(AppJson.encodeToString(ProgrammeBundle.serializer(), TestFixtures.bundle("p"))) is ImportResult.Ok)
        assertEquals("Demo Rider", r.data.value!!.user.name)
        assertFalse(r.data.value!!.user.keepScreenOn)
        assertTrue(r.clearProgress(confirm = true))
        val again = repo()
        again.load()
        assertEquals("Demo Rider", again.data.value!!.user.name)
        assertFalse(again.data.value!!.user.keepScreenOn)
    }

    @Test fun importClearAllAndAnotherProgrammeKeepTheTimerNoticeFlag() = runTest {
        val r = repo()
        r.load()
        assertTrue(r.markTimerNoticeAsked())
        assertTrue(r.importBundle(AppJson.encodeToString(ProgrammeBundle.serializer(), TestFixtures.bundle("p"))) is ImportResult.Ok)
        assertTrue(r.data.value!!.user.timerNoticeAsked)
        assertTrue(r.clearProgress(confirm = true))
        val again = repo()
        again.load()
        assertTrue(again.data.value!!.user.timerNoticeAsked)
        // A user.json for another programme is rebuilt on load; the flag survives that too.
        File(dir, "user.json").writeText("""{"programmeId":"other","startEpochDay":5,"eventEpochDay":40,"timerNoticeAsked":true}""")
        val rebuilt = repo()
        rebuilt.load()
        assertTrue(rebuilt.data.value!!.user.timerNoticeAsked)
    }

    @Test fun nameIsCappedWithoutSplittingAPairAndDropsControls() {
        assertEquals("ab", UserPrefs.cleanName("a\nb\u0000"))
        val long = "x".repeat(UserPrefs.MAX_NAME + 10)
        assertEquals(UserPrefs.MAX_NAME, UserPrefs.cleanName(long).length)
        val emoji = "x".repeat(UserPrefs.MAX_NAME - 1) + "\uD83D\uDE00"
        assertEquals("x".repeat(UserPrefs.MAX_NAME - 1), UserPrefs.cleanName(emoji))
    }

    @Test fun nameDropsFormatAndSeparatorCharacters() {
        val sneaky = listOf(0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069, 0x200E, 0x200F, 0x061C, 0x2028, 0x2029, 0x200B)
        for (cp in sneaky) assertEquals("U+%04X".format(cp), "Sam", UserPrefs.cleanName("S" + String(Character.toChars(cp)) + "am"))
        assertEquals("Zoë Ana", UserPrefs.cleanName("Zoë Ana"))
        assertEquals("Sam", UserPrefs.cleanName("Sam" + String(Character.toChars(0xE0041)))) // a supplementary format char
    }

    @Test fun storedNameIsCleanedAgainOnLoad() = runTest {
        repo().load()
        File(dir, "user.json").writeText("""{"programmeId":"snowboard-5wk","startEpochDay":5,"eventEpochDay":40,"name":"S\u202Eam\u2028"}""")
        val r = repo()
        r.load()
        assertEquals("Sam", r.data.value!!.user.name)
        assertTrue(File(dir, "user.json").readText().contains("\"name\":\"Sam\""))
    }

    // D5/D21: the name lives in user.json next to the results, but never reaches the upload.
    @Test fun nameNeverReachesTheUpload() = runTest {
        val marker = "name-marker-zq"
        val r = repo()
        r.load()
        r.recordResult(TestFixtures.result("r1"))
        r.setName(marker)
        val upload = ResultExport.toUploadJson(r.data.value!!.user.results)
        assertTrue(File(dir, "user.json").readText().contains(marker))
        for (k in listOf(marker, "name", "keepScreenOn")) assertFalse(k, upload.contains(k))
    }
}
