package com.elasticninja.trainer.ui.components

import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.model.v2.Mode

/** Frames for [key] in [mode] (gym falls back to home), or null so the caller can hide the diagram slot. */
fun diagramFor(poses: HandoverPoses?, key: String?, mode: Mode): List<PoseFrame>? {
    if (poses == null || key.isNullOrBlank()) return null
    return poses.forExercise(key, gym = mode == Mode.GYM)?.takeIf { it.isNotEmpty() }
}
