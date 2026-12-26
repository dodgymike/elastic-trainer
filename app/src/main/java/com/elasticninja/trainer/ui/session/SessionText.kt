package com.elasticninja.trainer.ui.session

import com.elasticninja.trainer.model.ExerciseLog
import java.util.Locale
import kotlin.math.roundToInt

/** Pure formatting and rules for the session runner, unit-tested on the JVM. */
object SessionText {
    const val REP_STEP = 0.5
    const val REP_MIN = 1.0
    const val REP_MAX = 10.0
    const val REST_STEP = 5
    const val REST_MIN = 5
    const val REST_MAX = 300

    /** Elapsed time, rounded down: "04:07", or "1:02:03" past an hour. */
    fun elapsed(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    /** Time left, rounded up so "0:01" shows until the very end: "0:23", "1:05". */
    fun countdown(ms: Long): String {
        val total = (ms.coerceAtLeast(0) + 999) / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }

    /** Whole seconds left, rounded up (for the "Get ready" count). */
    fun secondsLeft(ms: Long): Long = (ms.coerceAtLeast(0) + 999) / 1000

    fun repPace(seconds: Double, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "%.1f s/rep", seconds)

    fun rest(seconds: Int): String = "$seconds s"

    fun stepRep(current: Double, delta: Int): Double {
        val snapped = (current / REP_STEP).roundToInt() * REP_STEP
        return (snapped + delta * REP_STEP).coerceIn(REP_MIN, REP_MAX)
    }

    fun stepRest(current: Int, delta: Int): Int {
        val snapped = (current.toDouble() / REST_STEP).roundToInt() * REST_STEP
        return (snapped + delta * REST_STEP).coerceIn(REST_MIN, REST_MAX)
    }

    /** A session counts as completed when every exercise was done, none skipped. */
    fun completed(logs: List<ExerciseLog>): Boolean = logs.isNotEmpty() && logs.none { it.skipped }

    /** Ending early is only worth recording if the person finished at least one set. */
    fun worthRecordingEarly(logs: List<ExerciseLog>): Boolean = logs.any { it.setsCompleted > 0 }

    data class Summary(val totalTime: String, val exercisesCompleted: Int, val exercisesTotal: Int, val reps: Int)

    fun summary(logs: List<ExerciseLog>, activeMs: Long, planSize: Int): Summary = Summary(
        totalTime = elapsed(activeMs),
        exercisesCompleted = logs.count { it.setsCompleted > 0 && !it.skipped },
        exercisesTotal = planSize,
        reps = logs.sumOf { it.repsCompleted },
    )
}
