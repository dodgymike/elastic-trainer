package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme

/** Frames for [key] in [mode] (gym falls back to home), or null so the caller can hide the diagram slot. */
fun diagramFor(poses: HandoverPoses?, key: String?, mode: Mode): List<PoseFrame>? {
    if (poses == null || key.isNullOrBlank()) return null
    return poses.forExercise(key, gym = mode == Mode.GYM)?.takeIf { it.isNotEmpty() }
}

/**
 * A run as started: the programme it was started in, the day's index and, for a single card, the item's position;
 * a whole-day run has a null [position] (D25, D26).
 */
data class TimerItemRef(val programmeId: String, val dayIndex: Int, val position: Int?)

/**
 * Frames for the exercise [ref] runs in [programme]: its own position, or for a day run [chainPosition] (the current
 * or next item; -1 means none). Null when [ref] is from another programme or the item has no diagram.
 */
fun itemFigure(programme: Programme, poses: HandoverPoses?, mode: Mode, ref: TimerItemRef?, chainPosition: Int? = null): List<PoseFrame>? {
    if (ref == null || ref.programmeId != programme.id) return null
    val position = ref.position ?: chainPosition?.takeIf { it >= 0 } ?: return null
    val item = programme.days.firstOrNull { it.index == ref.dayIndex }?.items?.getOrNull(position) ?: return null
    return diagramFor(poses, programme.exercises[item.exerciseKey]?.diagramKey, mode)
}
