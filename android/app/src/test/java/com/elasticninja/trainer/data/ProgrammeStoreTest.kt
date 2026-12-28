package com.elasticninja.trainer.data

import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.CustomAchievement
import com.elasticninja.trainer.domain.progress.PainEntry
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** Catalog, selection and per-programme progress files (ET-34). */
class ProgrammeStoreTest {
    private val base: File = createTempDirectory("store").toFile()
    private val dir = File(base, StorageLayout.PROGRAMMES_DIR)
    private val quarantine = File(base, StorageLayout.QUARANTINE_DIR)
    private val tmp = File(base, StorageLayout.TMP_DIR)
    private fun store(ops: FileOps = RealFileOps) = ProgrammeStore(dir, ops, base)

    private fun programme(id: String = "d28", day1: List<String> = listOf("a", "b")) = Programme(
        id, "T",
        listOf(Week("W1", days = listOf(
            Day(0, "D0", 10, false, listOf(Item("a", "10"), Item("b", "10"))),
            Day(1, "D1", 10, false, day1.map { Item(it, "10") }),
            Day(2, "Rest", 0, true, emptyList()),
        ))),
        mapOf("a" to Exercise("a", "k", "A", "x"), "b" to Exercise("b", "k", "B", "x"), "c" to Exercise("c", "k", "C", "x")),
    )

    private val fiveWeek: ProgrammeBundle = AppJson.decodeFromString(TestFixtures.seedText)
    private val designer = LoadedProgramme(programme(), null)

    private val full = ProgressState(
        programmeId = "d28",
        ticks = mapOf(0 to setOf(0, 1), 1 to setOf(1)),
        done = setOf(0),
        startDate = "2026-12-01",
        weights = mapOf(0 to mapOf("gym:a" to "20 kg")),
        tests = mapOf("wall" to listOf("30", "", "45")),
        own = setOf(0, 2),
        custom = listOf(CustomAchievement("first lap", on = true)),
    )

    // --- catalog ---

