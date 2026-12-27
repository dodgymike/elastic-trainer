package com.elasticninja.trainer.timer

import com.elasticninja.trainer.R
import com.elasticninja.trainer.engine.StepKind

/**
 * Notification text as pure functions over string resources, so it is unit-tested. [str] is
 * `Context.getString(id, *args)`. The public (lock-screen) line never uses free-text labels.
 */
object NotificationText {

    /** "Work 2 of 4 · 0:17 left", "Rest · 0:12 left", "Work 1 of 3 · rep 4 of 10": from StepKind and counts only. */
    fun publicLine(s: TimerSnapshot?, str: (Int, Array<out Any>) -> String): String = when {
        s == null -> ""
        s.countUp -> countUp(s, str)
        s.finished -> str(R.string.timer_done, emptyArray())
        else -> {
            val kind = str(kindRes(s.stepKind ?: if (s.isWork) StepKind.WORK else StepKind.REST), emptyArray())
            val step = if (s.isWork && s.totalSets > 1 && s.setNumber > 0) {
                str(R.string.timer_n_of_m, arrayOf(kind, s.setNumber, s.totalSets))
            } else kind
            val text = if (s.isWork && s.targetReps > 0) {
                str(R.string.timer_rep_n_of_m, arrayOf(step, s.rep, s.targetReps))
            } else str(R.string.timer_step_left, arrayOf(step, clock(s.stepSecondsLeft)))
            stopped(text, s, str)
        }
    }

    /** The private line may show the step's label ("Set 2 of 4") because only the unlocked shade shows it. */
    fun privateLine(s: TimerSnapshot?, str: (Int, Array<out Any>) -> String): String = when {
        s == null -> ""
        s.countUp -> countUp(s, str)
        s.finished -> str(R.string.timer_done, emptyArray())
        s.isWork && s.targetReps > 0 -> stopped(
            str(R.string.timer_rep_n_of_m, arrayOf(s.stepLabel.orEmpty(), s.rep, s.targetReps)), s, str,
        )
        else -> stopped(str(R.string.timer_step_left, arrayOf(s.stepLabel.orEmpty(), clock(s.stepSecondsLeft))), s, str)
    }

    fun kindRes(kind: StepKind): Int = when (kind) {
        StepKind.GET_READY -> R.string.timer_kind_get_ready
        StepKind.WORK -> R.string.timer_kind_work
        StepKind.SWITCH -> R.string.timer_kind_switch
        StepKind.REST -> R.string.timer_kind_rest
        StepKind.EASY -> R.string.timer_kind_easy
    }

    private fun countUp(s: TimerSnapshot, str: (Int, Array<out Any>) -> String): String =
        if (s.finished) str(R.string.timer_times_up, emptyArray())
        else stopped(str(R.string.timer_counted, arrayOf(s.countedSeconds)), s, str)

    private fun stopped(text: String, s: TimerSnapshot, str: (Int, Array<out Any>) -> String) =
        if (s.running) text else str(R.string.timer_stopped_suffix, arrayOf(text))

    fun clock(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)
}
