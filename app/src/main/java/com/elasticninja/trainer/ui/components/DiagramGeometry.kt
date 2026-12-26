package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.PoseProp

/** Pure pose geometry (no Android or Compose imports): one frame -> shapes in a unit box, y down. */

data class UnitPoint(val x: Float, val y: Float)

/** Which page colour a shape uses; the composable maps these to real colours. */
enum class DiagramInk { NEAR, FAR, GROUND, PROP, FLAG }

/** [stroke] is in unit-box units (page stroke width / 100); 0 with [filled] means fill only. */
sealed interface DiagramShape {
    val ink: DiagramInk
    val stroke: Float
    val filled: Boolean
    fun points(): List<UnitPoint>
}

data class Polyline(val pts: List<UnitPoint>, override val ink: DiagramInk, override val stroke: Float) : DiagramShape {
    override val filled get() = false
    override fun points() = pts
}

data class Dot(val center: UnitPoint, val radius: Float, override val ink: DiagramInk, override val stroke: Float, override val filled: Boolean) : DiagramShape {
    override fun points() = listOf(
        UnitPoint(center.x - radius, center.y - radius), UnitPoint(center.x + radius, center.y + radius))
}

data class Box(val left: Float, val top: Float, val width: Float, val height: Float, val corner: Float,
    override val ink: DiagramInk, override val stroke: Float, override val filled: Boolean) : DiagramShape {
    override fun points() = listOf(UnitPoint(left, top), UnitPoint(left + width, top + height))
}

sealed interface PathStep { val to: UnitPoint }
data class MoveTo(override val to: UnitPoint) : PathStep
data class LineTo(override val to: UnitPoint) : PathStep
data class QuadTo(val control: UnitPoint, override val to: UnitPoint) : PathStep

data class Curve(val steps: List<PathStep>, override val ink: DiagramInk, override val stroke: Float, override val filled: Boolean) : DiagramShape {
    override fun points() = steps.flatMap { if (it is QuadTo) listOf(it.control, it.to) else listOf(it.to) }
}

/** A square drawing cell inside the canvas, in pixels. */
data class Cell(val left: Float, val top: Float, val size: Float)

object DiagramGeometry {
    /** The asset's grid is 100 x 100. */
    const val GRID = 100f
    const val HEAD_RADIUS = 6.5f
    /** Page: 8px gap and 8px corner radius on a 150px figure. */
    const val GAP_FRACTION = 8f / 150f
    const val CORNER_FRACTION = 8f / 150f

    private fun u(v: Double) = (v / GRID).toFloat()
    private fun pt(p: List<Double>) = UnitPoint(u(p[0]), u(p[1]))
    private fun line(p: List<List<Double>>?, ink: DiagramInk, width: Float) =
        p?.takeIf { it.size >= 2 && it.all { q -> q.size == 2 } }?.let { Polyline(it.map(::pt), ink, width / GRID) }

    /**
     * Page draw order (ground, props, far leg, far arm, torso, near leg, near arm, head), except that
     * `weight` props come after the near arm so a held weight is not hidden behind the hand (D18).
     */
    fun shapes(f: PoseFrame): List<DiagramShape> = buildList {
        val (weights, others) = f.props.partition { it.style == "weight" }
        if (f.ground) add(Polyline(listOf(UnitPoint(0.02f, 0.93f), UnitPoint(0.98f, 0.93f)), DiagramInk.GROUND, 2f / GRID))
        others.mapNotNullTo(this, ::prop)
        line(f.farLeg, DiagramInk.FAR, 5f)?.let(::add)
        line(f.farArm, DiagramInk.FAR, 5f)?.let(::add)
        line(f.torso, DiagramInk.NEAR, 8f)?.let(::add)
        line(f.nearLeg, DiagramInk.NEAR, 5.5f)?.let(::add)
        line(f.nearArm, DiagramInk.NEAR, 5.5f)?.let(::add)
        weights.mapNotNullTo(this, ::prop)
        if (f.head.size == 2) add(Dot(pt(f.head), HEAD_RADIUS / GRID, DiagramInk.NEAR, 0f, filled = true))
    }

