package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.model.ExerciseKind

/** A line to speak; [flush] drops anything still queued so counts never lag behind. */
data class Utterance(val text: String, val flush: Boolean)

/** Pure mapping from engine events to spoken words. No Android, so it is unit-tested. */
object SpeechScript {

    fun forEvent(event: EngineEvent): Utterance? = when (event) {
        is EngineEvent.Rep -> Utterance(event.rep.toString(), flush = true)
        is EngineEvent.Countdown ->
            if (event.secondsLeft in 1..3) Utterance(event.secondsLeft.toString(), flush = true) else null
        is EngineEvent.PhaseStarted -> phaseStarted(event)
        EngineEvent.Finished -> Utterance("Session complete. Great work.", flush = false)
    }

    private fun phaseStarted(e: EngineEvent.PhaseStarted): Utterance? = when (e.phase) {
        Phase.READY -> Utterance(
            e.item?.let { "Get ready. ${it.exercise.name}." } ?: "Get ready.",
            flush = true,
        )
        Phase.WORK -> e.item?.let { Utterance(workLine(it, e.setNumber), flush = false) }
        Phase.REST -> Utterance("Rest.", flush = false)
        Phase.DONE -> null // Finished carries the closing line.
    }

    /** "Left side" / "Right side" for a split per-side item; null when the item has no side. */
    fun sideLabel(side: String?): String? = side?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { it.lowercase().replaceFirstChar(Char::titlecase) + " side" }

    internal fun workLine(item: PlanItem, setNumber: Int): String {
        val target = target(item)
        val name = sideLabel(item.side)?.let { "${item.exercise.name}. $it" } ?: item.exercise.name
        return when {
            setNumber <= 1 && item.sets <= 1 -> "$name. $target"
            setNumber <= 1 -> "$name. Set 1 of ${item.sets}. $target"
            setNumber >= item.sets -> "Last set. $target"
            else -> "Set $setNumber of ${item.sets}. $target"
        }
    }

    private fun target(item: PlanItem): String {
        // A split item is already one side, so "each side" only applies to unsplit perSide items.
        val side = if (item.exercise.perSide && item.side == null) " each side" else ""
        return when (item.exercise.kind) {
            ExerciseKind.REPS -> "${item.reps} ${if (item.reps == 1) "rep" else "reps"}$side."
            ExerciseKind.HOLD -> "Hold for ${seconds(item.holdSeconds)}$side."
        }
    }

    private fun seconds(s: Int): String = when {
        s >= 60 && s % 60 == 0 -> if (s == 60) "1 minute" else "${s / 60} minutes"
        s == 1 -> "1 second"
        else -> "$s seconds"
    }
}
