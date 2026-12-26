package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.model.ExerciseKind

/** A line to speak; [flush] drops anything still queued so counts never lag behind. */
data class Utterance(val text: String, val flush: Boolean)

/** Pure mapping from engine events to spoken words. No Android, so it is unit-tested. */
object SpeechScript {

    /**
     * Stateless line for one event. [EngineEvent.Finished] is null: the ViewModel speaks the
     * summary's line so the voice matches the screen. See [SpeechCues] for the announce-ahead flow.
     * [phase] is the phase a Countdown belongs to: only a HOLD work countdown flushes.
     */
    fun forEvent(event: EngineEvent, phase: Phase = Phase.WORK): Utterance? = when (event) {
        // Rep 1 queues behind "Go." instead of cutting it off.
        is EngineEvent.Rep -> Utterance(event.rep.toString(), flush = event.rep != 1)
        is EngineEvent.Countdown ->
            // READY/REST countdowns queue so they never cut off the ready/rest announcement.
            if (event.secondsLeft in 1..3) Utterance(event.secondsLeft.toString(), flush = phase == Phase.WORK) else null
        is EngineEvent.PhaseStarted -> phaseStarted(event)
        EngineEvent.Finished -> null
    }

    private fun phaseStarted(e: EngineEvent.PhaseStarted): Utterance? = when (e.phase) {
        Phase.READY -> Utterance(e.item?.let(::readyLine) ?: "Get ready.", flush = true)
        Phase.WORK -> e.item?.let { Utterance(if (it.stepKind != null) stepLine(it) else workLine(it, e.setNumber), flush = true) }
        Phase.REST -> Utterance(e.item?.takeIf { it.restLabel != null }?.let { stepRestLine(it, null) } ?: "Rest.", flush = false)
        Phase.DONE -> null
    }

    /** "Left side" / "Right side" for a split per-side item; null when the item has no side. */
    fun sideLabel(side: String?): String? = side?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { it.lowercase().replaceFirstChar(Char::titlecase) + " side" }

    /** The full first-set announcement, spoken during READY's countdown. */
    fun readyLine(item: PlanItem): String = "Get ready. ${workLine(item, 1)}"

    /** Short cue at the start of a set that was already announced. */
    fun goLine(item: PlanItem): String = when {
        item.stepKind?.isWork == false -> stepLine(item)
        item.stepKind != null -> "Go."  // a compiled step may be an interval, not a hold
        item.exercise.kind == ExerciseKind.HOLD -> "Hold."
        else -> "Go."
    }

    /** A whole-day run's get-ready before each exercise (D22). */
    fun nextExerciseLine(name: String, first: Boolean): String =
        "${if (first) "First" else "Next"}: ${name.trim().ifEmpty { "exercise" }}. Get ready."

    /** After Skip in a whole-day run, while it is running. */
    fun skippedNextLine(name: String): String = "Skipped. Next: ${name.trim().ifEmpty { "exercise" }}."

    /** Spoken when the run's closing cue plays in the timer service. */
    const val DONE_LINE = "Done."