    @Test fun designerProgrammeIsTheDefaultAndFiveWeekCarriesTheCaution() {
        val c = ProgrammeCatalog.build(designer, fiveWeek)
        assertEquals(listOf("d28", ProgrammeCatalog.FIVE_WEEK_ID), c.entries.map { it.id })
        assertEquals("d28", c.selected(null).id)
        assertFalse(c.default.caution)
        val five = c.entry(ProgrammeCatalog.FIVE_WEEK_ID)!!
        assertTrue(five.caution)
        assertEquals(R.string.programme_caution_jumping, five.cautionRes)
        assertEquals(R.string.programme_title_five_week, five.titleRes)
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, c.selected(ProgrammeCatalog.FIVE_WEEK_ID).id)
        assertEquals("d28", c.selected("gone").id)
    }

    @Test fun withoutTheHandoverOnlyTheFiveWeekPlanExistsAndIsSelected() {
        val c = ProgrammeCatalog.build(null, fiveWeek)
        assertEquals(listOf(ProgrammeCatalog.FIVE_WEEK_ID), c.entries.map { it.id })
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, c.selected("d28").id)
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, c.selected(null).id)
    }

    @Test fun anImportedV1PlanKeepsItsNameAndHasNoCaution() {
        val c = ProgrammeCatalog.build(null, TestFixtures.bundle("mine"))
        assertFalse(c.default.caution)
        assertEquals("P", c.default.customTitle)
    }

    @Test fun aDesignerIdClashKeepsTheV1Plan() {
        val c = ProgrammeCatalog.build(LoadedProgramme(programme(ProgrammeCatalog.FIVE_WEEK_ID), null), fiveWeek)
        assertTrue(c.entries.single().source is CatalogSource.Bundled)
    }

    @Test fun selectionPersists() = runTest {
        assertNull(store().selectedId())
        assertTrue(store().select(ProgrammeCatalog.FIVE_WEEK_ID))
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, store().selectedId())
    }

    // --- progress files ---

    @Test fun progressRoundTripsWithModeAndEveryStateField() = runTest {
        assertTrue(store().save(programme(), ProgrammeProgress(full, Mode.GYM)))
        val back = store().load(programme())
        assertEquals(Mode.GYM, back.mode)
        assertEquals(full, back.state)
    }

    @Test fun progressIsKeptPerProgramme() = runTest {
        val s = store()
        s.save(programme("d28"), ProgrammeProgress(full))
        s.save(programme("other"), ProgrammeProgress(ProgressState(done = setOf(1))))
        assertEquals(setOf(0), s.load(programme("d28")).state.done)
        assertEquals(setOf(1), s.load(programme("other")).state.done)
        assertEquals("other", s.load(programme("other")).state.programmeId)
        assertTrue(File(dir, "progress-d28.json").isFile && File(dir, "progress-other.json").isFile)
    }

    @Test fun anUnsafeIdNeverNamesAPath() {
        val f = store().fileFor("../../evil")
        assertEquals(dir, f.parentFile)
        assertTrue(f.name.matches(Regex("progress-~[0-9a-f]{24}\\.json")))
        // No plain id can produce the hashed form.
        assertNotEquals(f.name, store().fileFor("h" + f.name.removePrefix("progress-~").removeSuffix(".json")).name)
    }

    @Test fun missingFileIsFreshProgress() = runTest {
        val p = store().load(programme())
        assertEquals(ProgressState(programmeId = "d28"), p.state)
        assertEquals(Mode.HOME, p.mode)
    }

    @Test fun unparsableFileIsQuarantinedAndFresh() = runTest {
        dir.mkdirs()
        File(dir, "progress-d28.json").writeText("{nope")
        assertEquals(ProgressState(programmeId = "d28"), store().load(programme()).state)
        assertTrue(quarantine.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
    }

    @Test fun lenientDecodeDropsOnlyTheBadFieldsAndEntries() = runTest {
        store().save(programme(), ProgrammeProgress(full, Mode.GYM))
        val f = File(dir, "progress-d28.json")
        val bad = f.readText()
            .replace("\"startDate\":\"2026-12-01\"", "\"startDate\":{\"x\":1}")
            .replace("\"done\":[0]", "\"done\":\"all\"")
            .replace("\"weights\":{\"0\":{\"gym:a\":\"20 kg\"}}", "\"weights\":{\"0\":{\"gym:a\":\"20 kg\"},\"zz\":{}}")
            .replace("\"mode\":\"GYM\"", "\"mode\":\"MOON\"")
            .replace("\"own\":[0,2]", "\"own\":[0,2],\"futureField\":{\"q\":1}")
        assertNotEquals(f.readText(), bad)
        f.writeText(bad)
        val back = store().load(programme())
        assertEquals(Mode.HOME, back.mode)
        assertEquals("", back.state.startDate)
        assertEquals(emptySet<Int>(), back.state.done)
        assertEquals(full.weights, back.state.weights)
        assertEquals(full.ticks, back.state.ticks)
        assertEquals(full.tests, back.state.tests)
        assertEquals(full.custom, back.state.custom)
    }

    @Test fun decodeStateOfANonObjectIsDefault() {
        assertEquals(ProgressState(), ProgressCodec.decodeState(AppJson.parseToJsonElement("[1,2]")))
        assertEquals(ProgressState(), ProgressCodec.decodeState(null))
    }

    @Test fun contentChangeClearsTicksOnlyForChangedDaysAndKeepsDoneAndWeights() = runTest {
        store().save(programme(), ProgrammeProgress(full))
        // Day 1 now has other moves; day 0 is unchanged.
        val changed = programme(day1 = listOf("c", "a"))
        val back = store().load(changed).state
        assertEquals(mapOf(0 to setOf(0, 1)), back.ticks)
        assertEquals(full.done, back.done)
        assertEquals(full.weights, back.weights)
        // Same keys, new dose: the hash changes but the day's ticks stay.
        val dose = programme().let { p ->
            p.copy(weeks = p.weeks.map { w -> w.copy(days = w.days.map { d -> d.copy(items = d.items.map { it.copy(dose = "12") }) }) })
        }
        assertNotEquals(ProgressCodec.contentHash(programme()), ProgressCodec.contentHash(dose))
        assertEquals(full.ticks, store().load(dose).state.ticks)
    }

    @Test fun storedFileCarriesTheContentHash() = runTest {
        store().save(programme(), ProgrammeProgress(full))
        val root = AppJson.parseToJsonElement(File(dir, "progress-d28.json").readText()).jsonObject
        assertEquals(ProgressCodec.contentHash(programme()), root["contentHash"].toString().trim('"'))
    }

    @Test fun clearNeedsConfirmation() = runTest {
        val s = store()
        s.save(programme("d28"), ProgrammeProgress(full))
        s.save(programme("other"), ProgrammeProgress(full))
        s.select("d28")
        assertFalse(s.clear("d28", confirm = false))
        assertFalse(s.clearAll(confirm = false))
        assertEquals(full.done, s.load(programme()).state.done)
        assertTrue(s.clear("d28", confirm = true))
        assertEquals(ProgressState(programmeId = "d28"), s.load(programme()).state)
        assertEquals(full.done, s.load(programme("other")).state.done)
        assertTrue(s.clearAll(confirm = true))
        assertEquals(emptySet<Int>(), s.load(programme("other")).state.done)
        assertEquals("d28", s.selectedId())
    }

    @Test fun saveIsAtomicAndSyncsTheDirectory() = runTest {
        val log = mutableListOf<String>()
        val ops = object : FileOps {
            override fun writeSynced(file: File, text: String) { RealFileOps.writeSynced(file, text); log += "write" }
            override fun moveAtomic(from: File, to: File) { RealFileOps.moveAtomic(from, to); log += "move" }
            override fun syncDir(dir: File) { log += "sync" }
        }
        store(ops).save(programme(), ProgrammeProgress(full))
        assertEquals(listOf("write", "move", "sync"), log)
        assertEquals(setOf("progress-d28.json"), dir.list()!!.toSet())
    }

    @Test fun failedSaveIsReportedAndRepeatsAsANewEvent() = runTest {
        val ops = object : FileOps by RealFileOps {
            override fun moveAtomic(from: File, to: File) = throw java.io.IOException("disk full")
        }
        val s = store(ops)
        assertFalse(s.save(programme(), ProgrammeProgress(full)))
        val first = s.writeError.value!!
        assertFalse(s.save(programme(), ProgrammeProgress(full)))
        assertNotEquals(first.id, s.writeError.value!!.id)
        assertFalse(File(dir, "progress-d28.json").exists())
    }

    // --- review fixes ---

    private fun progressFilesIn(d: File) = d.list().orEmpty().filter { it.startsWith("progress-") }

    @Test fun clearRemovesTheFilesLeftoversAndClearAllLeavesNoProgressFiles() = runTest {
        val s = store()
        s.save(programme("d28"), ProgrammeProgress(full))
        s.save(programme("other"), ProgrammeProgress(full))
        quarantine.mkdirs()
        File(quarantine, "progress-d28.json.corrupt-1").writeText("x")
        File(tmp, "progress-d28.json123.tmp").writeText("x")
        assertTrue(s.clear("d28", confirm = true))
        assertEquals(listOf("progress-other.json"), progressFilesIn(dir))
        assertEquals(emptyList<String>(), progressFilesIn(quarantine) + progressFilesIn(tmp))
        File(quarantine, "progress-other.json.corrupt-2").writeText("x")
        s.select("other")
        assertTrue(s.clearAll(confirm = true))
        assertEquals(emptyList<String>(), progressFilesIn(dir) + progressFilesIn(quarantine) + progressFilesIn(tmp))
        assertEquals("other", s.selectedId())
    }

    @Test fun noTempOrQuarantinedFileIsEverLeftInProgrammesOrTheRoot() = runTest {
        val repo = FileTrainerRepository(base, { TestFixtures.seedText }, { 20000L })
        repo.load()
        File(base, "user.json").writeText("{bad")
        val again = FileTrainerRepository(base, { TestFixtures.seedText }, { 20000L })
        again.load()
        again.recordResult(TestFixtures.result())
        again.importBundle(AppJson.encodeToString(ProgrammeBundle.serializer(), TestFixtures.bundle("p")))
        val s = store()
        s.select("d28")
        s.save(programme(), ProgrammeProgress(full))
        File(dir, "progress-d28.json").writeText("{bad")
        s.load(programme())
        s.save(programme(), ProgrammeProgress(full))
        val leftovers = listOf(base, dir).flatMap { d -> d.list().orEmpty().filter { it.endsWith(".tmp") || ".corrupt-" in it } }
        assertEquals(emptyList<String>(), leftovers)
        assertTrue(quarantine.list()!!.any { it.startsWith("user.json.corrupt-") })
        assertTrue(quarantine.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
    }

    @Test fun staleTempFilesAreSweptOnFirstUse() = runTest {
        tmp.mkdirs()
        val stale = File(tmp, "progress-d28.json1.tmp").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 11 * 60_000) }
        store().selectedId()
        assertFalse(stale.exists())
    }

    @Test fun anUnreadableFileGivesTheLastStateAndIsNeverOverwritten() = runTest {
        var failReads = false
        val ops = object : FileOps by RealFileOps {
            override fun readText(file: File): String =
                if (failReads) throw java.io.IOException("busy") else RealFileOps.readText(file)
        }
        val s = store(ops)
        s.save(programme(), ProgrammeProgress(full, Mode.GYM))
        failReads = true
        val back = s.load(programme())
        assertEquals(full, back.state)
        assertNotNull(s.writeError.value)
        assertFalse(s.save(programme(), ProgrammeProgress(ProgressState())))
        failReads = false
        assertEquals(full, store().load(programme()).state)
        s.load(programme())
        assertTrue(s.save(programme(), ProgrammeProgress(full.copy(done = setOf(0, 1)))))
    }

    @Test fun anUnreadableFileOnAFreshStoreIsNotOverwrittenEither() = runTest {
        store().save(programme(), ProgrammeProgress(full))
        val ops = object : FileOps by RealFileOps {
            override fun readText(file: File): String = throw java.io.IOException("busy")
        }
        val s = store(ops)
        assertEquals(ProgressState(programmeId = "d28"), s.load(programme()).state)
        assertFalse(s.save(programme(), ProgrammeProgress(ProgressState())))
        assertEquals(full, store().load(programme()).state)
    }

    @Test fun loadOutcomeReportsUnreadableThenSetAside() = runTest {
        store().save(programme(), ProgrammeProgress(full))
        val ops = object : FileOps by RealFileOps {
            override fun readText(file: File): String = throw java.io.IOException("busy")
        }
        val s = store(ops)
        assertEquals(ProgrammeStore.LoadStatus.OK, store().loadOutcome(programme()).status)
        val outcomes = (1..3).map { s.loadOutcome(programme()) }
        assertEquals(listOf(ProgrammeStore.LoadStatus.UNREADABLE, ProgrammeStore.LoadStatus.UNREADABLE, ProgrammeStore.LoadStatus.SET_ASIDE),
            outcomes.map { it.status })
        assertEquals(ProgressState(programmeId = "d28"), outcomes.last().progress.state)
        assertTrue(quarantine.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
    }

    @Test fun aFailedQuarantineKeepsTheFileAndBlocksSaves() = runTest {
        dir.mkdirs()
        val f = File(dir, "progress-d28.json")
        quarantine.parentFile!!.mkdirs()
        quarantine.writeText("not a directory") // the move into quarantine/ fails
        for (bad in listOf("{nope", "{\"state\":{\"startDate\":\"" + "x".repeat(300 * 1024) + "\"}}")) {
            f.writeText(bad)
            val s = store()
            assertEquals(ProgrammeStore.LoadStatus.UNREADABLE, s.loadOutcome(programme()).status)
            assertFalse(s.save(programme(), ProgrammeProgress(full)))
            assertEquals(bad, f.readText())
        }
    }

    @Test fun progressRoundTripsThroughTheCodec() {
        val p = programme()
        val rich = full.copy(pain = mapOf(0 to PainEntry(2, null, "note"), 1 to PainEntry(null, 5, "")))
        for (mode in Mode.values()) {
            val progress = ProgrammeProgress(rich, mode)
            val decoded = ProgressCodec.decode(AppJson.parseToJsonElement(ProgressCodec.encode(p, progress)).jsonObject, p)
            assertEquals(progress, decoded)
        }
    }

    @Test fun anOversizeFileIsQuarantinedUnread() = runTest {
        dir.mkdirs()
        File(dir, "progress-d28.json").writeText("{\"state\":{\"startDate\":\"" + "x".repeat(300 * 1024) + "\"}}")
        assertEquals(ProgressState(programmeId = "d28"), store().load(programme()).state)
        assertTrue(quarantine.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
    }

    @Test fun storedSignaturesAreComparedEvenWithoutAHash() = runTest {
        store().save(programme(), ProgrammeProgress(full))
        val f = File(dir, "progress-d28.json")
        val noHash = f.readText().replace(Regex("\"contentHash\":\"[0-9a-f]+\","), "")
        assertNotEquals(f.readText(), noHash)
        f.writeText(noHash)
        assertEquals(mapOf(0 to setOf(0, 1)), store().load(programme(day1 = listOf("c", "a"))).state.ticks)
    }

    @Test fun ownTicksClearWhenTheOwnAchievementsListChanges() = runTest {
        val withOwn = programme().copy(ownAchievements = listOf("one", "two", "three"))
        store().save(withOwn, ProgrammeProgress(full))
        assertEquals(setOf(0, 2), store().load(withOwn).state.own)
        assertEquals(emptySet<Int>(), store().load(withOwn.copy(ownAchievements = listOf("two", "one", "three"))).state.own)
    }

    @Test fun salvageStopsAfterTwentyFailuresAndKeepsTheGoodEntries() {
        val ticks = (100 until 600).joinToString(",") { "\"$it\":[\"bad\"]" }
        val json = "{\"done\":[1,2],\"ticks\":{\"0\":[1],$ticks},\"startDate\":\"2026-01-01\"}"
        val state = ProgressCodec.decodeState(AppJson.parseToJsonElement(json))
        assertEquals(setOf(1, 2), state.done)
        assertEquals(mapOf(0 to setOf(1)), state.ticks)
    }

    @Test fun anExistingV1UserStaysOnTheFiveWeekPlan() = runTest {
        val c = ProgrammeCatalog.build(designer, fiveWeek)
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, store().selectedEntry(c, hasV1Results = true).id)
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, store().selectedId())
        assertEquals(ProgrammeCatalog.FIVE_WEEK_ID, store().selectedEntry(c, hasV1Results = false).id)
    }

    @Test fun aNewUserGetsTheDefaultUnsavedAndAChoiceIsRespected() = runTest {
        val c = ProgrammeCatalog.build(designer, fiveWeek)
        assertEquals("d28", store().selectedEntry(c, hasV1Results = false).id)
        assertNull(store().selectedId())
        store().select("d28")
        assertEquals("d28", store().selectedEntry(c, hasV1Results = true).id)
    }

    @Test fun clearAllProgressRemovesV2FilesAndV1ResultsOnlyWhenConfirmed() = runTest {
        val repo = FileTrainerRepository(base, { TestFixtures.seedText }, { 20000L })
        repo.load()
        repo.recordResult(TestFixtures.result())
        repo.saveOverride(ProgrammeCatalog.FIVE_WEEK_ID, "squat", com.elasticninja.trainer.model.TimingOverride(2.0, 20))
        val s = store()
        s.save(programme(), ProgrammeProgress(full))
        assertFalse(clearAllProgress(s, repo, confirm = false))
        assertEquals(1, repo.data.value!!.user.results.size)
        assertTrue(File(dir, "progress-d28.json").exists())
        assertTrue(clearAllProgress(s, repo, confirm = true))
        assertTrue(repo.data.value!!.user.results.isEmpty())
        assertEquals("overrides are preferences, kept", 1, repo.data.value!!.user.overrides.size)
        assertEquals(emptyList<String>(), progressFilesIn(dir))
    }

    // --- ET-52: repeated read failures ---

    private class FlakyReads : FileOps by RealFileOps {
        var fail = false
        override fun readText(file: File): String = if (fail) throw java.io.IOException("busy") else RealFileOps.readText(file)
    }

    @Test fun threeReadFailuresInARowQuarantineTheFileAndStartFresh() = runTest {
        val ops = FlakyReads()
        val s = store(ops)
        s.save(programme(), ProgrammeProgress(full))
        ops.fail = true
        repeat(2) {
            assertEquals(full, s.load(programme()).state)
            assertTrue(File(dir, "progress-d28.json").exists())
            assertFalse(s.save(programme(), ProgrammeProgress(ProgressState())))
        }
        val before = s.writeError.value!!.id
        assertEquals(ProgressState(programmeId = "d28"), s.load(programme()).state)
        val err = s.writeError.value!!
        assertNotEquals(before, err.id)
        assertTrue(err.message, err.message.contains("set aside"))
        assertFalse(File(dir, "progress-d28.json").exists())
        assertTrue(quarantine.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
        assertTrue("saving is safe again", s.save(programme(), ProgrammeProgress(full.copy(done = setOf(1)))))
    }

    @Test fun aGoodReadResetsTheFailureCount() = runTest {
        val ops = FlakyReads()
        val s = store(ops)
        s.save(programme(), ProgrammeProgress(full))
        repeat(2) {
            ops.fail = true
            s.load(programme()); s.load(programme())
            ops.fail = false
            assertEquals(full, s.load(programme()).state)
        }
        assertTrue(File(dir, "progress-d28.json").exists())
        assertNull(quarantine.list())
    }

    @Test fun aMissingFileResetsTheFailureCountAndASecurityErrorCountsAsAReadFailure() = runTest {
        var error: Exception? = null
        val ops = object : FileOps by RealFileOps {
            override fun readText(file: File): String = error?.let { throw it } ?: RealFileOps.readText(file)
        }
        val s = store(ops)
        s.save(programme(), ProgrammeProgress(full))
        error = java.io.IOException("busy")
        s.load(programme()); s.load(programme())
        val f = File(dir, "progress-d28.json")
        val saved = f.readText()
        f.delete()
        s.load(programme()) // missing: the count starts again
        f.writeText(saved)
        s.load(programme())
        assertTrue("one failure after the reset is not three in a row", f.exists())
        error = SecurityException("denied")
        s.load(programme()); s.load(programme())
        assertFalse(f.exists())
        assertTrue(s.writeError.value!!.message.contains("set aside"))
    }

    // --- days done notices (D46) ---

    private val notices = mutableListOf<Pair<String, Set<Int>>>()
    private fun noticing(ops: FileOps = RealFileOps) = ProgrammeStore(dir, ops, base) { id, done ->
        assertTrue("only after a durable save", File(dir, "progress-$id.json").readText().isNotEmpty())
        notices += id to done
    }

    @Test fun doneChangedFiresOnlyAfterASaveThatChangesTheSet() = runTest {
        val s = noticing()
        assertTrue(s.save(programme(), ProgrammeProgress(full)))
        assertTrue(s.save(programme(), ProgrammeProgress(full.copy(weights = emptyMap())))) // same days done
        assertTrue(s.save(programme(), ProgrammeProgress(full.copy(done = setOf(0, 1)))))
        assertEquals(listOf("d28" to setOf(0), "d28" to setOf(0, 1)), notices)
        assertEquals(setOf(0, 1), store().load(programme()).state.done)
    }

    @Test fun doneChangedNeverFiresOnAFailedOrBlockedSave() = runTest {
        var failMoves = true
        var failReads = false
        val ops = object : FileOps by RealFileOps {
            override fun moveAtomic(from: File, to: File) = if (failMoves) throw java.io.IOException("disk full") else RealFileOps.moveAtomic(from, to)
            override fun readText(file: File): String = if (failReads) throw java.io.IOException("busy") else RealFileOps.readText(file)
        }
        val s = noticing(ops)
        assertFalse(s.save(programme(), ProgrammeProgress(full)))
        assertEquals(emptyList<Pair<String, Set<Int>>>(), notices)
        failMoves = false
        assertTrue(s.save(programme(), ProgrammeProgress(full)))
        failReads = true
        s.load(programme()) // unreadable: saves are blocked
        assertFalse(s.save(programme(), ProgrammeProgress(full.copy(done = setOf(2)))))
        assertEquals(listOf("d28" to setOf(0)), notices)
    }

    @Test fun doneChangedFiresAgainAfterClearAll() = runTest {
        val s = noticing()
        assertTrue(s.save(programme(), ProgrammeProgress(full)))
        assertTrue(s.clearAll(confirm = true))
        assertTrue(s.save(programme(), ProgrammeProgress(full)))
        assertEquals(listOf("d28" to setOf(0), "d28" to setOf(0)), notices)
    }
}
