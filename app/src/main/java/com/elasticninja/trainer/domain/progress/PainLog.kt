package com.elasticninja.trainer.domain.progress

import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.domain.safety.DayAdvice

/** The designer page's per-day pain log (painNote and the "log" fields), ported as-is. Pure. */
object PainLog {
    val SCORES: IntRange = 0..10
    /** The page's maxlength on the notes field. */
    const val MAX_NOTE_CHARS = 1000

    /** The scores and their previous-day values, in [com.elasticninja.trainer.data.PainAdvice.advise] order. */
    data class AdviceInputs(val area1Today: Int?, val area1Prev: Int?, val area2Today: Int?, val area2Prev: Int?)

    /** The stored entry with out-of-range scores read as not logged; null when nothing is logged. */
    fun entry(state: ProgressState, dayIndex: Int): PainEntry? = state.pain[dayIndex]?.let(::clean)?.takeUnless(::isEmpty)

    /** Stores [entry] for the day: scores outside 0-10 become null, the note is capped; an empty entry is removed. */
    fun setPain(state: ProgressState, dayIndex: Int, entry: PainEntry): ProgressState {
        val e = clean(entry)
        return state.copy(pain = if (isEmpty(e)) state.pain - dayIndex else state.pain + (dayIndex to e))
    }

    /** The page compares with the immediately previous programme day only (index - 1), not the last logged day. */
    fun previous(state: ProgressState, dayIndex: Int): PainEntry? = if (dayIndex <= 0) null else entry(state, dayIndex - 1)

    fun adviceInputs(state: ProgressState, dayIndex: Int): AdviceInputs {
        val now = entry(state, dayIndex)
        val prev = previous(state, dayIndex)
        return AdviceInputs(now?.area1, prev?.area1, now?.area2, prev?.area2)
    }

    /** The day's advice banner; [genericStop] is used when [copy] is missing and a score is above 5. */
    fun adviceFor(state: ProgressState, dayIndex: Int, copy: PainCopy?, genericStop: String): DayAdvice {
        val i = adviceInputs(state, dayIndex)
        return DayAdvice.of(copy, genericStop, i.area1Today, i.area1Prev, i.area2Today, i.area2Prev)
    }

    private fun score(v: Int?): Int? = v?.takeIf { it in SCORES }

    private fun clean(e: PainEntry) = PainEntry(score(e.area1), score(e.area2), e.note.take(MAX_NOTE_CHARS))

    private fun isEmpty(e: PainEntry) = e.area1 == null && e.area2 == null && e.note.isEmpty()
}
