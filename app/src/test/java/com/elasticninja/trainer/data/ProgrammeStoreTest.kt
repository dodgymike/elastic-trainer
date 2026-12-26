package com.elasticninja.trainer.data

import com.elasticninja.trainer.R
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.CustomAchievement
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
    private val dir: File = createTempDirectory("store").toFile()
    private fun store(ops: FileOps = RealFileOps) = ProgrammeStore(dir, ops)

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
        assertTrue(f.name.matches(Regex("progress-h[0-9a-f]{24}\\.json")))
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
        assertTrue(dir.list()!!.any { it.startsWith("progress-d28.json.corrupt-") })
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
}
