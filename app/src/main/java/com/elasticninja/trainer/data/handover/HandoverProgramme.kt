package com.elasticninja.trainer.data.handover

import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Raw shapes of the assets written by scripts/extract-handover.mjs. Later tasks map these onto
 * the domain model; keep them faithful to the JSON, not to the app.
 */
@Serializable
data class HandoverProgramme(
    val id: String,
    val exercises: Map<String, HandoverExercise>,
    val weeks: List<HandoverWeek>,
    val cues: Map<String, String>,
    val gymCues: Map<String, String> = emptyMap(),
    val tests: List<HandoverTest>,
    /** Test exercise key -> test key, e.g. "tw" -> "wall". */
    val testFeeds: Map<String, String>,
    /** Week index (as a string) -> results column. */
    val testColumns: Map<String, Int>,
    val ownAchievements: List<String>,
)

/** Gym fields are already resolved: they equal the home ones where the page had none. */
@Serializable
data class HandoverExercise(
    val kind: String,
    val homeName: String,
    val homeHow: String,
    val gymName: String,
    val gymHow: String,
    val easier: String? = null,
    val logsWeight: Boolean = false,
)

@Serializable
data class HandoverWeek(val name: String, val sub: String, val text: String, val days: List<HandoverDay>)

@Serializable
data class HandoverDay(val title: String, val minutes: Int, val items: List<HandoverItem>)

@Serializable
data class HandoverItem(val exercise: String, val dose: String)

@Serializable
data class HandoverTest(val key: String, val name: String, val area: String, val unit: String)

/** Pose diagrams on a 100 x 100 grid; see the "schema" field in the asset. */
@Serializable
data class HandoverPoses(
    val schema: Map<String, String> = emptyMap(),
    val diagrams: Map<String, List<PoseFrame>>,
) {
    /** Gym variant `<key>_g` if present, else the home diagram. */
    fun forExercise(key: String, gym: Boolean): List<PoseFrame>? =
        (if (gym) diagrams["${key}_g"] else null) ?: diagrams[key]
}

@Serializable
data class PoseFrame(
    val head: List<Double>,
    val torso: List<List<Double>>,
    val nearArm: List<List<Double>>? = null,
    val nearLeg: List<List<Double>>? = null,
    val farArm: List<List<Double>>? = null,
    val farLeg: List<List<Double>>? = null,
    /** False means the figure is seen from above, with no ground line. */
    val ground: Boolean = true,
    val props: List<PoseProp> = emptyList(),
)

/** shape: path | circle | rect. style: prop | weight | band | arrow. */
@Serializable
data class PoseProp(
    val shape: String,
    val style: String,
    val ops: List<PathOp> = emptyList(),
    val cx: Double? = null,
    val cy: Double? = null,
    val r: Double? = null,
    val x: Double? = null,
    val y: Double? = null,
    val width: Double? = null,
    val height: Double? = null,
    val rx: Double? = null,
)

/** Absolute path op: M or L to (x, y); Q with control (cx, cy). */
@Serializable
data class PathOp(
    @SerialName("op") val op: String,
    val x: Double,
    val y: Double,
    val cx: Double? = null,
    val cy: Double? = null,
)

private val HandoverJson = Json { ignoreUnknownKeys = true }

/** Assets larger than this are rejected before decoding (the extractor enforces the same cap). */
const val MAX_HANDOVER_ASSET_BYTES = 512 * 1024

/** Null when the asset is too large or malformed, so callers fall back to the 5-week plan. */
fun parseHandoverProgramme(json: String): HandoverProgramme? = decodeCapped(json)

fun parseHandoverPoses(json: String): HandoverPoses? = decodeCapped(json)

private inline fun <reified T> decodeCapped(json: String): T? {
    // UTF-8 is at most 3 bytes per UTF-16 unit, so skip the encode when it cannot exceed the cap.
    if (json.length * 3 > MAX_HANDOVER_ASSET_BYTES && json.encodeToByteArray().size > MAX_HANDOVER_ASSET_BYTES) return null
    return try {
        HandoverJson.decodeFromString<T>(json)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }
}
