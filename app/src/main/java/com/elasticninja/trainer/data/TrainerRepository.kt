package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

sealed interface ImportResult {
    data class Ok(val exercises: Int, val sessions: Int) : ImportResult
    data class Invalid(val errors: List<String>) : ImportResult
}

/** One persistence failure. [id] differs per failure, so the same message twice is still two events. */
data class WriteError(val id: Long, val message: String)

/** Publishes write failures as distinct [WriteError] events; [clear] after a successful write. */
class WriteErrorEvents {
    private val counter = AtomicLong()
    private val _flow = MutableStateFlow<WriteError?>(null)
    val flow: StateFlow<WriteError?> = _flow

    fun emit(message: String) {
        _flow.value = WriteError(counter.incrementAndGet(), message)
    }

    fun clear() {
        _flow.value = null
    }
}

/** Single source of app data. Implementations persist JSON atomically (D2). */
interface TrainerRepository {
    /** Null until [load] finishes. */
    val data: StateFlow<AppData?>
    /** Last persistence failure (e.g. storage full), null when the last write succeeded. */
    val writeError: StateFlow<WriteError?>
    suspend fun load()
    suspend fun importBundle(json: String): ImportResult
    suspend fun setEventDate(epochDay: Long)
    /** Saved under SessionPlanner.overrideKey([programmeId], [exerciseId]); null fields keep the old value. True once durable. */
    suspend fun saveOverride(programmeId: String, exerciseId: String, override: TimingOverride): Boolean
    /** True once the result is durably saved; false on a write failure (see [writeError]). */
    suspend fun recordResult(result: SessionResult): Boolean
    /**
     * Removes every saved result (and old copies of the user state) and resets the start date to today, so cleared
     * data never reaches an export. The event date and timing overrides (preferences) stay. Does nothing unless
     * [confirm]. True once durable. The default suits fakes with nothing to clear.
     */
    suspend fun clearProgress(confirm: Boolean): Boolean = false
    /** Saves the title name (trimmed to [UserPrefs.MAX_NAME] chars). True once durable. The default suits fakes. */
    suspend fun setName(name: String): Boolean = false
    /** Saves the keep-screen-on choice. True once durable. */
    suspend fun setKeepScreenOn(on: Boolean): Boolean = false
    /** Records that the lock-screen timer notice was offered (UserState.timerNoticeAsked). True once durable. */
    suspend fun markTimerNoticeAsked(): Boolean = false
    /** Saves the "Upload my results" choice (UserState.upload, D28). True once durable. */
    suspend fun setUploadEnabled(on: Boolean): Boolean = false
}

/** Limits for the user preferences kept in user.json (D21). */
object UserPrefs {
    const val MAX_NAME = 40

    /**
     * Caps [name] without splitting a surrogate pair. Drops control and format characters (bidi overrides and
     * isolates, marks, zero-width) and line/paragraph separators, so a name can't reorder or break the title.
     */
    fun cleanName(name: String): String {
        val kept = buildString {
            name.codePoints().forEach { cp ->
                val type = Character.getType(cp)
                val drop = Character.isISOControl(cp) || type == Character.FORMAT.toInt() ||
                    type == Character.LINE_SEPARATOR.toInt() || type == Character.PARAGRAPH_SEPARATOR.toInt()
                if (!drop) appendCodePoint(cp)
            }
        }
        if (kept.length <= MAX_NAME) return kept
        val end = if (Character.isHighSurrogate(kept[MAX_NAME - 1])) MAX_NAME - 1 else MAX_NAME
        return kept.substring(0, end)
    }
}
