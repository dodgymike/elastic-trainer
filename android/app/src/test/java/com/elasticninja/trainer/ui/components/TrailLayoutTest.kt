package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.io.File
import kotlin.math.hypot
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
        p.weeks.indices.zipWithNext().forEach { (a, b) ->
            assertTrue(pos.filter { it.week == a }.maxOf { it.y } < pos.filter { it.week == b }.minOf { it.y })
        }
        p.weeks.indices.forEach { w ->
            val xs = pos.filter { it.week == w }.map { it.x }
            assertEquals(if (w % 2 == 0) xs.sorted() else xs.sorted().reversed(), xs)
        }
        // Markers never touch: every pair is at least two radii apart (on the page's own scale).
        val r = TrailLayout.markerRadius(p)
        assertTrue(r > 0f)
        for (i in pos.indices) for (j in i + 1 until pos.size) {
            val d = hypot((pos[i].x - pos[j].x) * TrailLayout.PAGE_W, (pos[i].y - pos[j].y) * TrailLayout.PAGE_H)
            assertTrue("markers $i and $j overlap (d=$d r=$r)", d >= 2 * r)
        }
    }

    @Test fun sevenDayWeeksAreAtLeast40dpApartOn380dp() {
        val pos = TrailLayout.positions(fixture(4))
        val dp = 380f
        pos.zipWithNext().filter { (a, b) -> a.week == b.week }.forEach { (a, b) ->
            val d = hypot((b.x - a.x) * dp, (b.y - a.y) * dp * TrailLayout.PAGE_H / TrailLayout.PAGE_W)
            assertTrue("gap $d", d >= 40f)
        }
        assertEquals(14f, TrailLayout.markerRadius(fixture(4)), 1e-5f)
    }

    @Test fun countsBoundsAndOrderForOtherShapes() {
        check(fixture(4)); check(fixture(1)); check(fixture(2)); check(fixture(6, days = 5)); check(fixture(3, days = 1))
    }

    @Test fun manyWeeksAndLongWeeksNeverOverlap() {
        check(fixture(12)); check(fixture(4, days = 10)); check(fixture(10, days = 10))
    }

    @Test fun weekBoundariesAreRight() {
        val pos = TrailLayout.positions(fixture(4))
        pos.forEachIndexed { i, p -> assertEquals(i / 7, p.week); assertEquals(i % 7, p.dayInWeek) }
        assertEquals(pos[6].x, pos[7].x, 0.2f)
        assertTrue(pos[7].x > pos[13].x)
    }

    @Test fun emptyProgrammeHasNoPositions() {
        assertTrue(TrailLayout.positions(fixture(0)).isEmpty())
        assertNull(TrailLayout.firstOpen(fixture(0), emptySet()))
    }

    @Test fun tapReachIsMeasuredInPixels() {
        val pos = TrailLayout.positions(fixture(4))
        val w = 1140f; val h = w * TrailLayout.PAGE_H / TrailLayout.PAGE_W // 380dp at 3x
        val d = pos[10]
        val px = d.x * w; val py = d.y * h
        val dp = 3f
        assertEquals(10, TrailLayout.nearest(pos, px, py - 20 * dp, w, h, 24 * dp)?.index)
        assertEquals(10, TrailLayout.nearest(pos, px + 20 * dp, py, w, h, 24 * dp)?.index)
        assertNull(TrailLayout.nearest(pos, 0f, 0f, w, h, 24 * dp))
    }

    @Test fun touchNodesAreClampedToNeighbourSpacing() {
        val pos = TrailLayout.positions(fixture(4))
        val w = 1140f; val h = w * TrailLayout.PAGE_H / TrailLayout.PAGE_W
        val near = TrailLayout.neighbourPx(pos, w, h)
        assertEquals(pos.size, near.size)
        assertTrue(near.all { it >= 40f * 3f - 1f })
    }

    @Test fun firstOpenIsTheRidersDay() {
        val p = fixture(2)
        assertEquals(0, TrailLayout.firstOpen(p, emptySet()))
        assertEquals(3, TrailLayout.firstOpen(p, setOf(0, 1, 2, 5)))
        assertEquals(13, TrailLayout.firstOpen(p, p.days.map { it.index }.toSet()))
    }

    @Test fun selectedDayStateTextStartsWithSelected() {
        val t = "Today, %1\$s"; val sel = "Selected, %1\$s"
        assertEquals("Selected, Done", TrailLayout.stateText("Done", false, true, t, sel))
        assertEquals("Selected, Today, Not done yet", TrailLayout.stateText("Not done yet", true, true, t, sel))
        assertEquals("Today, Done", TrailLayout.stateText("Done", true, false, t, sel))
        assertEquals("Rest day", TrailLayout.stateText("Rest day", false, false, t, sel))
    }

    @Test fun mapNeverUsesSelectedOrToggleSemantics() {
        // A Button with selected/toggleable state is announced as a toggle; selection is spoken via the state text instead.
        val src = File("src/main/java/com/elasticninja/trainer/ui/components/TrailMap.kt")
        assumeTrue(src.isFile)
        val text = src.readText()
        assertTrue(!Regex("(?m)^\\s*selected\\s*=").containsMatchIn(text.lines().filter { !it.trimStart().startsWith("*") && !it.trimStart().startsWith("//") }.joinToString("\n")))
        assertTrue(!text.contains("toggleableState"))
    }

    @Test fun noTreeSitsOnADayMarker() {
        val p = fixture(4)
        val r = TrailLayout.markerRadius(p)
        TrailLayout.positions(p).forEach { d ->
            val dx = d.x * TrailLayout.PAGE_W; val dy = d.y * TrailLayout.PAGE_H
            TrailLayout.TREES.forEach { (tx, ty) ->
                listOf(ty, ty - 13f, ty - 26f).forEach { y ->
                    assertTrue("tree ($tx,$ty) near day ${d.index}", hypot(tx - dx, y - dy) >= r + 4f)
                }
            }
        }
    }

    @Test fun dayStateOrder() {
        assertEquals(DayState.Done, TrailLayout.dayState(done = true, rest = true))
        assertEquals(DayState.Rest, TrailLayout.dayState(done = false, rest = true))
        assertEquals(DayState.NotDone, TrailLayout.dayState(done = false, rest = false))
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
