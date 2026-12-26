package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import kotlinx.coroutines.flow.StateFlow

sealed interface ImportResult {
    data class Ok(val exercises: Int, val sessions: Int) : ImportResult
    data class Invalid(val errors: List<String>) : ImportResult
}

/** Single source of app data. Implementations persist JSON atomically (D2). */
interface TrainerRepository {
    /** Null until [load] finishes. */
    val data: StateFlow<AppData?>
    /** Last persistence failure (e.g. storage full), null when the last write succeeded. */
    val writeError: StateFlow<String?>
    suspend fun load()
    suspend fun importBundle(json: String): ImportResult
    suspend fun setEventDate(epochDay: Long)
    suspend fun saveOverride(exerciseId: String, override: TimingOverride)
    /** True once the result is durably saved; false on a write failure (see [writeError]). */
    suspend fun recordResult(result: SessionResult): Boolean
}