    /** prop = grey outline 2.5; weight = flag fill; band and arrow = flag outline 3. Unknown or incomplete -> null. */
    fun prop(p: PoseProp): DiagramShape? {
        val (ink, stroke, filled) = when (p.style) {
            "prop" -> Triple(DiagramInk.PROP, 2.5f / GRID, false)
            "weight" -> Triple(DiagramInk.FLAG, 0f, true)
            "band", "arrow" -> Triple(DiagramInk.FLAG, 3f / GRID, false)
            else -> return null
        }
        return when (p.shape) {
            "circle" -> if (p.cx != null && p.cy != null && p.r != null) Dot(UnitPoint(u(p.cx), u(p.cy)), u(p.r), ink, stroke, filled) else null
            "rect" -> if (p.x != null && p.y != null && p.width != null && p.height != null)
                Box(u(p.x), u(p.y), u(p.width), u(p.height), u(p.rx ?: 0.0), ink, stroke, filled) else null
            "path" -> p.ops.mapNotNull { o ->
                val to = UnitPoint(u(o.x), u(o.y))
                when (o.op) {
                    "M" -> MoveTo(to)
                    "L" -> LineTo(to)
                    "Q" -> if (o.cx != null && o.cy != null) QuadTo(UnitPoint(u(o.cx), u(o.cy)), to) else null
                    else -> null
                }
            }.takeIf { it.isNotEmpty() && it.first() is MoveTo }?.let { Curve(it, ink, stroke, filled) }
            else -> null
        }
    }

    /** The layout always has room for two frames, so diagrams keep one size whatever the frame count. */
    const val SLOTS = 2

    /** Width / height of [count] square cells in a row with the page's gap. */
    fun aspectRatio(count: Int = SLOTS): Float = count.coerceAtLeast(1).let { n -> n + GAP_FRACTION * (n - 1) }

    /** Cell side for a two-slot row in [availableWidth], capped at [maxWidth] wide and [maxHeight] high. */
    fun cellSize(availableWidth: Float, maxWidth: Float, maxHeight: Float): Float =
        maxOf(0f, minOf(minOf(availableWidth, maxWidth) / aspectRatio(SLOTS), maxHeight))

    /** [count] equal squares in one row, as large as fits the box, centred both ways. */
    fun cells(width: Float, height: Float, count: Int): List<Cell> {
        if (count <= 0 || width <= 0f || height <= 0f) return emptyList()
        val size = minOf(height, width / aspectRatio(count))
        val gap = size * GAP_FRACTION
        val used = size * count + gap * (count - 1)
        val left = (width - used) / 2f
        val top = (height - size) / 2f
        return List(count) { Cell(left + it * (size + gap), top, size) }
    }

    /** Cells for [frames] frames: always the two-slot layout; one frame takes the left slot. */
    fun frameCells(width: Float, height: Float, frames: Int): List<Cell> =
        cells(width, height, SLOTS).take(frames.coerceIn(0, SLOTS))
}

/**
 * Opt-in frame alternation: hard cuts between frame 1 and 2 every [HOLD_MS], stopping after [CYCLES]
 * cycles on frame 2. A tap pauses or resumes; a tap once finished replays from frame 1.
 */
data class Flipbook(val step: Int = 0, val paused: Boolean = false) {
    /** 0 = first frame, 1 = second. */
    val frame: Int get() = step % 2
    val finished: Boolean get() = step >= LAST_STEP
    val running: Boolean get() = !paused && !finished

    fun tick(): Flipbook = if (running) copy(step = step + 1) else this
    fun tap(): Flipbook = if (finished) Flipbook() else copy(paused = !paused)

    companion object {
        const val CYCLES = 3
        /** 1-2 three times: steps 0..5, ending on an odd step (frame 2). */
        const val LAST_STEP = CYCLES * 2 - 1
        const val HOLD_MS = 1500L
        const val FADE_MS = 150
    }
}
