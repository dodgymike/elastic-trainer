package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.model.SessionResult
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Which programmes upload their own ids (D28): only built-in ones ([builtInIds]) that no imported plan has ever used.
 * An import may reuse a built-in id (the validator allows any plain id), so [importedIds] wins.
 */
class ProgrammeOrigin(private val builtInIds: Set<String>, private val importedIds: Set<String>) {
    fun isBuiltIn(programmeId: String): Boolean = programmeId in builtInIds && programmeId !in importedIds
}

/** The phone-only table: programme ids seen as imported, and per imported programme its id swaps. */
@Serializable
data class UploadIdTable(
    val imported: Set<String> = emptySet(),
    /** Original programme id -> its random id. */
    val programmes: Map<String, String> = emptyMap(),
    /** Original programme id -> (original session or exercise id -> random id). */
    val items: Map<String, Map<String, String>> = emptyMap(),
)

/**
 * Pure id swap for imported plans (D28): the same original id in the same programme always gets the same random id,
 * and no random id is shared between programmes or items. [newId] is injected for tests.
 */
class UploadIdMap(start: UploadIdTable = UploadIdTable(), private val newId: () -> String = ::randomUploadId) {
    var table: UploadIdTable = start
        private set
    /** True once a new id was added, so the caller must save [table] before sending anything. */
    var changed = false
        private set
    private val used = HashSet<String>().apply { addAll(start.programmes.values); start.items.values.forEach { addAll(it.values) } }

    /** [r] unchanged when [builtIn]; else a copy with its programme, session and exercise ids swapped. resultId stays. */
    fun map(r: SessionResult, builtIn: Boolean): SessionResult {
        if (builtIn) return r
        val p = r.programmeId
        return r.copy(
            programmeId = programmeId(p),
            sessionId = item(p, r.sessionId),
            exercises = r.exercises.map { it.copy(exerciseId = item(p, it.exerciseId)) },
        )
    }

    private fun fresh(): String {
        while (true) { val id = newId(); if (used.add(id)) return id }
    }

    private fun programmeId(p: String): String = table.programmes[p] ?: fresh().also {
        table = table.copy(programmes = table.programmes + (p to it)); changed = true
    }

    private fun item(p: String, original: String): String {
        val forP = table.items[p].orEmpty()
        return forP[original] ?: fresh().also {
            table = table.copy(items = table.items + (p to (forP + (original to it)))); changed = true
        }
    }
}

private val random = SecureRandom()

/** "x-" + 22 base64url chars (128 random bits), inside the contract's [A-Za-z0-9._:-]{1,64}. */
fun randomUploadId(): String {
    val bytes = ByteArray(16).also { random.nextBytes(it) }
    return "x-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** The one way to build upload bodies, so later upload code cannot skip the id swap (D28). */
object UploadPrep {
    /** Swaps imported ids through [ids] (save [UploadIdMap.table] if changed, before sending), then batches. */
    fun prepare(results: List<SessionResult>, ids: UploadIdMap, origin: ProgrammeOrigin, nowMs: Long): ResultExport.UploadPlan =
        ResultExport.toUploadBatches(results.map { ids.map(it, origin.isBuiltIn(it.programmeId)) }, nowMs)
}

/**
 * The [UploadIdTable] in [file], normally noBackupFilesDir/[FILE]: on a new phone fresh random ids are fine, so it is
 * never backed up. Atomic writes; an unreadable file starts a fresh table.
 */
class UploadIdStore(private val file: File, fileOps: FileOps = RealFileOps) {
    private val files = AtomicFiles(fileOps, File(file.absoluteFile.parentFile, "tmp"))
    private val mutex = Mutex()

    suspend fun table(): UploadIdTable = io { read() }

    /** Records that an imported plan used [programmeId], so it never counts as built in again. */
    suspend fun markImported(programmeId: String): Unit = io {
        val t = read()
        if (programmeId !in t.imported) write(t.copy(imported = t.imported + programmeId))
    }

    /** [UploadPrep.prepare] with the table loaded and new ids saved first; a failed save throws, so nothing is sent. */
    suspend fun prepare(results: List<SessionResult>, origin: (UploadIdTable) -> ProgrammeOrigin, nowMs: Long): ResultExport.UploadPlan = io {
        val ids = UploadIdMap(read())
        val plan = UploadPrep.prepare(results, ids, origin(ids.table), nowMs)
        if (ids.changed) write(ids.table)
        plan
    }

    /** "Clear all progress": the table goes with the results. True when the file is gone. */
    suspend fun clear(): Boolean = io { runCatching { files.delete(file) }.getOrDefault(false) }

    private fun read(): UploadIdTable {
        if (!file.exists()) return UploadIdTable()
        return runCatching { AppJson.decodeFromString(UploadIdTable.serializer(), files.readText(file)) }.getOrDefault(UploadIdTable())
    }

    private fun write(t: UploadIdTable) {
        file.absoluteFile.parentFile?.mkdirs()
        files.write(file, AppJson.encodeToString(UploadIdTable.serializer(), t))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    companion object {
        const val FILE = "upload-ids.json"
    }
}
