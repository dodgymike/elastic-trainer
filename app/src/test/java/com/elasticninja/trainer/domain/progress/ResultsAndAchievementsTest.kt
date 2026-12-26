package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.ResultTest
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invented fixtures only; the generated programme is checked structurally via -Dhandover.assets. */
class ResultsAndAchievementsTest {
    private val ex = listOf("aa", "bb", "qx", "qy").associateWith { Exercise(it, "k", "N-$it", "H-$it") }

    /** Four weeks of seven days; day 0 of weeks 0, 1 and 3 is a test day feeding "rx" and "ry". */
    private fun fixture(): Programme = Programme(
        id = "fx", title = "Fixture",
        weeks = (0 until 4).map { w ->
            Week("W$w", days = (0 until 7).map { d ->
                val items = if (d == 0 && w != 2) listOf(Item("aa", "1"), Item("qx", "t", "rx"), Item("qy", "t", "ry"))
                else listOf(Item("aa", "1"), Item("bb", "2"))
                Day(w * 7 + d, "D$d", 10, d == 6, items)
            })
        },
        exercises = ex,
        tests = listOf(ResultTest("rx", "Alpha", "Area1", "units1"), ResultTest("ry", "Beta", "Area2", "units2"),
            ResultTest("rz", "Gamma", "Area3", "units3")),
        testFeeds = mapOf("qx" to "rx", "qy" to "ry"),
        testColumns = mapOf(0 to 0, 1 to 1, 3 to 2),
        ownAchievements = listOf("own-a", "own-b", "own-c"),
    )

    private val p = fixture()
    private val empty = ProgressState(programmeId = p.id)
    private fun day(i: Int) = p.days[i]
    private fun row(vararg v: String) = v.toList()

    // ---- columns and recording ----

    @Test fun weekToColumnMappingSkipsTheUnmappedWeek() {
        assertEquals(TestScores.START, TestScores.columnFor(p, day(0)))
        assertEquals(TestScores.START, TestScores.columnFor(p, day(6)))
        assertEquals(TestScores.HALFWAY, TestScores.columnFor(p, day(7)))
        assertEquals(null, TestScores.columnFor(p, day(14)))
        assertEquals(TestScores.FINISH, TestScores.columnFor(p, day(21)))
        assertEquals(null, TestScores.columnFor(p, Day(99, "x", 0, false, emptyList())))
    }

    @Test fun recordWritesFlooredSecondsInTheWeekColumnAndTicksTheItem() {
        var s = TestScores.recordTestScore(empty, p, day(0), "rx", 42.9)
        assertEquals(row("42", "", ""), s.tests["rx"])
        assertTrue(DayProgress.isTicked(s, day(0), 1))
        assertFalse(DayProgress.isTicked(s, day(0), 2))
        s = TestScores.recordTestScore(s, p, day(7), "rx", 50.0)
        s = TestScores.recordTestScore(s, p, day(21), "rx", 61.2)
        assertEquals(row("42", "50", "61"), s.tests["rx"])
        // Saving again overwrites that column only.
        s = TestScores.recordTestScore(s, p, day(7), "rx", 48.0)
        assertEquals(row("42", "48", "61"), s.tests["rx"])
    }

    @Test fun recordWithPositionTicksThatItemOnly() {
        val d = Day(50, "D", 10, false, listOf(Item("qx", "t", "rx"), Item("qx", "t", "rx")))
        val s = TestScores.recordTestScore(empty, p, d, "rx", 5.0, position = 1)
        assertFalse(DayProgress.isTicked(s, d, 0))
        assertTrue(DayProgress.isTicked(s, d, 1))
        // A position that does not feed the key falls back to the first feeder.
        val t = TestScores.recordTestScore(empty, p, day(0), "rx", 5.0, position = 0)
        assertTrue(DayProgress.isTicked(t, day(0), 1))
    }

    @Test fun restoreCustomPutsTheGoalBack() {
        val s = ProgressState(custom = listOf(CustomAchievement("a"), CustomAchievement("c")))
        val back = Achievements.restoreCustom(s, 1, CustomAchievement("b", true))
        assertEquals(listOf("a", "b", "c"), back.custom.map { it.text })
        assertEquals("z", Achievements.restoreCustom(s, 9, CustomAchievement("z")).custom.last().text)
    }

