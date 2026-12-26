package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Invented fixtures only; the generated programme is checked structurally via -Dhandover.assets. */
class TrailLayoutTest {
    private fun fixture(weeks: Int, days: Int = 7) = Programme(
        id = "fx", title = "Fixture", exercises = emptyMap(),
        weeks = (0 until weeks).map { w ->
            Week("W$w", days = (0 until days).map { d -> Day(w * days + d, "D$d", 10, d == days - 1, emptyList()) })
        },
    )

    private fun check(p: Programme) {
        val pos = TrailLayout.positions(p)
        assertEquals(p.days.size, pos.size)
        assertEquals(p.days.map { it.index }, pos.map { it.index })
        pos.forEach { assertTrue("$it", it.x in 0f..1f && it.y in 0f..1f) }
        // Weeks run down the mountain: every week sits below the one before it.
        p.weeks.indices.zipWithNext().forEach { (a, b) ->
            assertTrue(pos.filter { it.week == a }.maxOf { it.y } < pos.filter { it.week == b }.minOf { it.y })
        }
        // Within a week the path is monotone in x, left to right on even weeks, right to left on odd.
        p.weeks.indices.forEach { w ->
            val xs = pos.filter { it.week == w }.map { it.x }
            assertEquals(if (w % 2 == 0) xs.sorted() else xs.sorted().reversed(), xs)
        }
    }

    @Test fun fourWeeksMatchThePageRows() {
        val pos = TrailLayout.positions(fixture(4))
        assertEquals(28, pos.size)
        assertEquals(205f / 620f, pos[0].x, 1e-5f)
        assertEquals(420f / 620f, pos[6].x, 1e-5f)
        assertEquals(110f / 620f, pos[14].x, 1e-5f)
        assertEquals(560f / 620f, pos[21].x, 1e-5f)
    }

    @Test fun countsBoundsAndOrderForOtherShapes() {
        check(fixture(4)); check(fixture(1)); check(fixture(2)); check(fixture(6, days = 5)); check(fixture(3, days = 1))
    }

    @Test fun weekBoundariesAreRight() {
        val pos = TrailLayout.positions(fixture(4))
        pos.forEachIndexed { i, p -> assertEquals(i / 7, p.week); assertEquals(i % 7, p.dayInWeek) }
        // Odd weeks start where the even week before ended.
        assertEquals(pos[6].x, pos[7].x, 0.2f)
        assertTrue(pos[7].x > pos[13].x)
    }

    @Test fun emptyProgrammeHasNoPositions() {
        assertTrue(TrailLayout.positions(fixture(0)).isEmpty())
    }

    @Test fun nearestPicksTheClosestWithinReach() {
        val pos = TrailLayout.positions(fixture(4))
        val d = pos[3]
        assertEquals(3, TrailLayout.nearest(pos, d.x + 0.001f, d.y, 0.05f)?.index)
        assertNull(TrailLayout.nearest(pos, 0f, 0f, 0.05f))
    }

    @Test fun describeSaysWeekDayAndState() {
        val p = DayPos(9, 1, 2, 0f, 0f)
        assertEquals("Week 2, day 3, done", TrailLayout.describe(p, done = true, current = false, rest = false))
        assertEquals("Week 2, day 3, rest day, not done, current", TrailLayout.describe(p, done = false, current = true, rest = true))
    }

    @Test fun generatedProgrammeLaysOutEveryDay() {
        val dir = System.getProperty("handover.assets")
        val file = dir?.let { File(it, HandoverProgrammeLoader.PROGRAMME_ASSET) }
        assumeTrue("no local handover programme (handover.assets=$dir)", file?.isFile == true)
        val g = HandoverProgrammeLoader.fromJson(file!!.readText())
        assertNotNull(g)
        check(g!!)
        assertEquals(g.days.size, TrailLayout.positions(g).size)
    }
}
