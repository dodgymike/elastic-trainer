package com.elasticninja.trainer.ui.session

import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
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

    /** "Side plank · Left side" for a split per-side item, else just the name. */
    fun exerciseLabel(item: PlanItem): String =
        SpeechScript.sideLabel(item.side)?.let { "${item.exercise.name} · $it" } ?: item.exercise.name

    /** "Set 2 of 3", plus " · each side" only for a perSide exercise that was not split. */
    fun setLine(item: PlanItem, setNumber: Int, totalSets: Int): String {
        val each = if (item.exercise.perSide && item.side == null) " · each side" else ""
        return "Set $setNumber of $totalSets$each"
    }

    data class UpNext(val item: PlanItem, val heading: String, val setNumber: Int)

    /** What comes after this REST. During REST, item/setNumber are the set that just finished. */
    fun upNext(s: EngineState): UpNext? {
        if (s.phase != Phase.REST) return null
        val item = s.item ?: return null
        if (s.setNumber < s.totalSets) return UpNext(item, "Up next: ${exerciseLabel(item)}", s.setNumber + 1)
        val next = s.nextItem ?: return null
        val switch = item.side != null && next.side != null && next.side != item.side &&
            next.exercise.id == item.exercise.id
        return UpNext(next, (if (switch) "Switch sides: " else "Up next: ") + exerciseLabel(next), 1)
    }

    /** The item the rep-pace stepper changes; [upcoming] when it is the next item, not the current one. */
    data class PaceTarget(val item: PlanItem, val upcoming: Boolean)

    /** In the REST before a different item, pace applies to that next item (the engine does the same). */
    fun paceTarget(s: EngineState): PaceTarget? {
        val item = s.item ?: return null
        val next = s.nextItem
        return if (s.phase == Phase.REST && s.setNumber >= s.totalSets && next != null) PaceTarget(next, upcoming = true)
        else PaceTarget(item, upcoming = false)
    }

    /** Small line under "Rep pace" naming the exercise it affects, when that is not the current one. */
    fun paceFor(target: PaceTarget): String? = if (target.upcoming) "For ${exerciseLabel(target.item)}" else null
}