    @Test fun restoreCustomClampsANegativeIndexAndAnOrderChange() {
        val s = ProgressState(custom = listOf(CustomAchievement("a"), CustomAchievement("b")))
        assertEquals("z", Achievements.restoreCustom(s, -3, CustomAchievement("z")).custom.first().text)
        // A goal added after the remove shifts the order; Undo still re-inserts at the old index.
        val removed = Achievements.removeCustom(s, 0)
        val later = Achievements.addCustom(removed, "c")
        assertEquals(listOf("a", "b", "c"), Achievements.restoreCustom(later, 0, CustomAchievement("a")).custom.map { it.text })
        val shorter = Achievements.removeCustom(later, 0)
        assertEquals(listOf("c", "a"), Achievements.restoreCustom(shorter, 5, CustomAchievement("a")).custom.map { it.text })
    }

    @Test fun restorePastTheSoftCapStillRestores() {
        val full = ProgressState(custom = List(100) { CustomAchievement("g$it") })
        assertEquals(101, Achievements.restoreCustom(full, 50, CustomAchievement("x")).custom.size)
    }

    @Test fun recordingTheLastItemMarksTheDayDone() {
        var s = DayProgress.setTick(empty, day(0), 0, true)
        s = TestScores.recordTestScore(s, p, day(0), "rx", 5.0)
        assertFalse(DayProgress.isDayDone(s, day(0)))
        s = TestScores.recordTestScore(s, p, day(0), "ry", 5.0)
        assertTrue(DayProgress.isDayDone(s, day(0)))
    }

    @Test fun recordInUnmappedWeekDropsScoreButStillTicks() {
        val noFirstWeek = p.copy(testColumns = p.testColumns - 0)
        val s = TestScores.recordTestScore(empty, noFirstWeek, day(0), "rx", 30.0)
        assertTrue(s.tests["rx"].orEmpty().all { it.isEmpty() })
        assertTrue(DayProgress.isTicked(s, day(0), 1))
    }

    @Test fun recordForKeyNotOnTheDayScoresWithoutTicking() {
        val s = TestScores.recordTestScore(empty, p, day(1), "rx", 9.0)
        assertEquals(row("9", "", ""), s.tests["rx"])
        assertTrue(s.ticks.isEmpty())
    }

    @Test fun manualEntryStoresRawTextAndIgnoresBadColumns() {
        var s = TestScores.setScore(empty, "rz", TestScores.FINISH, "1.5")
        assertEquals(row("", "", "1.5"), s.tests["rz"])
        s = TestScores.setScore(s, "rz", TestScores.FINISH, "")
        assertEquals(row("", "", ""), s.tests["rz"])
        assertEquals(s, TestScores.setScore(s, "rz", 3, "1"))
        assertEquals(s, TestScores.setScore(s, "rz", -1, "1"))
        assertTrue(s.ticks.isEmpty())
        // A short stored row is padded to three columns.
        val short = empty.copy(tests = mapOf("rx" to listOf("4")))
        assertEquals(row("4", "", "7"), TestScores.setScore(short, "rx", 2, "7").tests["rx"])
    }

    // ---- change column ----

    @Test fun changeUsesFinishElseHalfwayMinusStart() {
        assertEquals("+10", TestScores.change(row("20", "25", "30")))
        assertEquals("+5", TestScores.change(row("20", "25", "")))
        assertEquals("+10", TestScores.change(row("20", "", "30")))
    }

    @Test fun changeIsBlankWithoutStartOrAnyLaterScore() {
        assertEquals("", TestScores.change(row("20", "", "")))
        assertEquals("", TestScores.change(row("", "25", "30")))
        assertEquals("", TestScores.change(row("", "", "")))
        assertEquals("", TestScores.change(emptyList()))
        assertEquals("", TestScores.change(row("abc", "5", "")))
        assertEquals("", TestScores.change(row("5", "abc", "x")))
    }

    @Test fun changeSignRoundingAndFormatting() {
        assertEquals("-7", TestScores.change(row("30", "", "23")))
        assertEquals("0", TestScores.change(row("30", "", "30")))
        assertEquals("0", TestScores.change(row("1.001", "", "1")))
        assertEquals("+0.3", TestScores.change(row("0.1", "", "0.4")))
        // Binary floats, as in JS: 2.235 - 1 is just under 1.235.
        assertEquals("+1.23", TestScores.change(row("1", "", "2.235")))
        // Halves round towards +infinity, so -12.5 hundredths becomes -12.
        assertEquals("-0.12", TestScores.change(row("0.125", "", "0")))
        assertEquals("-1.25", TestScores.change(row("2.25", "", "1")))
        assertEquals("+2.5", TestScores.change(row("1.5", "4", "")))
        assertEquals("+1000", TestScores.change(row("0", "", "1e3")))
    }

