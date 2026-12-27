package com.elasticninja.trainer.data.routine

import com.elasticninja.trainer.data.handover.HandoverPoses
import com.elasticninja.trainer.data.handover.HandoverProgrammeLoader
import com.elasticninja.trainer.data.handover.MAX_HANDOVER_ASSET_BYTES
import com.elasticninja.trainer.data.handover.PoseFrame
import com.elasticninja.trainer.data.handover.parseHandoverPoses
import com.elasticninja.trainer.model.v2.Routine
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** A routine plus the figures its exercises use (its own poses over the shared programme poses). */
data class LoadedRoutine(val routine: Routine, val poses: HandoverPoses?)

/** Loads the committed post-run routine (D38). Unlike the 28-day programme it is not generated at build time. */
object RoutineLoader {
    const val POST_RUN_ID = "post-run-v1"
    const val POST_RUN_ASSET = "programmes/post-run-v1.json"
    const val POST_RUN_POSES_ASSET = "diagrams/post-run-poses.json"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Null for a missing, oversize or invalid routine, a dose item naming an unknown exercise or no sessions.
     * Routine poses win over [sharedPosesJson]; a diagramKey with no figure in either becomes null.
     */
    fun load(routineJson: String?, posesJson: String? = null, sharedPosesJson: String? = null): LoadedRoutine? {
        if (routineJson == null || routineJson.encodeToByteArray().size > MAX_HANDOVER_ASSET_BYTES) return null
        val raw = try {
            json.decodeFromString<Routine>(routineJson)
        } catch (e: SerializationException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (raw.id.isBlank() || raw.sessions.isEmpty() || raw.restSeconds < 0) return null
        if (raw.sessions.any { s -> s.items.isEmpty() || s.items.any { it.exerciseKey !in raw.exercises } }) return null
        val diagrams = listOfNotNull(sharedPosesJson, posesJson).mapNotNull(::parseHandoverPoses)
            .fold(emptyMap<String, List<PoseFrame>>()) { acc, p -> acc + p.diagrams }
        val poses = diagrams.takeIf { it.isNotEmpty() }?.let { HandoverPoses(diagrams = it) }
        val exercises = raw.exercises.mapValues { (key, e) ->
            e.copy(key = key, diagramKey = e.diagramKey?.takeIf { poses?.forExercise(it, gym = false) != null })
        }
        return LoadedRoutine(raw.copy(exercises = exercises), poses)
    }

    /** Reads the assets through [open] (e.g. AssetManager.open, null when absent), each capped like the programme. */
    fun fromAssets(open: (String) -> InputStream?): LoadedRoutine? =
        load(read(open, POST_RUN_ASSET), read(open, POST_RUN_POSES_ASSET), read(open, HandoverProgrammeLoader.POSES_ASSET))

    private fun read(open: (String) -> InputStream?, path: String): String? = try {
        open(path)?.use { s ->
            val bytes = s.readNBytesCompat(MAX_HANDOVER_ASSET_BYTES + 1)
            if (bytes.size > MAX_HANDOVER_ASSET_BYTES) null else bytes.decodeToString()
        }
    } catch (e: java.io.IOException) {
        null
    }

    // InputStream.readNBytes needs API 33; minSdk is 26.
    private fun InputStream.readNBytesCompat(max: Int): ByteArray {
        val buf = ByteArray(max)
        var n = 0
        while (n < max) {
            val r = read(buf, n, max - n)
            if (r < 0) break
            n += r
        }
        return buf.copyOf(n)
    }
}
