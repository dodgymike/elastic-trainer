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

/** A timer's day item: the programme it was started in, the day's index and the item's position (D26). */
data class TimerItemRef(val programmeId: String, val dayIndex: Int, val position: Int)

/** Frames for the exercise at [ref] in [programme]; null when [ref] is from another programme or has no diagram. */
fun itemFigure(programme: Programme, poses: HandoverPoses?, mode: Mode, ref: TimerItemRef?): List<PoseFrame>? {
    if (ref == null || ref.programmeId != programme.id) return null
    val item = programme.days.firstOrNull { it.index == ref.dayIndex }?.items?.getOrNull(ref.position) ?: return null
    return diagramFor(poses, programme.exercises[item.exerciseKey]?.diagramKey, mode)
}