    @Test fun junkFinishFallsBackToHalfway() {
        assertEquals("+3", TestScores.change(row("2", "5", "n/a")))
        // JS reads whitespace-only text as 0 (the page's number input never produces it).
        assertEquals("+3", TestScores.change(row(" ", "", "3")))
    }

    @Test fun scoreTableHasOneRowPerTestWithUnits() {
        var s = TestScores.setScore(empty, "rx", 0, "10")
        s = TestScores.setScore(s, "rx", 2, "4")
        val t = TestScores.scoreTable(p, s)
        assertEquals(listOf("rx", "ry", "rz"), t.map { it.key })
        assertEquals(ScoreRow("rx", "Alpha", "Area1", "units1", "10", "", "4", "-6"), t[0])
        assertEquals(ScoreRow("ry", "Beta", "Area2", "units2", "", "", "", ""), t[1])
    }

    // ---- automatic achievements ----

    private fun unlocked(s: ProgressState) = Achievements.autoAchievements(p, s).associate { it.id to it.unlocked }

    @Test fun sixAutoAchievementsAllLockedAtStart() {
        val a = Achievements.autoAchievements(p, empty)
        assertEquals(listOf("first-day", "week-1", "week-2", "week-3", "week-4", "all-days"), a.map { it.id })
        assertTrue(a.none { it.unlocked })
    }

    @Test fun firstDayUnlocksOnAnyDoneDay() {
        val u = unlocked(empty.copy(done = setOf(17)))
        assertEquals(true, u["first-day"])
        assertEquals(1, u.values.count { it })
    }

    @Test fun eachWeekUnlocksOnItsFirstSixDays() {
        for (w in 0 until 4) {
            val six = empty.copy(done = (w * 7 until w * 7 + 6).toSet())
            val u = unlocked(six)
            assertEquals("week $w", true, u[Achievements.weekId(w)])
            assertEquals(listOf(true, false), listOf(u["first-day"], u["all-days"]))
            assertEquals(2, u.values.count { it })
            val five = empty.copy(done = (w * 7 until w * 7 + 5).toSet() + (w * 7 + 6))
            assertEquals("week $w", false, unlocked(five)[Achievements.weekId(w)])
        }
    }

    @Test fun allDaysNeedsEveryDayIncludingRestDays() {
        val allButRest = empty.copy(done = p.days.filterNot { it.restDay }.map { it.index }.toSet())
        val u = unlocked(allButRest)
        assertEquals(false, u["all-days"])
        assertEquals(5, u.values.count { it })
        val all = unlocked(empty.copy(done = p.days.map { it.index }.toSet()))
        assertTrue(all.values.all { it })
    }

    @Test fun emptyProgrammeUnlocksNothing() {
        val none = Programme("e", "E", emptyList(), emptyMap())
        val a = Achievements.autoAchievements(none, empty)
        assertEquals(listOf("first-day", "all-days"), a.map { it.id })
        assertTrue(a.none { it.unlocked })
    }

    // ---- own achievements ----

    @Test fun ownAchievementsToggleWithinRange() {
        var s = Achievements.toggleOwn(empty, p, 1)
        assertTrue(Achievements.isOwnTicked(s, 1))
        assertFalse(Achievements.isOwnTicked(s, 0))
        s = Achievements.setOwn(s, p, 2, true)
        assertEquals(setOf(1, 2), s.own)
        s = Achievements.toggleOwn(s, p, 1)
        assertEquals(setOf(2), s.own)
        assertEquals(s, Achievements.setOwn(s, p, 3, true))
        assertEquals(s, Achievements.toggleOwn(s, p, -1))
    }

    // ---- custom achievements ----

    @Test fun addCustomTrimsCapsAndRejectsBlank() {
        var s = Achievements.addCustom(empty, "  zz one  ")
        assertEquals(listOf(CustomAchievement("zz one", false)), s.custom)
        assertEquals(s, Achievements.addCustom(s, "   "))
        assertEquals(s, Achievements.addCustom(s, ""))
        s = Achievements.addCustom(s, "q".repeat(100))
        assertEquals(Achievements.MAX_CUSTOM_CHARS, s.custom[1].text.length)
        // The field truncates before trimming, as a maxlength input does.
        val padded = Achievements.addCustom(empty, " ".repeat(79) + "ab")
        assertEquals("a", padded.custom.single().text)
    }

