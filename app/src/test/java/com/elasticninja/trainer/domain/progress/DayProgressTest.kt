package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import java.time.LocalDate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invented fixtures only; the generated programme is checked structurally via -Dhandover.assets. */
class DayProgressTest {
    private val ex = listOf("aa", "bb", "cc").associateWith { Exercise(it, "k", "N-$it", "H-$it", logsWeight = it == "bb") }

    /** [weeks] weeks of seven days: six with three items, then a two-item rest day. */
    private fun fixture(weeks: Int = 4): Programme = Programme(
        id = "fx", title = "Fixture",
        weeks = (0 until weeks).map { w ->
            Week("W$w", days = (0 until 7).map { d ->
                val rest = d == 6
                val items = if (rest) listOf(Item("aa", "x"), Item("cc", "y")) else listOf(Item("aa", "1"), Item("bb", "2"), Item("cc", "3"))
                Day(w * 7 + d, "D$d", if (rest) 0 else 10, rest, items)
            })
        },
        exercises = ex,
    )

    private val p = fixture()
    private val empty = ProgressState(programmeId = p.id)
    private fun day(i: Int) = p.days[i]
    private fun doneUpTo(n: Int, s: ProgressState = empty) = s.copy(done = (0 until n).toSet())
    private fun tickAll(s: ProgressState, d: Day) = d.items.indices.fold(s) { acc, i -> DayProgress.setTick(acc, d, i, true) }
    private val start = LocalDate.of(2031, 3, 10)

    // ---- ticks and done ----

    @Test fun tickingEveryItemMarksTheDayDone() {
        var s = empty
        val d = day(0)
        s = DayProgress.setTick(s, d, 0, true)
        s = DayProgress.setTick(s, d, 1, true)
        assertTrue(DayProgress.isTicked(s, d, 1))
        assertFalse(DayProgress.isDayDone(s, d))
        s = DayProgress.setTick(s, d, 2, true)
        assertTrue(DayProgress.isDayDone(s, d))
        assertFalse(DayProgress.isDayDone(s, day(1)))
    }

    @Test fun untickAfterFullSheetUnmarksDone() {
        val d = day(3)
        val s = DayProgress.setTick(tickAll(empty, d), d, 1, false)
        assertFalse(DayProgress.isDayDone(s, d))
        assertFalse(DayProgress.isTicked(s, d, 1))
        assertTrue(DayProgress.isTicked(s, d, 0))
        // Re-ticking it marks the day done again.
        assertTrue(DayProgress.isDayDone(DayProgress.setTick(s, d, 1, true), d))
    }

    @Test fun manuallyDoneDayStaysDoneWhenAnItemIsUnticked() {
        val d = day(2)
        var s = DayProgress.setTick(empty, d, 0, true)
        s = DayProgress.toggleDayDone(s, d)
        assertTrue(DayProgress.isDayDone(s, d))
        s = DayProgress.setTick(s, d, 0, false)
        assertTrue("page quirk: only a full sheet un-marks on untick", DayProgress.isDayDone(s, d))
    }

    @Test fun markNotDoneKeepsTicksAndNextTickRestoresDone() {
        val d = day(1)
        var s = DayProgress.toggleDayDone(tickAll(empty, d), d)
        assertFalse(DayProgress.isDayDone(s, d))
        assertTrue(d.items.indices.all { DayProgress.isTicked(s, d, it) })
        // Ticking an already-ticked item of a full sheet marks done again (page sets done whenever full).
        s = DayProgress.setTick(s, d, 0, true)
        assertTrue(DayProgress.isDayDone(s, d))
    }

    @Test fun markDayDoneAndUndoLeaveTicksAlone() {
        val d = day(5)
        val ticked = DayProgress.setTick(empty, d, 2, true)
        val done = DayProgress.toggleDayDone(ticked, d)
        assertTrue(DayProgress.isDayDone(done, d))
        val undone = DayProgress.toggleDayDone(done, d)
        assertFalse(DayProgress.isDayDone(undone, d))
        assertEquals(ticked.ticks, undone.ticks)
    }

    @Test fun restDayTicksLikeAnyOtherDay() {
        val rest = day(6)
        assertTrue(rest.restDay)
        assertTrue(DayProgress.isDayDone(tickAll(empty, rest), rest))
    }

