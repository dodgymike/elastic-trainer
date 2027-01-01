package com.elasticninja.trainer.data.routine

import com.elasticninja.trainer.data.handover.CappedAssets
import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.parseHandoverPoses
import com.elasticninja.trainer.model.v2.Routine
import java.io.InputStream

/** A routine plus the figures its exercises use (its own poses over the shared programme poses). */
data class LoadedRoutine(val routine: Routine, val poses: HandoverPoses?)

/** Loads the committed post-run routine (D38). Unlike the 28-day programme it is not generated at build time. */
object RoutineLoader {
    const val POST_RUN_ID = "post-run-v1"
    const val POST_RUN_ASSET = "programmes/post-run-v1.json"
    const val POST_RUN_POSES_ASSET = "diagrams/post-run-poses.json"

    /** Limits a routine must keep to, so a bad edit cannot make an endless or zero-length timer. */
    const val MAX_REP_SECONDS = 60.0
    const val MAX_REST_SECONDS = 120

    /**
     * Null for a missing, oversize or invalid routine: no sessions, an empty session, an unknown exercise, a rest
     * outside 0..[MAX_REST_SECONDS], a rep pace outside (0, [MAX_REP_SECONDS]] or a dose with no timer.
     * Routine poses win over [sharedPosesJson]; broken figure JSON or a missing figure only leaves diagramKey null.
     */
    fun load(routineJson: String?, posesJson: String? = null, sharedPosesJson: String? = null): LoadedRoutine? {
        val raw = routineJson?.let { CappedAssets.decode<Routine>(it) } ?: return null
        if (raw.id.isBlank() || raw.sessions.isEmpty() || raw.restSeconds !in 0..MAX_REST_SECONDS) return null
        val items = raw.sessions.flatMap { it.items }
        if (raw.sessions.any { it.items.isEmpty() }) return null
        if (items.any { i ->
                i.exerciseKey !in raw.exercises ||
                    i.repSeconds?.let { it <= 0.0 || it > MAX_REP_SECONDS || it.isNaN() } == true ||
                    i.timerPlan(raw.restSeconds) == null
            }
        ) return null
        val diagrams = listOfNotNull(sharedPosesJson, posesJson).mapNotNull(::parseHandoverPoses)
            .fold(emptyMap<String, List<PoseFrame>>()) { acc, p -> acc + p.diagrams }
        val poses = diagrams.takeIf { it.isNotEmpty() }?.let { HandoverPoses(diagrams = it) }
        val exercises = raw.exercises.mapValues { (key, e) ->
            e.copy(key = key, diagramKey = e.diagramKey?.takeIf { poses?.forExercise(it, gym = false) != null })
        }
        return LoadedRoutine(raw.copy(exercises = exercises), poses)
    }

    /** Reads the assets through [open] (e.g. AssetManager.open, null when absent), each capped like the programme. */
    fun fromAssets(open: (String) -> InputStream?): LoadedRoutine? = load(
        CappedAssets.read(open, POST_RUN_ASSET),
        CappedAssets.read(open, POST_RUN_POSES_ASSET),
        CappedAssets.read(open, HandoverProgrammeLoader.POSES_ASSET),
    )
}
