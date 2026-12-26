package com.elasticninja.trainer.data

import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Programme
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject

/**
 * The selected programme and one progress file per v2 programme id (D11, D14), in [dir]. Every write is
 * atomic with a directory fsync. The v1 plan's progress stays in [FileTrainerRepository]'s user.json.
 */
class ProgrammeStore(private val dir: File, fileOps: FileOps = RealFileOps) {
    private val files = AtomicFiles(fileOps)
    private val mutex = Mutex()
    private val writeErrors = WriteErrorEvents()
    val writeError: StateFlow<WriteError?> = writeErrors.flow

    @Serializable
    internal data class Selection(val programmeId: String = "")

    /** The saved choice, or null when none was made (the catalog then picks its default). */
    suspend fun selectedId(): String? = io {
        val f = File(dir, SELECTION_FILE)
        if (!f.isFile) null
        else runCatching { AppJson.decodeFromString<Selection>(f.readText()).programmeId }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun select(programmeId: String): Boolean = io {
        write(File(dir, SELECTION_FILE), AppJson.encodeToString(Selection.serializer(), Selection(programmeId)))
    }

    /** Saved progress for [programme], reconciled with its current content; fresh when none or unreadable. */
    suspend fun load(programme: Programme): ProgrammeProgress = io {
        val f = fileFor(programme.id)
        val fresh = ProgrammeProgress(ProgressState(programmeId = programme.id))
        if (!f.isFile) return@io fresh
        val root = try {
            AppJson.parseToJsonElement(f.readText()).jsonObject
        } catch (e: java.io.IOException) {
            return@io fresh
        } catch (e: Exception) {
            quarantine(f)
            return@io fresh
        }
        ProgressCodec.decode(root, programme)
    }

    /** True once durably saved; false on a write failure (see [writeError]). */
    suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean = io {
        write(fileFor(programme.id), ProgressCodec.encode(programme, progress))
    }

    /** Deletes one programme's progress; nothing happens unless [confirm] (the UI asked first, D11). */
    suspend fun clear(programmeId: String, confirm: Boolean): Boolean = io {
        if (!confirm) return@io false
        deleteAll(listOf(fileFor(programmeId)))
    }

    /** Deletes every programme's progress (not the selection); nothing happens unless [confirm]. */
    suspend fun clearAll(confirm: Boolean): Boolean = io {
        if (!confirm) return@io false
        deleteAll(dir.listFiles { f -> f.name.startsWith(PREFIX) && f.name.endsWith(".json") }.orEmpty().toList())
    }

    /** Plain ids map to `progress-<id>.json`; any other id is hashed, so it can never name a path. */
    internal fun fileFor(programmeId: String): File {
        val safe = if (SAFE_ID.matches(programmeId)) programmeId
        else "h" + MessageDigest.getInstance("SHA-256").digest(programmeId.toByteArray()).take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$PREFIX$safe.json")
    }

    private fun write(target: File, text: String): Boolean = try {
        dir.mkdirs()
        files.write(target, text)
        writeErrors.clear()
        true
    } catch (e: java.io.IOException) {
        writeErrors.emit("Couldn't save your progress. Check storage space and try again.")
        false
    } catch (e: SecurityException) {
        writeErrors.emit("Couldn't save your progress (storage not accessible).")
        false
    }

    private fun deleteAll(targets: List<File>): Boolean {
        val ok = targets.all { runCatching { files.delete(it) }.getOrDefault(false) }
        if (ok) writeErrors.clear() else writeErrors.emit("Couldn't clear your progress (storage not accessible).")
        return ok
    }

    private fun quarantine(f: File) {
        runCatching {
            Files.move(f.toPath(), File("${f.path}.corrupt-${System.currentTimeMillis()}").toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    companion object {
        const val SELECTION_FILE = "selection.json"
        const val PREFIX = "progress-"
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}
