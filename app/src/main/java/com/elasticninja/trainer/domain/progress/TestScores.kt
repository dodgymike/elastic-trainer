package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Programme
import java.math.BigDecimal
import kotlin.math.floor

/** One row of the results table. Scores are the stored text ("" = blank); [change] is "" when it cannot be computed. */
data class ScoreRow(
    val key: String,
    val name: String,
    val area: String,
    val unit: String,
    val start: String,
    val halfway: String,
    val finish: String,
    val change: String,
)

/** The designer page's test-score rules, ported as-is (D11). Pure. */
object TestScores {
    const val START = 0
    const val HALFWAY = 1
    const val FINISH = 2
    const val COLUMNS = 3

    fun score(state: ProgressState, resultKey: String, column: Int): String =
        state.tests[resultKey]?.getOrNull(column).orEmpty()

    /** Typing in the table: stores the raw text in one column (blank allowed); no tick. */
    fun setScore(state: ProgressState, resultKey: String, column: Int, value: String): ProgressState {
        if (column !in 0 until COLUMNS) return state
        val row = state.tests[resultKey].orEmpty().let { r -> List(COLUMNS) { r.getOrNull(it).orEmpty() } }
        return state.copy(tests = state.tests + (resultKey to row.toMutableList().also { it[column] = value }))
    }

    /** The results column for [day]: its week's entry in testColumns, or null (e.g. a week with no test). */
    fun columnFor(programme: Programme, day: Day): Int? {
        val week = programme.weeks.indexOfFirst { w -> w.days.any { it.index == day.index } }
        return if (week < 0) null else programme.testColumns[week]?.takeIf { it in 0 until COLUMNS }
    }

    /**
     * "Save N sec" in the count-up timer: writes floor([seconds]) into the day's week column, then ticks the
     * first item on the day that feeds [resultKey]. In a week without a column the score is dropped but the tick
     * still happens, as on the page.
     */
    fun recordTestScore(state: ProgressState, programme: Programme, day: Day, resultKey: String, seconds: Double, position: Int? = null): ProgressState {
        val column = columnFor(programme, day)
        val scored = if (column == null) state else setScore(state, resultKey, column, floor(seconds).toLong().toString())
        val tickAt = position?.takeIf { it in day.items.indices && day.items[it].resultKey == resultKey }
            ?: day.items.indexOfFirst { it.resultKey == resultKey }
        return if (tickAt < 0) scored else DayProgress.setTick(scored, day, tickAt, true)
    }

    /**
     * The page's Change: finish (or halfway when finish is blank) minus start, rounded to 2 decimals, with "+" when
     * positive. Unitless (the unit sits in the row header). "" when start is blank or both later columns are.
     */
    fun change(scores: List<String>): String {
        val a = jsNumber(scores.getOrNull(START))
        val later = listOf(jsNumber(scores.getOrNull(FINISH)), jsNumber(scores.getOrNull(HALFWAY))).firstOrNull { !it.isNaN() }
        if (a.isNaN() || later == null) return ""
        val g = jsRound((later - a) * 100) / 100
        return (if (g > 0) "+" else "") + jsString(g)
    }

    fun scoreTable(programme: Programme, state: ProgressState): List<ScoreRow> = programme.tests.map { t ->
        val s = state.tests[t.key].orEmpty()
        ScoreRow(t.key, t.name, t.area, t.unit, score(state, t.key, START), score(state, t.key, HALFWAY),
            score(state, t.key, FINISH), change(s))
    }

    private val NUMBER = Regex("""^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$""")

    /** JS `v===''||v==null?NaN:+v` for decimal text: blank-but-whitespace is 0 and junk is NaN, as in JS. */
    internal fun jsNumber(v: String?): Double {
        if (v.isNullOrEmpty()) return Double.NaN
        val t = v.trim()
        return when {
            t.isEmpty() -> 0.0
            t == "Infinity" || t == "+Infinity" -> Double.POSITIVE_INFINITY
            t == "-Infinity" -> Double.NEGATIVE_INFINITY
            NUMBER.matches(t) -> t.toDouble()
            else -> Double.NaN
        }
    }

    /** JS Math.round: nearest integer, halves towards +infinity. */
    private fun jsRound(x: Double): Double {
        if (x.isNaN() || x.isInfinite()) return x
        val f = floor(x)
        return if (x - f >= 0.5) f + 1 else f
    }

    /** JS number-to-text for the values Change produces: "3" not "3.0", "0" for -0. */
    private fun jsString(g: Double): String = when {
        g.isNaN() -> "NaN"
        g.isInfinite() -> if (g > 0) "Infinity" else "-Infinity"
        g == 0.0 -> "0"
        else -> BigDecimal(g.toString()).stripTrailingZeros().toPlainString()
    }
}
