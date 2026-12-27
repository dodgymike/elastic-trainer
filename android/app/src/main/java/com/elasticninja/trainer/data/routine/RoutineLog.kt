package com.elasticninja.trainer.data.routine

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.StorageLayout
import com.elasticninja.trainer.model.SessionResult
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Finished (or ended early) built-in routine sessions, such as the post-run stretches (D40), in their own file
 * [FILE] in [dir] (the backed-up programmes folder). Separate from programme progress: nothing here ticks a day,
 * and programme stores never read it. Writes are atomic; temp and quarantined copies go under [root].
 */
class RoutineLog(
    private val dir: File,
    fileOps: FileOps = RealFileOps,
    private val root: File = dir.absoluteFile.parentFile ?: dir,
    private val maxRecords: Int = MAX_RECORDS,
) {
    @Serializable
    internal data class Stored(val version: Int = 1, val results: List<SessionResult> = emptyList())

    private val files = AtomicFiles(fileOps, File(root, StorageLayout.TMP_DIR))
    private val mutex = Mutex()
    private val file get() = File(dir, FILE)
    private val _records = MutableStateFlow<List<SessionResult>>(emptyList())
    /** Newest last, as saved; empty until [load]. */
    val records: StateFlow<List<SessionResult>> = _records.asStateFlow()
    private var loaded = false
    /** True while the file exists but could not be read: saving over it would lose the sessions in it. */
    private var unreadable = false

    /** Reads the file once (again after a failed read). A corrupt or oversize file is set aside and a new log starts. */
    suspend fun load(): List<SessionResult> = io { ensureLoaded(); _records.value }

    /** Saves [result], replacing one with the same id (a retried save never duplicates). True once durable. */
    suspend fun record(result: SessionResult): Boolean = io {
        ensureLoaded()
        if (unreadable) return@io false
        val next = (_records.value.filterNot { it.id == result.id } + result).takeLast(maxRecords)
        write(next)
    }

    /** Removes the session [id] (one that turned out to have nothing done). True once the log no longer has it. */
    suspend fun remove(id: String): Boolean = io {
        ensureLoaded()
        if (unreadable) return@io false
        if (_records.value.none { it.id == id }) return@io true
        write(_records.value.filterNot { it.id == id })
    }

    /**
     * "Clear all": deletes the log and its leftovers (set-aside and temp copies start with its name), like
     * ProgrammeStore.clear. True only once every one is gone.
     */
    suspend fun clear(): Boolean = io {
        val targets = listOf(dir, File(root, StorageLayout.QUARANTINE_DIR), File(root, StorageLayout.TMP_DIR))
            .flatMap { d -> d.listFiles { f -> f.name.startsWith(FILE) }.orEmpty().toList() }
        val gone = targets.map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
        if (gone) { _records.value = emptyList(); unreadable = false; loaded = true }
        gone
    }

    private fun ensureLoaded() {
        if (loaded && !unreadable) return
        val f = file
        if (!f.isFile) { done(emptyList()); return }
        if (f.length() > MAX_FILE_BYTES) { setAside(f); return }
        val text = try {
            files.readText(f)
        } catch (e: Exception) {
            if (e !is java.io.IOException && e !is SecurityException) throw e
            unreadable = true; loaded = true
            return
        }
        val stored = runCatching { AppJson.decodeFromString(Stored.serializer(), text) }.getOrNull()
        if (stored == null) setAside(f) else done(stored.results)
    }

    private fun setAside(f: File) {
        AtomicFiles.quarantine(f, File(root, StorageLayout.QUARANTINE_DIR))
        if (f.exists()) { unreadable = true; loaded = true } else done(emptyList())
    }

    private fun done(list: List<SessionResult>) {
        _records.value = list; loaded = true; unreadable = false
    }

    private fun write(list: List<SessionResult>): Boolean = try {
        dir.mkdirs()
        files.write(file, AppJson.encodeToString(Stored.serializer(), Stored(results = list)))
        _records.value = list
        true
    } catch (e: java.io.IOException) {
        false
    } catch (e: SecurityException) {
        false
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    companion object {
        const val FILE = "routine-log.json"
        /** About three years of daily sessions; the oldest go first. */
        const val MAX_RECORDS = 1_000
        const val MAX_FILE_BYTES = 4 * 1024 * 1024L
    }
}