    /** A compiled timer step: non-work steps say their kind ("Get ready.", "Easy 1 of 3."); work names the exercise. */
    fun stepLine(item: PlanItem): String {
        val label = item.label?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            item.stepKind?.isWork == false -> "${label ?: kindWord(item.stepKind)}."
            label == null -> "${item.exercise.name}."
            else -> "${item.exercise.name}. $label."
        }
    }

    /** The compiled rest after [item]: "Switch sides." or "Easy …" as such; only a real Rest names what is next. */
    fun stepRestLine(item: PlanItem, next: PlanItem?): String {
        val kind = item.restKind ?: StepKind.REST
        val label = item.restLabel?.trim()?.takeIf { it.isNotEmpty() }
        if (kind != StepKind.REST) return "${label ?: kindWord(kind)}."
        val nextLabel = next?.label?.trim()?.takeIf { it.isNotEmpty() && next.stepKind?.isWork != false }
        return nextLabel?.let { "Rest. Next: ${it.replaceFirstChar(Char::lowercase)}." } ?: "Rest."
    }

    private fun kindWord(kind: StepKind?): String = when (kind) {
        StepKind.GET_READY -> "Get ready"
        StepKind.SWITCH -> "Switch sides"
        StepKind.EASY -> "Easy"
        StepKind.REST, null -> "Rest"
        StepKind.WORK -> "Go"
    }

    /** Spoken at REST start: what comes next, so it is not cut off by the first rep. */
    fun restLine(next: PlanItem, setNumber: Int, switchSides: Boolean): String {
        if (switchSides) return "Rest. Switch sides."
        val target = targetPhrase(next).replaceFirstChar(Char::lowercase)
        return when {
            setNumber <= 1 -> {
                val side = sideLabel(next.side)?.let { ", ${it.lowercase()}" }.orEmpty()
                "Rest. Next: ${next.exercise.name}$side, $target."
            }
            setNumber >= next.sets -> "Rest. Next: last set, $target."
            else -> "Rest. Next: set $setNumber of ${next.sets}, $target."
        }
    }

    internal fun workLine(item: PlanItem, setNumber: Int): String {
        val target = "${targetPhrase(item)}."
        val name = sideLabel(item.side)?.let { "${item.exercise.name}. $it" } ?: item.exercise.name
        return when {
            setNumber <= 1 && item.sets <= 1 -> "$name. $target"
            setNumber <= 1 -> "$name. Set 1 of ${item.sets}. $target"
            setNumber >= item.sets -> "Last set. $target"
            else -> "Set $setNumber of ${item.sets}. $target"
        }
    }

    private fun targetPhrase(item: PlanItem): String {
        // A split item is already one side, so "each side" only applies to unsplit perSide items.
        val side = if (item.exercise.perSide && item.side == null) " each side" else ""
        return when (item.exercise.kind) {
            ExerciseKind.REPS -> "${item.reps} ${if (item.reps == 1) "rep" else "reps"}$side"
            ExerciseKind.HOLD -> "Hold for ${seconds(item.holdSeconds)}$side"
        }
    }

    private fun seconds(s: Int): String = when {
        s >= 60 && s % 60 == 0 -> if (s == 60) "1 minute" else "${s / 60} minutes"
        s == 1 -> "1 second"
        else -> "$s seconds"
    }
}

/**
 * Announces each set ahead of time (at READY or REST start) and then says only "Go."/"Hold." when
 * it starts. Remembers which (item, set) was announced; anything else (zero rest, "previous")
 * gets the full line. Pure: [state] is the engine state after [events].
 */
class SpeechCues {
    private var announced: Pair<Int, Int>? = null
    // Phase in force before the next batch; a Countdown belongs to the latest PhaseStarted before it.
    private var current: Phase = Phase.READY

    fun utterances(events: List<EngineEvent>, state: EngineState): List<Utterance> {
        val phaseAt = HashMap<EngineEvent, Phase>()
        for (event in events) {
            if (event is EngineEvent.PhaseStarted) current = event.phase
            if (event is EngineEvent.Countdown) phaseAt[event] = current
        }
        val out = SpeechBatch.latestOnly(events).mapNotNull { event ->
            if (event is EngineEvent.PhaseStarted && event.phase == state.phase) phase(event, state)
            else SpeechScript.forEvent(event, phaseAt[event] ?: state.phase)
        }
        current = state.phase
        return out
    }

    private fun phase(e: EngineEvent.PhaseStarted, s: EngineState): Utterance? = when (e.phase) {
        Phase.READY -> {
            announced = s.itemIndex to 1
            SpeechScript.forEvent(e)
        }
        Phase.REST -> {
            val item = s.item
            val sameItem = s.setNumber < s.totalSets
            val next = if (sameItem) item else s.nextItem
            if (item?.restLabel != null) {
                // A compiled rest: only "Rest. Next: …" announces the next step ahead.
                val line = SpeechScript.stepRestLine(item, s.nextItem)
                announced = if (line.startsWith("Rest. Next:")) s.itemIndex + 1 to 1 else null
                Utterance(line, flush = false)
            } else if (item == null || next == null) {
                announced = null
                SpeechScript.forEvent(e)
            } else {
                val set = if (sameItem) s.setNumber + 1 else 1
                announced = (if (sameItem) s.itemIndex else s.itemIndex + 1) to set
                val switch = !sameItem && item.side != null && next.side != null && next.side != item.side &&
                    next.exercise.id == item.exercise.id
                Utterance(SpeechScript.restLine(next, set, switch), flush = false)
            }
        }
        Phase.WORK -> {
            val item = s.item
            val wasAnnounced = announced == (s.itemIndex to s.setNumber)
            announced = null
            when {
                item == null -> null
                wasAnnounced -> Utterance(SpeechScript.goLine(item), flush = false)
                else -> SpeechScript.forEvent(e)
            }
        }
        Phase.DONE -> {
            announced = null
            null
        }
    }
}
