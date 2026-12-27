package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.PathOp
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.PoseProp
import com.elasticninja.trainer.data.handover.parseHandoverPoses
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.ui.theme.Contrast
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagramGeometryTest {
    private fun p(vararg xy: Int) = xy.toList().chunked(2).map { (x, y) -> listOf(x.toDouble(), y.toDouble()) }
    private val frame = PoseFrame(
        head = listOf(50.0, 10.0), torso = p(50, 20, 50, 50),
        nearArm = p(50, 25, 40, 40), farArm = p(50, 25, 60, 40),
        nearLeg = p(50, 50, 45, 90), farLeg = p(50, 50, 55, 90),
        props = listOf(PoseProp(shape = "circle", style = "weight", cx = 0.0, cy = 100.0, r = 4.0)),
    )

    @Test fun shapesFollowThePageDrawOrderAndStrokes() {
        val s = DiagramGeometry.shapes(frame)
        // The weight comes after the near arm, not with the other props (D18).
        assertEquals(listOf(DiagramInk.GROUND, DiagramInk.FAR, DiagramInk.FAR,
            DiagramInk.NEAR, DiagramInk.NEAR, DiagramInk.NEAR, DiagramInk.FLAG, DiagramInk.NEAR), s.map { it.ink })
        assertEquals(0.08f, s[3].stroke, 1e-6f) // torso
        assertEquals(0.055f, s[4].stroke, 1e-6f)
        val withProp = DiagramGeometry.shapes(frame.copy(props = frame.props + PoseProp("rect", "prop", x = 1.0, y = 1.0, width = 2.0, height = 2.0)))
        assertEquals(DiagramInk.PROP, withProp[1].ink)
        assertEquals(DiagramInk.FLAG, withProp[withProp.size - 2].ink)
        val head = s.last() as Dot
        assertTrue(head.filled)
        assertEquals(UnitPoint(0.5f, 0.1f), head.center)
        assertEquals(0.065f, head.radius, 1e-6f)
        assertEquals(UnitPoint(0.02f, 0.93f), s[0].points()[0])
    }

    @Test fun topDownFramesHaveNoGroundAndMissingLimbsAreSkipped() {
        val s = DiagramGeometry.shapes(frame.copy(ground = false, farArm = null, nearLeg = p(10, 10), props = emptyList()))
        assertFalse(s.any { it.ink == DiagramInk.GROUND })
        assertEquals(4, s.size) // far leg, torso, near arm, head
    }

    @Test fun pointsMapIntoTheUnitBox() {
        val pts = DiagramGeometry.shapes(frame.copy(props = emptyList())).flatMap { it.points() }
        assertTrue(pts.all { it.x in 0f..1f && it.y in 0f..1f })
        assertTrue(pts.contains(UnitPoint(0.45f, 0.9f)))
    }

    @Test fun propsMapStylesAndRejectIncompleteOnes() {
        val band = DiagramGeometry.prop(PoseProp("path", "band", ops = listOf(PathOp("M", 0.0, 0.0), PathOp("Q", 100.0, 100.0, cx = 50.0, cy = 0.0)))) as Curve
        assertEquals(DiagramInk.FLAG, band.ink); assertFalse(band.filled); assertEquals(0.03f, band.stroke, 1e-6f)
        assertEquals(QuadTo(UnitPoint(0.5f, 0f), UnitPoint(1f, 1f)), band.steps[1])
        val rect = DiagramGeometry.prop(PoseProp("rect", "prop", x = 10.0, y = 20.0, width = 30.0, height = 5.0)) as Box
        assertEquals(DiagramInk.PROP, rect.ink); assertEquals(0.025f, rect.stroke, 1e-6f)
        assertNull(DiagramGeometry.prop(PoseProp("circle", "prop", cx = 1.0)))
        assertNull(DiagramGeometry.prop(PoseProp("path", "arrow", ops = listOf(PathOp("L", 1.0, 1.0)))))
        assertNull(DiagramGeometry.prop(PoseProp("circle", "glow", cx = 1.0, cy = 1.0, r = 1.0)))
        assertNull(DiagramGeometry.prop(PoseProp("star", "prop")))
    }

    @Test fun cellsAreSquareFitTheBoxAndCentre() {
        listOf(Triple(300f, 100f, 2), Triple(100f, 300f, 2), Triple(200f, 200f, 1), Triple(1000f, 50f, 3)).forEach { (w, h, n) ->
            val cells = DiagramGeometry.cells(w, h, n)
            assertEquals(n, cells.size)
            val left = cells.first().left
            val right = cells.last().left + cells.last().size
            assertTrue(left >= -1e-3f && right <= w + 1e-3f)
            cells.forEach { assertTrue(it.top >= -1e-3f && it.top + it.size <= h + 1e-3f) }
            assertEquals(w - right, left, 1e-3f) // centred horizontally
            assertTrue(cells.all { it.size == cells[0].size })
            // Fills the limiting side.
            assertTrue(kotlin.math.abs(cells[0].size - h) < 1e-3f || kotlin.math.abs(right - left - w) < 1e-3f)
        }
        val two = DiagramGeometry.cells(1000f, 1000f, 2)
        assertEquals(two[0].size * DiagramGeometry.GAP_FRACTION, two[1].left - two[0].left - two[0].size, 1e-3f)
        assertTrue(DiagramGeometry.cells(0f, 10f, 2).isEmpty())
        assertTrue(DiagramGeometry.cells(10f, 10f, 0).isEmpty())
    }

    @Test fun aspectRatioMatchesCellLayout() {
        assertEquals(1f, DiagramGeometry.aspectRatio(1), 1e-6f)
        val r = DiagramGeometry.aspectRatio(2)
        val cells = DiagramGeometry.cells(r * 100f, 100f, 2)
        assertEquals(100f, cells[0].size, 1e-3f)
        assertEquals(0f, cells[0].left, 1e-3f)
    }

    @Test fun oneFrameGetsTheSameCellSizeAsEachOfTwo() {
        listOf(300f to 160f, 308f to 400f, 120f to 500f).forEach { (w, h) ->
            val one = DiagramGeometry.frameCells(w, h, 1)
            val two = DiagramGeometry.frameCells(w, h, 2)
            assertEquals(1, one.size); assertEquals(2, two.size)
            assertEquals(two[0], one[0]) // the left slot, same size and place
            assertEquals(two[1].size, one[0].size, 0f)
        }
        assertEquals(2, DiagramGeometry.frameCells(300f, 160f, 5).size)
    }

    @Test fun cellSizeIsCappedByWidthAndHeight() {
        val r = DiagramGeometry.aspectRatio()
        assertEquals(150f, DiagramGeometry.cellSize(1000f, 308f, 1000f), 1e-3f) // 308 = 2 x 150 + 8
        assertEquals(160f / 1f, DiagramGeometry.cellSize(1000f, 400f, 160f), 1e-3f)
        assertEquals(200f / r, DiagramGeometry.cellSize(200f, 308f, 160f), 1e-3f)
        assertEquals(150f, DiagramGeometry.cellSize(Float.POSITIVE_INFINITY, 308f, 160f), 1e-3f)
        assertEquals(0f, DiagramGeometry.cellSize(0f, 308f, 160f), 0f)
    }

    @Test fun flipbookStopsOnFrameTwoAfterThreeCyclesAndTapPauses() {
        var f = Flipbook()
        val seen = mutableListOf(f.frame)
        while (f.running) { f = f.tick(); seen += f.frame }
        assertEquals(listOf(0, 1, 0, 1, 0, 1), seen)
        assertTrue(f.finished); assertEquals(f, f.tick())
        assertEquals(Flipbook(), f.tap()) // replay
        val paused = Flipbook().tick().tap()
        assertFalse(paused.running); assertEquals(paused, paused.tick())
        assertEquals(1, paused.frame)
        assertTrue(paused.tap().running)
    }

    @Test fun groundAndFarLimbsReachThreeToOneOnTheCell() {
        listOf(DiagramColors.Ground, DiagramColors.Far, DiagramColors.Prop, DiagramColors.Near).forEach {
            assertTrue("$it", Contrast.ratio(it, DiagramColors.Cell) >= 3.0)
        }
    }

    @Test fun lookupReturnsNullWhenMissingAndFallsBackForGym() {
        val home = listOf(frame)
        val gymFrames = listOf(frame.copy(ground = false))
        val poses = HandoverPoses(diagrams = mapOf("a" to home, "a_g" to gymFrames, "b" to home, "empty" to emptyList()))
        assertSame(home, diagramFor(poses, "a", Mode.HOME))
        assertSame(gymFrames, diagramFor(poses, "a", Mode.GYM))
        assertSame(home, diagramFor(poses, "b", Mode.GYM))
        assertNull(diagramFor(poses, "missing", Mode.HOME))
        assertNull(diagramFor(poses, "empty", Mode.HOME))
        assertNull(diagramFor(poses, null, Mode.HOME))
        assertNull(diagramFor(poses, "", Mode.GYM))
        assertNull(diagramFor(null, "a", Mode.HOME))
    }

    @Test fun everyPointInTheBundledAssetIsInTheUnitBox() {
        val poses = requireNotNull(parseHandoverPoses(File("src/main/assets/diagrams/first-chair-poses.json").readText()))
        poses.diagrams.forEach { (key, frames) ->
            frames.flatMap(DiagramGeometry::shapes).forEach { sh ->
                val pts = if (sh is Dot && sh.ink == DiagramInk.NEAR) listOf(sh.center) else sh.points()
                pts.forEach { assertTrue("$key $it", it.x in 0f..1f && it.y in 0f..1f) }
            }
        }
    }

    /** Structural check of the committed asset: every frame has drawable joints and props. */
    @Test fun committedPosesAssetIsDrawable() {
        val poses = requireNotNull(parseHandoverPoses(File("src/main/assets/diagrams/first-chair-poses.json").readText()))
        assertTrue(poses.diagrams.isNotEmpty())
        poses.diagrams.forEach { (key, frames) ->
            assertTrue(key, frames.size in 1..2)
            frames.forEach { f ->
                assertEquals(key, 2, f.head.size)
                listOfNotNull(f.torso, f.nearArm, f.nearLeg, f.farArm, f.farLeg).forEach { limb ->
                    assertTrue(key, limb.size >= 2 && limb.all { it.size == 2 && it.all { v -> v in 0.0..100.0 } })
                }
                f.props.forEach { assertTrue("$key prop ${it.shape}/${it.style}", DiagramGeometry.prop(it) != null) }
                val shapes = DiagramGeometry.shapes(f)
                val limbs = listOfNotNull(f.torso, f.nearArm, f.nearLeg, f.farArm, f.farLeg).size
                assertEquals(key, (if (f.ground) 1 else 0) + f.props.size + limbs + 1, shapes.size)
                shapes.filter { it !is Curve && it !is Box && !(it is Dot && it.ink != DiagramInk.NEAR) }
                    .flatMap { it.points() }.forEach { assertTrue(key, it.x in -0.1f..1.1f && it.y in -0.1f..1.1f) }
            }
            // "Seen from above" is captioned from the first frame, so both frames must agree.
            assertTrue(key, frames.all { it.ground == frames[0].ground })
        }
    }
}
