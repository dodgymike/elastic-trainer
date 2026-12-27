package com.elasticninja.trainer.engine

/** Port of the designer page's plan(): turns a dose such as "3 × 30 sec each" into timer steps. */
object DosePlanner {
    /** Test exercises from the page's TEST map; they count up instead of down. */
    val TEST_KEYS: Set<String> = setOf("tw", "tb", "tc")

    /** The page's rest between timed sets. */
    const val REST_SECONDS = 20

    private val DOSE = Regex("""^(?:Up to )?(?:(\d+) × )?(\d+) (sec|min)""")
    private val EASY = Regex(""", (\d+) (sec|min) easy""")
    private val REPS = Regex("""^(\d+) × (\d+)( each\b)?""")

    /**
     * Null for rest/pack, "1 try" outside the test keys, an overflowing duration and anything else unparsable.
     * Rep doses ("3 × 10", "2 × 8 each leg") give [TimerPlan.Reps] for SessionEngine's rep counting.
     * [restSeconds] is the rest between timed sets (the page uses 20 s; the post-run routine its own).
     */
    fun plan(exerciseKey: String, dose: String, testKeys: Set<String> = TEST_KEYS, restSeconds: Int = REST_SECONDS): TimerPlan? {
        if (exerciseKey in testKeys) return TimerPlan.CountUp(if (exerciseKey == "tb") 60 else 120, exerciseKey)
        if (exerciseKey == "pack" || exerciseKey == "rest") return null
        val m = DOSE.find(dose) ?: return REPS.find(dose)?.let {
            TimerPlan.Reps(count(it.groupValues[1]), count(it.groupValues[2]), perSide = it.groupValues[3].isNotEmpty())
        }
        val n = count(m.groupValues[1])
        val s = seconds(m.groupValues[2], m.groupValues[3]) ?: return null
        val easy = EASY.find(dose)?.let { seconds(it.groupValues[1], it.groupValues[2]) ?: return null }
        val twoSides = "each" in dose
        val out = mutableListOf<Step>()
        if (n > 1) out += Step("Get ready", 5, false, StepKind.GET_READY)
        for (i in 1..n) {
            val of = if (n > 1) " $i of $n" else ""
            if (easy != null) {
                out += Step("Hard$of", s, true)
                out += Step("Easy$of", easy, false, StepKind.EASY)
                continue
            }
            if (twoSides) {
                out += Step("Set$of, first side", s, true)
                out += Step("Switch sides", 8, false, StepKind.SWITCH)
                out += Step("Set$of, second side", s, true)
            } else {
                out += Step(if (n > 1) "Set$of" else "Go", s, true)
            }
            if (i < n) out += Step("Rest", restSeconds, false, StepKind.REST)
        }
        return TimerPlan.Steps(out)
    }

    /** Like the page's `+(m[1]||1)`, but a zero or unparsable count also means 1. */
    private fun count(s: String): Int = s.toIntOrNull()?.takeIf { it > 0 } ?: 1

    /** Null when the number does not fit in an Int of seconds, so the whole dose has no timer. */
    private fun seconds(n: String, unit: String): Int? {
        val per = if (unit == "min") 60 else 1
        return n.toIntOrNull()?.takeIf { it <= Int.MAX_VALUE / per }?.times(per)
    }
}