    @Test fun outOfRangeTickIsIgnored() {
        assertEquals(empty, DayProgress.setTick(empty, day(0), 3, true))
        assertEquals(empty, DayProgress.setTick(empty, day(0), -1, true))
    }

    // ---- firstOpen / openStart / weekTap ----

    @Test fun firstOpenIsFirstDayNotDoneOrLastWhenAllDone() {
        assertEquals(0, DayProgress.firstOpen(p, empty)!!.index)
        assertEquals(9, DayProgress.firstOpen(p, doneUpTo(9))!!.index)
        assertEquals(3, DayProgress.firstOpen(p, empty.copy(done = setOf(0, 1, 2, 5)))!!.index)
        assertEquals(27, DayProgress.firstOpen(p, doneUpTo(28))!!.index)
    }

    @Test fun openStartWithoutStartDateUsesFirstOpen() {
        assertEquals(4, DayProgress.openStart(p, doneUpTo(4), start)!!.index)
    }

    @Test fun openStartUsesTodaysOffsetInsideTheProgramme() {
        val s = doneUpTo(2).withStart(start)
        assertEquals(0, DayProgress.openStart(p, s, start)!!.index)
        assertEquals(13, DayProgress.openStart(p, s, start.plusDays(13))!!.index)
        assertEquals(27, DayProgress.openStart(p, s, start.plusDays(27))!!.index)
        // Today's day wins even when it is already done.
        assertEquals(1, DayProgress.openStart(p, s, start.plusDays(1))!!.index)
    }

    @Test fun openStartBeforeOrAfterTheProgrammeUsesFirstOpen() {
        val s = doneUpTo(5).withStart(start)
        assertEquals(5, DayProgress.openStart(p, s, start.minusDays(1))!!.index)
        assertEquals(5, DayProgress.openStart(p, s, start.plusDays(28))!!.index)
        assertEquals(5, DayProgress.openStart(p, s, start.plusDays(400))!!.index)
    }

    @Test fun openStartAcrossAMonthAndYearBoundary() {
        val s = empty.withStart(LocalDate.of(2031, 12, 20))
        assertEquals(12, DayProgress.openStart(p, s, LocalDate.of(2032, 1, 1))!!.index)
    }

    @Test fun weekTapOpensFirstDayNotDoneInThatWeek() {
        val w1 = p.weeks[1]
        assertEquals(7, DayProgress.weekTap(w1, empty)!!.index)
        assertEquals(10, DayProgress.weekTap(w1, empty.copy(done = setOf(7, 8, 9, 11)))!!.index)
        // Only the rest day left.
        assertEquals(13, DayProgress.weekTap(w1, empty.copy(done = (7..12).toSet()))!!.index)
        // Whole week done: its first day.
        assertEquals(7, DayProgress.weekTap(w1, empty.copy(done = (7..13).toSet()))!!.index)
        // Other weeks' progress does not matter.
        assertEquals(21, DayProgress.weekTap(p.weeks[3], doneUpTo(21))!!.index)
    }

    // ---- counts ----

    @Test fun completedCountOverTheProgramme() {
        assertEquals(28, DayProgress.totalDays(p))
        assertEquals(0, DayProgress.completedCount(p, empty))
        assertEquals(3, DayProgress.completedCount(p, empty.copy(done = setOf(0, 6, 27))))
        assertEquals(28, DayProgress.completedCount(p, doneUpTo(28)))
        assertTrue(DayProgress.allDone(p, doneUpTo(28)))
        assertFalse(DayProgress.allDone(p, doneUpTo(27)))
        // Indexes outside the programme never count.
        assertEquals(1, DayProgress.completedCount(p, empty.copy(done = setOf(0, 28, 99, -1))))
    }

    @Test fun weekDoneNeedsDaysOneToSixAndIgnoresTheRestDay() {
        val w0 = p.weeks[0]
        assertTrue(DayProgress.weekDone(w0, empty.copy(done = (0..5).toSet())))
        assertFalse(DayProgress.weekDone(w0, empty.copy(done = setOf(0, 1, 2, 3, 4, 6))))
        assertFalse(DayProgress.weekDone(w0, empty))
        assertTrue(DayProgress.weekDone(w0, empty.copy(done = (0..6).toSet())))
        // Week boundary: week 1 is not done by week 0's days.
        assertFalse(DayProgress.weekDone(p.weeks[1], empty.copy(done = (0..11).toSet() + 13)))
        assertTrue(DayProgress.weekDone(p.weeks[1], empty.copy(done = (7..12).toSet())))
    }

