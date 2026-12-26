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

    /** The stored entry, cleaned as in [clean]; null when nothing is logged. */
    fun entry(state: ProgressState, dayIndex: Int): PainEntry? = state.pain[dayIndex]?.let(::clean)?.takeUnless(::isEmpty)

    /** Stores [entry] for the day, cleaned as in [clean]; an empty entry is removed. */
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

    /** The day's advice; [genericStop] and [genericHeading] are used when [copy] is missing and a score is above 5. */
    fun adviceFor(
        state: ProgressState, dayIndex: Int, copy: PainCopy?, genericStop: String,
        genericHeading: (area: Int, score: Int) -> String = { _, _ -> "" },
    ): DayAdvice {
        val i = adviceInputs(state, dayIndex)
        return DayAdvice.of(copy, genericStop, i.area1Today, i.area1Prev, i.area2Today, i.area2Prev, genericHeading)
    }

    /** Negative scores read as not logged, scores above 10 as 10; the note is capped at [MAX_NOTE_CHARS]. */
    internal fun clean(e: PainEntry) = PainEntry(score(e.area1), score(e.area2), capNote(e.note))

    internal fun isEmpty(e: PainEntry) = e.area1 == null && e.area2 == null && e.note.isEmpty()

    /** Cleans every entry and drops empty ones and days not in [days] (stored progress after a programme change). */
    internal fun cleanAll(pain: Map<Int, PainEntry>, days: Set<Int>): Map<Int, PainEntry> =
        pain.filterKeys { it in days }.mapValues { clean(it.value) }.filterValues { !isEmpty(it) }

    /** Caps at [MAX_NOTE_CHARS] UTF-16 units without splitting a surrogate pair. */
    fun capNote(note: String): String {
        if (note.length <= MAX_NOTE_CHARS) return note
        val cut = note.take(MAX_NOTE_CHARS)
        return if (cut.last().isHighSurrogate()) cut.dropLast(1) else cut
    }

    private fun score(v: Int?): Int? = v?.takeIf { it >= 0 }?.coerceAtMost(SCORES.last)
}
