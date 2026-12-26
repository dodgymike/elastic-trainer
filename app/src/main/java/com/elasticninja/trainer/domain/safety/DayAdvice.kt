package com.elasticninja.trainer.domain.safety

import com.elasticninja.trainer.data.PainAdvice
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.data.PainCopy

/** Screens hide the advice area for both [NotLogged] and an empty [Lines], as the page does. */
sealed interface DayAdvice {
    /** No score for today or the previous programme day. */
    data object NotLogged : DayAdvice
    /** [lines] is empty when the scores are low. */
    data class Lines(val lines: List<PainAdviceLine>) : DayAdvice

    companion object {
        /**
         * Scores are 0-10 or null; "previous" is the previous programme day, null for the first.
         * With no usable [copy] (null or not two areas) a score above 5 still gives [genericStop].
         */
        fun of(
            copy: PainCopy?, genericStop: String,
            area1Today: Int?, area1Prev: Int?, area2Today: Int?, area2Prev: Int?,
        ): DayAdvice {
            val scores = listOf(area1Today, area1Prev, area2Today, area2Prev)
            if (scores.all { it == null }) return NotLogged
            if (copy != null && copy.areas.size == 2) {
                return Lines(PainAdvice.advise(copy, area1Today, area1Prev, area2Today, area2Prev))
            }
            val worst = scores.filterNotNull().max()
            return Lines(if (worst > 5) listOf(PainAdviceLine("", worst, true, "", genericStop)) else emptyList())
        }
    }
}
