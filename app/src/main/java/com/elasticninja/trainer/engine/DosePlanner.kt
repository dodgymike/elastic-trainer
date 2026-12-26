package com.elasticninja.trainer.engine

/** Port of the designer page's plan(): turns a dose such as "3 × 30 sec each" into timer steps. */
object DosePlanner {
    /** Test exercises from the page's TEST map; they count up instead of down. */
    val TEST_KEYS: Set<String> = setOf("tw", "tb", "tc")

    private val DOSE = Regex("""^(?:Up to )?(?:(\d+) × )?(\d+) (sec|min)""")
    private val EASY = Regex(""", (\d+) (sec|min) easy""")

    /** Null for rest/pack and rep doses ("3 × 10", "1 try"); those stay with SessionEngine. */
    fun plan(exerciseKey: String, dose: String, testKeys: Set<String> = TEST_KEYS): TimerPlan? {
        if (exerciseKey in testKeys) return TimerPlan.CountUp(if (exerciseKey == "tb") 60 else 120)
        if (exerciseKey == "pack" || exerciseKey == "rest") return null
        val m = DOSE.find(dose) ?: return null
        val n = m.groupValues[1].ifEmpty { "1" }.toInt()
        val s = seconds(m.groupValues[2], m.groupValues[3])
        val easy = EASY.find(dose)
        val twoSides = "each" in dose
        val out = mutableListOf<Step>()
        if (n > 1) out += Step("Get ready", 5, false)
        for (i in 1..n) {
            val of = if (n > 1) " $i of $n" else ""
            if (easy != null) {
                out += Step("Hard$of", s, true)
                out += Step("Easy$of", seconds(easy.groupValues[1], easy.groupValues[2]), false)
                continue
            }
            if (twoSides) {
                out += Step("Set$of, first side", s, true)
                out += Step("Switch sides", 8, false)
                out += Step("Set$of, second side", s, true)
            } else {
                out += Step(if (n > 1) "Set$of" else "Go", s, true)
            }
            if (i < n) out += Step("Rest", 20, false)
        }
        return TimerPlan.Steps(out)
    }

    private fun seconds(n: String, unit: String) = n.toInt() * (if (unit == "min") 60 else 1)
}
