package com.elasticninja.trainer.domain.safety

import com.elasticninja.trainer.data.PainAdvice
import com.elasticninja.trainer.data.PainAdviceLine
import com.elasticninja.trainer.data.PainCopy

sealed interface DayAdvice {
    /** No score for today or the previous programme day. */
    data object NotLogged : DayAdvice
    /** [lines] may be empty when the scores are low. */
    data class Lines(val lines: List<PainAdviceLine>) : DayAdvice

    companion object {
        /** Scores are 0-10 or null; "previous" is the previous programme day, null for the first. */
        fun of(copy: PainCopy, area1Today: Int?, area1Prev: Int?, area2Today: Int?, area2Prev: Int?): DayAdvice =
            if (area1Today == null && area2Today == null && area1Prev == null && area2Prev == null) NotLogged
            else Lines(PainAdvice.advise(copy, area1Today, area1Prev, area2Today, area2Prev))
    }
}