    @Test fun customHasNoCountCapAndAllowsDuplicates() {
        val s = (1..60).fold(empty) { acc, _ -> Achievements.addCustom(acc, "same") }
        assertEquals(60, s.custom.size)
    }

    @Test fun customTickAndRemoveByIndex() {
        var s = listOf("one", "two", "three").fold(empty) { acc, t -> Achievements.addCustom(acc, t) }
        s = Achievements.toggleCustom(s, 1)
        assertTrue(s.custom[1].on)
        s = Achievements.setCustom(s, 2, true)
        s = Achievements.removeCustom(s, 0)
        assertEquals(listOf(CustomAchievement("two", true), CustomAchievement("three", true)), s.custom)
        assertEquals(s, Achievements.removeCustom(s, 5))
        assertEquals(s, Achievements.toggleCustom(s, -1))
        assertEquals(s, Achievements.setCustom(s, 2, false))
    }

    // ---- persistence ----

    @Test fun newFieldsRoundTripAndOldJsonDecodes() {
        val json = Json { ignoreUnknownKeys = true }
        var s = TestScores.recordTestScore(empty, p, day(0), "rx", 12.0)
        s = Achievements.toggleOwn(s, p, 0)
        s = Achievements.setCustom(Achievements.addCustom(s, "zz"), 0, true)
        assertEquals(s, json.decodeFromString<ProgressState>(json.encodeToString(s)))
        val old = json.decodeFromString<ProgressState>("""{"programmeId":"fx","done":[1],"ticks":{"1":[0]}}""")
        assertTrue(old.tests.isEmpty() && old.own.isEmpty() && old.custom.isEmpty())
        val partial = json.decodeFromString<ProgressState>("""{"custom":[{"on":true},{"text":"t"}]}""")
        assertEquals(listOf(CustomAchievement("", true), CustomAchievement("t", false)), partial.custom)
    }

    // ---- generated programme (structural, skipped without the page) ----

    private fun generated(): Programme {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        return requireNotNull(HandoverProgrammeLoader.fromJson(file!!.readText()))
    }

    @Test fun generatedTestsFeedsAndColumnsAreConsistent() {
        val g = generated()
        val keys = g.tests.map { it.key }.toSet()
        assertEquals(g.tests.size, keys.size)
        assertTrue(g.tests.isNotEmpty())
        assertTrue("feeds point at tests", g.testFeeds.values.all { it in keys })
        assertEquals("columns are start, halfway, finish once each", setOf(0, 1, 2), g.testColumns.values.toSet())
        assertEquals(3, g.testColumns.size)
        assertTrue(g.testColumns.keys.all { it in g.weeks.indices })
        // Every timer-fed item sits in a week that has a column, so its score lands somewhere.
        val fed = g.days.filter { d -> d.items.any { it.resultKey != null } }
        assertTrue(fed.isNotEmpty())
        fed.forEach { assertNotNull("day ${it.index}", TestScores.columnFor(g, it)) }
        assertEquals(g.tests.map { it.key }, TestScores.scoreTable(g, ProgressState()).map { it.key })
    }

    @Test fun generatedAchievementCountsMatchTheAsset() {
        val g = generated()
        val auto = Achievements.autoAchievements(g, ProgressState())
        assertEquals(6, auto.size)
        assertEquals(6, g.ownAchievements.size)
        assertTrue(g.ownAchievements.all { it.isNotBlank() })
        val all = ProgressState(done = g.days.map { it.index }.toSet())
        assertTrue(Achievements.autoAchievements(g, all).all { it.unlocked })
        val owned = g.ownAchievements.indices.fold(ProgressState()) { acc, i -> Achievements.toggleOwn(acc, g, i) }
        assertEquals(g.ownAchievements.indices.toSet(), owned.own)
    }

    @Test fun generatedRecordingEveryFedItemFillsAllThreeColumns() {
        val g = generated()
        var s = ProgressState(programmeId = g.id)
        g.days.forEach { d -> d.items.mapNotNull { it.resultKey }.forEach { s = TestScores.recordTestScore(s, g, d, it, 10.0) } }
        g.testFeeds.values.toSet().forEach { k -> assertEquals(k, listOf("10", "10", "10"), s.tests[k]) }
        TestScores.scoreTable(g, s).filter { it.key in g.testFeeds.values }.forEach { assertEquals("0", it.change) }
    }
}
