package com.elasticninja.trainer.engine

/** What the timer runs for one exercise dose: fixed steps, a count-up test with a cap, or counted reps. */
sealed interface TimerPlan {
    data class Steps(val steps: List<Step>) : TimerPlan
    /** [testKey] is the page's TEST key ("tw", "tb", "tc") the result is saved under; null if none. */
    data class CountUp(val maxSeconds: Int, val testKey: String? = null) : TimerPlan {
        init { require(maxSeconds > 0) { "maxSeconds must be positive" } }
    }
    /** A rep dose such as "3 × 10" or "2 × 8 each leg"; runs on SessionEngine's rep counting. */
    data class Reps(val sets: Int, val reps: Int, val perSide: Boolean) : TimerPlan
}

/** What a step is for, so callers never have to match on label text. */
enum class StepKind(val isWork: Boolean) { GET_READY(false), WORK(true), SWITCH(false), REST(false), EASY(false) }

/** One timer step; [isWork] true for work, false for get-ready, rest, switch or easy. */
data class Step(
    val label: String,
    val seconds: Int,
    val isWork: Boolean,
    val kind: StepKind = if (isWork) StepKind.WORK else StepKind.REST,
) {
    init { require(kind.isWork == isWork) { "Step kind $kind does not match isWork=$isWork" } }
}
