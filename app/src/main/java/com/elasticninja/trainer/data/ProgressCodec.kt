package com.elasticninja.trainer.data

import com.elasticninja.trainer.domain.progress.PainLog
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import java.security.MessageDigest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** One programme's saved progress plus the place (home/gym) last used. */
data class ProgrammeProgress(val state: ProgressState, val mode: Mode = Mode.HOME)

/**
 * The per-programme progress file (D14): `{version, programmeId, contentHash, daySignatures, ownSignature, mode, state}`.
 * [ProgressState] is stored opaquely, so fields added to it later come along with their defaults.
 */
object ProgressCodec {
    const val VERSION = 1
    private val signatures = MapSerializer(Int.serializer(), String.serializer())

    /** Per day: its item keys in order. Ticks are item positions, so they only survive an unchanged signature. */
    fun daySignatures(programme: Programme): Map<Int, String> =
        programme.days.associate { d -> d.index to d.items.joinToString(",") { it.exerciseKey } }

    /** The own-achievements list; `own` holds positions in it, so they only survive an unchanged list. */
    fun ownSignature(programme: Programme): String = programme.ownAchievements.joinToString("\n")

    /** A content version of the day plan (keys and doses); a change triggers the per-day tick check. */
    fun contentHash(programme: Programme): String {
        val text = programme.days.joinToString("\n") { d -> "${d.index}:" + d.items.joinToString(";") { "${it.exerciseKey}=${it.dose}" } }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    fun encode(programme: Programme, progress: ProgrammeProgress): String = AppJson.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("version", VERSION)
            put("programmeId", programme.id)
            put("contentHash", contentHash(programme))
            put("daySignatures", AppJson.encodeToJsonElement(signatures, daySignatures(programme)))
            put("ownSignature", ownSignature(programme))
            put("mode", progress.mode.name)
            put("state", AppJson.encodeToJsonElement(ProgressState.serializer(), progress.state.copy(programmeId = programme.id)))
        },
    )

    /** Never throws on a parsed object: each bad field falls back to its default. */
    fun decode(root: JsonObject, programme: Programme): ProgrammeProgress {
        val hash = (root["contentHash"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
        val storedSigs = runCatching { AppJson.decodeFromJsonElement(signatures, root["daySignatures"]!!) }.getOrDefault(emptyMap())
        val mode = (root["mode"] as? JsonPrimitive)?.contentOrNull?.let { m -> Mode.entries.firstOrNull { it.name == m } } ?: Mode.HOME
        val ownSig = (root["ownSignature"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        val state = reconcile(decodeState(root["state"]), hash, storedSigs, programme, ownSig)
        return ProgrammeProgress(state, mode)
    }

    /**
     * Ticks of a day whose item keys changed are cleared (positions would point at other items). Stored signatures
     * are compared whenever present; without them, a changed hash clears every tick. Done days and weights are
     * kept. `own` is cleared when the own-achievements list changed. Out-of-range tick positions are always dropped.
     * Pain entries are cleaned (scores, note cap) but kept for days the programme no longer has, like done days.
     */
    fun reconcile(
        state: ProgressState,
        storedHash: String,
        storedSigs: Map<Int, String>,
        programme: Programme,
        storedOwnSignature: String? = null,
    ): ProgressState {
        val sigs = daySignatures(programme)
        val counts = programme.days.associate { it.index to it.items.size }
        val compare = storedSigs.isNotEmpty() || (storedHash.isNotEmpty() && storedHash != contentHash(programme))
        val ticks = state.ticks
            .filter { (day, _) -> day in sigs && !(compare && storedSigs[day] != sigs[day]) }
            .mapValues { (day, set) -> set.filterTo(mutableSetOf()) { it in 0 until counts.getValue(day) } }
            .filterValues { it.isNotEmpty() }
        val ownChanged = storedOwnSignature != null && storedOwnSignature != ownSignature(programme)
        val own = if (ownChanged) emptySet() else state.own
        val pain = PainLog.cleanAll(state.pain)
        return state.copy(programmeId = programme.id, ticks = ticks, own = own, pain = pain)
    }

    /**
     * Lenient: each field is checked on its own (every field has a default); a failing field keeps the entries that
     * decode on their own. Linear in the input, and salvage stops after [MAX_FAILURES] bad fields or entries.
     */
    fun decodeState(element: JsonElement?): ProgressState {
        val obj = element as? JsonObject ?: return ProgressState()
        decodeOrNull(obj)?.let { return it }
        var failures = 0
        val kept = mutableMapOf<String, JsonElement>()
        for ((key, value) in obj) {
            if (failures >= MAX_FAILURES) break
            if (decodeOrNull(JsonObject(mapOf(key to value))) != null) { kept[key] = value; continue }
            failures++
            val salvaged: JsonElement? = when (value) {
                is JsonObject -> JsonObject(value.filter { (k, v) ->
                    failures < MAX_FAILURES && (decodeOrNull(JsonObject(mapOf(key to JsonObject(mapOf(k to v))))) != null || run { failures++; false })
                })
                is JsonArray -> JsonArray(value.filter { v ->
                    failures < MAX_FAILURES && (decodeOrNull(JsonObject(mapOf(key to JsonArray(listOf(v))))) != null || run { failures++; false })
                })
                else -> null
            }
            if (salvaged != null && decodeOrNull(JsonObject(mapOf(key to salvaged))) != null) kept[key] = salvaged
        }
        return decodeOrNull(JsonObject(kept)) ?: ProgressState()
    }

    const val MAX_FAILURES = 20

    private fun decodeOrNull(obj: JsonObject): ProgressState? =
        try { AppJson.decodeFromJsonElement(ProgressState.serializer(), obj) } catch (e: Exception) { null }
}