    // ---- dates ----

    @Test fun readyToRideFromIsTheDayAfterTheLastDay() {
        assertNull(DayProgress.readyToRideFrom(p, empty))
        val s = empty.withStart(start)
        assertEquals(start.plusDays(28), DayProgress.readyToRideFrom(p, s))
        assertEquals(start.plusDays(27), DayProgress.dateOf(s, day(27)))
        assertNull(DayProgress.dateOf(empty, day(3)))
        // A future start date still gives a date.
        assertEquals(LocalDate.of(2040, 1, 29), DayProgress.readyToRideFrom(p, empty.withStart(LocalDate.of(2040, 1, 1))))
    }

    @Test fun badOrBlankStartDateReadsAsNone() {
        assertNull(empty.start)
        assertNull(empty.copy(startDate = "2031-3-10").start)
        assertNull(empty.copy(startDate = "2031-02-30").start)
        assertNull("no JS Date rollover into the next year", empty.copy(startDate = "2031-13-01").start)
        assertNull(empty.copy(startDate = "not a date").start)
        assertEquals(start, empty.withStart(start).start)
        assertEquals("", empty.withStart(start).withStart(null).startDate)
    }

    // ---- last time ----

    @Test fun lastTimeIsTheMostRecentEarlierValueForTheSameMoveAndPlace() {
        var s = DayProgress.logWeight(empty, day(1), Mode.HOME, "bb", "5 kg")
        s = DayProgress.logWeight(s, day(8), Mode.HOME, "bb", "7 kg")
        s = DayProgress.logWeight(s, day(9), Mode.HOME, "bb", "")
        s = DayProgress.logWeight(s, day(4), Mode.GYM, "bb", "20 kg")
        assertNull(DayProgress.lastTime(s, day(0), Mode.HOME, "bb"))
        assertNull(DayProgress.lastTime(s, day(1), Mode.HOME, "bb"))
        assertEquals("5 kg", DayProgress.lastTime(s, day(2), Mode.HOME, "bb"))
        assertEquals("5 kg", DayProgress.lastTime(s, day(8), Mode.HOME, "bb"))
        // A blank later entry is skipped; the value logged on the day itself is never "last time".
        assertEquals("7 kg", DayProgress.lastTime(s, day(10), Mode.HOME, "bb"))
        assertEquals("20 kg", DayProgress.lastTime(s, day(20), Mode.GYM, "bb"))
        assertNull(DayProgress.lastTime(s, day(20), Mode.HOME, "aa"))
        assertEquals("7 kg", DayProgress.weightOn(s, day(8), Mode.HOME, "bb"))
        assertEquals("", DayProgress.weightOn(s, day(9), Mode.HOME, "bb"))
    }

    @Test fun exerciseOverloadsOnlyLogAndReadWeightLoggingMoves() {
        val weighted = ex.getValue("bb")
        val plain = ex.getValue("aa")
        var s = DayProgress.logWeight(empty, day(1), Mode.HOME, weighted, "5 kg")
        assertEquals(s, DayProgress.logWeight(s, day(1), Mode.HOME, plain, "9 kg"))
        // A raw-key value for a non-weight move is still hidden by the Exercise overload.
        s = DayProgress.logWeight(s, day(1), Mode.HOME, "aa", "9 kg")
        assertEquals("5 kg", DayProgress.lastTime(s, day(2), Mode.HOME, weighted))
        assertNull(DayProgress.lastTime(s, day(2), Mode.HOME, plain))
        assertEquals("9 kg", DayProgress.lastTime(s, day(2), Mode.HOME, "aa"))
    }

    @Test fun whitespaceOnlyWeightCountsAsLastTimeLikeThePage() {
        var s = DayProgress.logWeight(empty, day(1), Mode.HOME, "bb", "5 kg")
        s = DayProgress.logWeight(s, day(2), Mode.HOME, "bb", "  ")
        assertEquals("  ", DayProgress.lastTime(s, day(3), Mode.HOME, "bb"))
    }

