package com.elasticninja.trainer.engine

/** What the timer runs for one exercise dose: fixed steps, or a count-up test with a cap. */
sealed interface TimerPlan {
    data class Steps(val steps: List<Step>) : TimerPlan
    data class CountUp(val maxSeconds: Int) : TimerPlan
}

/** One timer step; [isWork] true for work, false for get-ready, rest, switch or easy. */
data class Step(val label: String, val seconds: Int, val isWork: Boolean)
