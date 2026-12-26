package com.elasticninja.trainer.data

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
 * The per-programme progress file (D14): `{version, programmeId, contentHash, daySignatures, mode, state}`.
 * [ProgressState] is stored opaquely, so fields added to it later come along with their defaults.
 */
object ProgressCodec {
    const val VERSION = 1
    private val signatures = MapSerializer(Int.serializer(), String.serializer())

    /** Per day: its item keys in order. Ticks are item positions, so they only survive an unchanged signature. */
    fun daySignatures(programme: Programme): Map<Int, String> =
        programme.days.associate { d -> d.index to d.items.joinToString(",") { it.exerciseKey } }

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
            put("mode", progress.mode.name)
            put("state", AppJson.encodeToJsonElement(ProgressState.serializer(), progress.state.copy(programmeId = programme.id)))
        },
    )

    /** Never throws on a parsed object: each bad field falls back to its default. */
    fun decode(root: JsonObject, programme: Programme): ProgrammeProgress {
        val hash = (root["contentHash"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
        val storedSigs = runCatching { AppJson.decodeFromJsonElement(signatures, root["daySignatures"]!!) }.getOrDefault(emptyMap())
        val mode = (root["mode"] as? JsonPrimitive)?.contentOrNull?.let { m -> Mode.entries.firstOrNull { it.name == m } } ?: Mode.HOME
        val state = reconcile(decodeState(root["state"]), hash, storedSigs, programme)
        return ProgrammeProgress(state, mode)
    }

    /**
     * After a content change, ticks of a day whose item keys changed are cleared (positions would point at other
     * items); done days and weights are kept. Ticks for days or positions that no longer exist are always dropped.
     */
    fun reconcile(state: ProgressState, storedHash: String, storedSigs: Map<Int, String>, programme: Programme): ProgressState {
        val sigs = daySignatures(programme)
        val counts = programme.days.associate { it.index to it.items.size }
        val changed = storedHash.isNotEmpty() && storedHash != contentHash(programme)
        val ticks = state.ticks
            .filter { (day, _) -> day in sigs && !(changed && storedSigs[day] != sigs[day]) }
            .mapValues { (day, set) -> set.filterTo(mutableSetOf()) { it in 0 until counts.getValue(day) } }
            .filterValues { it.isNotEmpty() }
        return state.copy(programmeId = programme.id, ticks = ticks)
    }

    /** Lenient: a field that fails is retried entry by entry, and dropped (to its default) if nothing decodes. */
    fun decodeState(element: JsonElement?): ProgressState {
        val obj = element as? JsonObject ?: return ProgressState()
        decodeOrNull(obj)?.let { return it }
        var kept = JsonObject(emptyMap())
        for ((key, value) in obj) kept = salvage(kept, key, value) ?: kept
        return decodeOrNull(kept) ?: ProgressState()
    }

    private fun salvage(kept: JsonObject, key: String, value: JsonElement): JsonObject? {
        fun with(v: JsonElement) = JsonObject(kept + (key to v)).takeIf { decodeOrNull(it) != null }
        with(value)?.let { return it }
        return when (value) {
            is JsonObject -> {
                var acc = JsonObject(emptyMap())
                for ((k, v) in value) JsonObject(acc + (k to v)).let { if (with(it) != null) acc = it }
                with(acc)
            }
            is JsonArray -> {
                var acc = JsonArray(emptyList())
                for (v in value) JsonArray(acc + v).let { if (with(it) != null) acc = it }
                with(acc)
            }
            else -> null
        }
    }

    private fun decodeOrNull(obj: JsonObject): ProgressState? =
        try { AppJson.decodeFromJsonElement(ProgressState.serializer(), obj) } catch (e: Exception) { null }
}