    @Test fun emptyProgrammeAndEmptyWeekGiveNullInsteadOfThrowing() {
        val none = Programme("none", "None", emptyList(), emptyMap())
        assertNull(DayProgress.firstOpen(none, empty))
        assertNull(DayProgress.openStart(none, empty.withStart(start), start))
        assertNull(DayProgress.openStart(none, empty, start))
        assertNull(DayProgress.readyToRideFrom(none, empty))
        assertEquals(0, DayProgress.completedCount(none, empty))
        val bare = Week("W", days = emptyList())
        assertNull(DayProgress.weekTap(bare, empty))
        assertFalse(DayProgress.weekDone(bare, empty))
    }

    @Test fun loggedWeightIsCappedAtFortyChars() {
        val s = DayProgress.logWeight(empty, day(0), Mode.HOME, "bb", "9".repeat(60))
        assertEquals(40, DayProgress.weightOn(s, day(0), Mode.HOME, "bb").length)
    }

    // ---- serialization ----

    @Test fun stateRoundTripsAndToleratesUnknownAndMissingKeys() {
        val json = Json { ignoreUnknownKeys = true }
        var s = tickAll(empty, day(0)).withStart(start)
        s = DayProgress.logWeight(s, day(0), Mode.GYM, "bb", "3")
        val back = json.decodeFromString<ProgressState>(json.encodeToString(s))
        assertEquals(s, back)
        assertEquals(start, back.start)
        val sparse = json.decodeFromString<ProgressState>("""{"done":[2],"future":{"x":1}}""")
        assertEquals(setOf(2), sparse.done)
        assertNull(sparse.start)
        assertEquals(ProgressState(), json.decodeFromString<ProgressState>("{}"))
        // The parsed start is never encoded, and Int map keys are written as JSON strings.
        val tree = json.parseToJsonElement(json.encodeToString(s)).jsonObject
        assertFalse("start" in tree)
        assertEquals("2031-03-10", tree.getValue("startDate").jsonPrimitive.content)
        assertEquals(setOf("0"), tree.getValue("ticks").jsonObject.keys)
        assertEquals(setOf("0"), tree.getValue("weights").jsonObject.keys)
    }

    // ---- generated programme (structural, skipped without the page) ----

    private fun generated(): Programme {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        return requireNotNull(HandoverProgrammeLoader.fromJson(file!!.readText()))
    }

    @Test fun generatedProgrammeWeekDoneIgnoresDaySevenInEveryWeek() {
        val g = generated()
        assertEquals(4, g.weeks.size)
        val all = ProgressState(done = g.days.map { it.index }.toSet())
        g.weeks.forEachIndexed { i, w ->
            assertTrue("week $i day 7 is rest", w.days[6].restDay)
            val withoutRest = ProgressState(done = w.days.take(6).map { it.index }.toSet())
            assertTrue("week $i", DayProgress.weekDone(w, withoutRest))
            val missingOne = ProgressState(done = w.days.drop(1).map { it.index }.toSet())
            assertFalse("week $i", DayProgress.weekDone(w, missingOne))
            assertEquals(i * 7, DayProgress.weekTap(w, ProgressState())!!.index)
        }
        assertEquals(28, DayProgress.completedCount(g, all))
        assertEquals(28, DayProgress.totalDays(g))
        assertEquals(27, DayProgress.firstOpen(g, all)!!.index)
    }

    @Test fun generatedProgrammeTickingEveryItemCompletesAll28Days() {
        val g = generated()
        val s = g.days.fold(ProgressState(programmeId = g.id)) { acc, d -> tickAll(acc, d) }
        assertEquals(28, DayProgress.completedCount(g, s))
        assertTrue(DayProgress.allDone(g, s))
        assertEquals(g.days.map { it.index }, (0 until 28).toList())
        val st = ProgressState().withStart(start)
        assertEquals(start.plusDays(28), DayProgress.readyToRideFrom(g, st))
        g.days.forEach { assertEquals(it.index, DayProgress.openStart(g, st, start.plusDays(it.index.toLong()))!!.index) }
    }
}
