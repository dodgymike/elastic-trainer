package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.model.v2.Programme
import kotlin.math.hypot
import kotlin.math.min

/** One day's marker position in the unit box (0..1 both ways, y down). */
data class DayPos(val index: Int, val week: Int, val dayInWeek: Int, val x: Float, val y: Float)

/** What a day's marker says: done wins, then rest day, else not done yet. */
enum class DayState { Done, Rest, NotDone }

/**
 * Pure layout of the designer's trail map: one traverse per week, zig-zagging down the mountain.
 * Deliberate deviation from the page (D17): rows are wider so adjacent days are about 40dp apart
 * on a 380dp map, and markers are larger, for touch accuracy.
 */
object TrailLayout {
    /** The page's drawing space; positions are divided by it to land in the unit box. */
    const val PAGE_W = 620f
    const val PAGE_H = 430f
    const val MAX_MARKER_RADIUS = 14f

    /** Tree bases in page units, kept clear of the week rows (see the test). */
    val TREES = listOf(14f to 430f, 34f to 430f, 580f to 430f, 600f to 430f)

    private const val TOP_Y = 112f
    private const val BOTTOM_Y = 372f

    private fun gap(weeks: Int) = if (weeks <= 1) BOTTOM_Y - TOP_Y else (BOTTOM_Y - TOP_Y) / (weeks - 1)
    private fun slope(weeks: Int, days: Int) = if (days <= 1) 0f else min(4f, 0.3f * gap(weeks) / (days - 1))
    private fun left(week: Int, weeks: Int) = 110f - 75f * (if (weeks <= 1) 0f else week / (weeks - 1f))
    private fun right(week: Int, weeks: Int) = 510f + 75f * (if (weeks <= 1) 0f else week / (weeks - 1f))

    fun positions(programme: Programme): List<DayPos> {
        val n = programme.weeks.size
        return programme.weeks.flatMapIndexed { w, week ->
            val a = left(w, n); val b = right(w, n)
            val y = if (n <= 1) 112f else TOP_Y + (BOTTOM_Y - TOP_Y) * w / (n - 1)
            val m = week.days.size
            val sl = slope(n, m)
            week.days.mapIndexed { d, day ->
                val t0 = if (m <= 1) 0f else d / (m - 1f)
                val t = if (w % 2 == 1) 1f - t0 else t0
                DayPos(day.index, w, d, (a + (b - a) * t) / PAGE_W, (y + (d - (m - 1) / 2f) * sl) / PAGE_H)
            }
        }
    }

    /** Marker radius in page units: 14, shrunk so neighbours along a row and rows below never touch. */
    fun markerRadius(programme: Programme): Float {
        val n = programme.weeks.size
        val m = programme.weeks.maxOfOrNull { it.days.size } ?: return MAX_MARKER_RADIUS
        val step = if (m <= 1) Float.MAX_VALUE else (right(0, n) - left(0, n)) / (m - 1)
        val rows = if (n <= 1) Float.MAX_VALUE else (gap(n) - slope(n, m) * (m - 1)) / 2.4f
        return minOf(MAX_MARKER_RADIUS, step * 0.42f, rows)
    }

    /** The first day not in [done]; the last day when all are done; null for no days. Where the rider stands. */
    fun firstOpen(programme: Programme, done: Set<Int>): Int? {
        val days = programme.days
        return days.firstOrNull { it.index !in done }?.index ?: days.lastOrNull()?.index
    }

    fun dayState(done: Boolean, rest: Boolean): DayState = if (done) DayState.Done else if (rest) DayState.Rest else DayState.NotDone

    /**
     * The day whose centre is nearest a tap, within [maxPx], measured in pixels on a [widthPx] x [heightPx] map
     * (so the reach is the same on every axis and screen).
     */
    fun nearest(positions: List<DayPos>, xPx: Float, yPx: Float, widthPx: Float, heightPx: Float, maxPx: Float): DayPos? {
        fun d(p: DayPos) = hypot(p.x * widthPx - xPx, p.y * heightPx - yPx)
        return positions.minByOrNull { d(it) }?.takeIf { d(it) <= maxPx }
    }

    /** Distance from each day to its nearest neighbour in px, used to keep 48dp touch nodes from swamping each other. */
    fun neighbourPx(positions: List<DayPos>, widthPx: Float, heightPx: Float): List<Float> = positions.map { p ->
        positions.filter { it !== p }.minOfOrNull { hypot((it.x - p.x) * widthPx, (it.y - p.y) * heightPx) } ?: Float.MAX_VALUE
    }

    /**
     * Spoken state of a day: "Done" etc., with "Today, " on the rider's day and "Selected, " in front when selected.
     * Selection lives in text, not in a selected/checked flag, so a Button is not announced as a toggle.
     */
    fun stateText(base: String, today: Boolean, selected: Boolean, todayFormat: String, selectedFormat: String): String {
        val t = if (today) String.format(todayFormat, base) else base
        return if (selected) String.format(selectedFormat, t) else t
    }
}
