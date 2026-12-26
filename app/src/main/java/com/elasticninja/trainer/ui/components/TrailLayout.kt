package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.model.v2.Programme
import kotlin.math.hypot

/** One day's marker position in the unit box (0..1 both ways, y down). */
data class DayPos(val index: Int, val week: Int, val dayInWeek: Int, val x: Float, val y: Float)

/** Pure layout of the designer's trail map: one traverse per week, zig-zagging down the mountain. */
object TrailLayout {
    /** The page's drawing space; positions are divided by it to land in the unit box. */
    const val PAGE_W = 620f
    const val PAGE_H = 430f

    // Page rows per week: left x, right x, y of the middle day.
    private val pageRows = listOf(
        floatArrayOf(205f, 420f, 112f), floatArrayOf(160f, 470f, 196f),
        floatArrayOf(110f, 515f, 282f), floatArrayOf(60f, 560f, 372f),
    )

    private fun row(week: Int, weeks: Int): FloatArray {
        if (weeks == 4) return pageRows[week]
        val f = if (weeks <= 1) 0f else week / (weeks - 1f)
        return floatArrayOf(205f - 145f * f, 420f + 140f * f, 112f + 260f * f)
    }

    fun positions(programme: Programme): List<DayPos> {
        val n = programme.weeks.size
        return programme.weeks.flatMapIndexed { w, week ->
            val (a, b, y) = row(w, n).let { Triple(it[0], it[1], it[2]) }
            val m = week.days.size
            week.days.mapIndexed { d, day ->
                val t0 = if (m <= 1) 0f else d / (m - 1f)
                val t = if (w % 2 == 1) 1f - t0 else t0
                val py = y + (d - (m - 1) / 2f) * 4f
                DayPos(day.index, w, d, (a + (b - a) * t) / PAGE_W, py / PAGE_H)
            }
        }
    }

    /** The day whose centre is nearest to ([x], [y]) within [maxDist] (same units), or null. */
    fun nearest(positions: List<DayPos>, x: Float, y: Float, maxDist: Float): DayPos? =
        positions.minByOrNull { hypot(it.x - x, it.y - y) }?.takeIf { hypot(it.x - x, it.y - y) <= maxDist }

    /** TalkBack text for a day marker, 1-based week and day: "Week 2, day 3, done". */
    fun describe(pos: DayPos, done: Boolean, current: Boolean, rest: Boolean): String = buildString {
        append("Week ${pos.week + 1}, day ${pos.dayInWeek + 1}")
        if (rest) append(", rest day")
        append(if (done) ", done" else ", not done")
        if (current) append(", current")
    }
}
