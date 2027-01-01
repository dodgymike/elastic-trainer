package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Routine
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * Which results upload their own ids (D28). [knownIds] maps each built-in programme id to every session and exercise
 * id that programme itself produces ([BuiltInIds]). A result keeps its ids only when its programme is built in, no
 * imported plan has used that id ([importedIds]), and its session and every exercise id are known codes of that
 * programme; anything else is swapped, so an import that reused a built-in id cannot leak even if it was never recorded.
 * Without an intact record of imported ids ([recordIntact] false) nothing counts as built in: fail closed.
 */
class ProgrammeOrigin(
    private val knownIds: Map<String, Set<String>>,
    private val importedIds: Set<String>,
    private val recordIntact: Boolean = true,
) {
    fun isBuiltIn(programmeId: String): Boolean = recordIntact && programmeId in knownIds && programmeId !in importedIds

    fun isBuiltIn(r: SessionResult): Boolean {
        if (!isBuiltIn(r.programmeId)) return false
        val known = knownIds.getValue(r.programmeId)
        return r.sessionId in known && r.exercises.all { it.exerciseId in known }
    }

    companion object {
        /** From the saved [table] plus [alsoImported] (e.g. the current v1 bundle when it came from an import). */
        fun of(knownIds: Map<String, Set<String>>, table: UploadIdTable, alsoImported: Set<String> = emptySet()) =
            ProgrammeOrigin(knownIds, table.imported + alsoImported, recordIntact = !table.recordLost)
    }
}

/** The session and exercise ids a built-in programme's own results carry (see TimerResults and TimerPanelModel). */
object BuiltInIds {
    /** TimerResults.TIMER_SESSION: a timer run with neither group nor exercise. */
    const val TIMER_SESSION = "timer"

    /** The shipped 5-week seed (never the current bundle, which may be imported): its sessions and exercises. */
    fun v1(seed: ProgrammeBundle): Set<String> =
        seed.programme.sessions.map { it.id }.toSet() + seed.exercises.map { it.id } + TIMER_SESSION

    /** The generated designer programme: exercise keys and the "day<index>.item<position>" group ids of its items. */
    fun designer(p: Programme): Set<String> =
        p.exercises.keys + p.days.flatMap { d -> d.items.map { it.exerciseKey } + d.items.indices.map { groupId(d.index, it) } } +
            TIMER_SESSION

    /** The built-in post-run routine (D38): its session keys and exercise codes, as PostRunProgress.result logs them. */
    fun routine(r: Routine): Set<String> = r.sessions.map { it.key }.toSet() + r.exercises.keys

    /** Same format as TimerPanelModel.groupId (pinned by a test). */
    fun groupId(dayIndex: Int, position: Int) = "day$dayIndex.item$position"
}

/** The phone-only table: programme ids seen as imported, and per imported programme its id swaps. */
@Serializable
data class UploadIdTable(
    val imported: Set<String> = emptySet(),
    /** Original programme id -> its random id. */
    val programmes: Map<String, String> = emptyMap(),
    /** Original programme id -> (original session or exercise id -> random id). */
    val items: Map<String, Map<String, String>> = emptyMap(),
    /** Set when an unreadable table was set aside: which ids were imported is unknown until "Clear all". */
    val recordLost: Boolean = false,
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
            programmeId = swappedProgramme(p),
            sessionId = item(p, r.sessionId),
            exercises = r.exercises.map { it.copy(exerciseId = item(p, it.exerciseId)) },
        )
    }

    private fun fresh(): String {
        while (true) { val id = newId(); if (used.add(id)) return id }
    }

    /** [p] unchanged when [builtIn]; else the same random id its results get (days done path, D46). */
    fun programmeId(p: String, builtIn: Boolean): String = if (builtIn) p else swappedProgramme(p)

    private fun swappedProgramme(p: String): String = table.programmes[p] ?: fresh().also {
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
    /**
     * Swaps imported ids through [ids] (save [UploadIdMap.table] if changed, before sending), then batches. With
     * [sendActivity], each result carries its `activity`, decided from its original ids before the swap (D44).
     * Without it, an after-run result (queued while the flag was on) is held locally as [ACTIVITY_OFF], never sent
     * unlabelled, where the server would take it for training.
     */
    fun prepare(
        results: List<SessionResult>, ids: UploadIdMap, origin: ProgrammeOrigin, nowMs: Long,
        sendActivity: Boolean = UploadFeatures.SEND_ACTIVITY,
    ): ResultExport.UploadPlan {
        val activities = HashMap<String, String>()
        for (r in results) activities.putIfAbsent(r.id, activity(r, origin))
        val (held, sendable) = if (sendActivity) emptyList<SessionResult>() to results
            else results.partition { activities[it.id] == ResultExport.ACTIVITY_POST_RUN }
        val activityOf: ((SessionResult) -> String)? =
            if (sendActivity) { r -> activities[r.id] ?: ResultExport.ACTIVITY_TRAINING } else null
        val plan = ResultExport.toUploadBatches(sendable.map { ids.map(it, origin.isBuiltIn(it)) }, nowMs, activityOf = activityOf)
        if (held.isEmpty()) return plan
        return plan.copy(rejected = held.map { it.id }.distinct().map { ResultExport.LocalReject(it, ACTIVITY_OFF) } + plan.rejected)
    }

    /**
     * The `{programmeId}` for the days-done paths (D46): built in stays, anything else gets its swapped id through
     * [ids] (save [UploadIdMap.table] if changed, before sending). Null when the id fails the contract's pattern
     * (it goes into a URL path): send nothing for that programme.
     */
    fun progressProgrammeId(programmeId: String, ids: UploadIdMap, origin: ProgrammeOrigin): String? =
        ids.programmeId(programmeId, origin.isBuiltIn(programmeId)).takeIf { ResultExport.isValidId(it) }

    /** Local hold reason: an after-run result while [UploadFeatures.SEND_ACTIVITY] is off. */
    const val ACTIVITY_OFF = "activity_off"

    /**
     * `post_run` only for the built-in post-run routine's own results (its programme id, every id one of its codes);
     * anything else, an import that reused that id included, is `training`.
     */
    fun activity(r: SessionResult, origin: ProgrammeOrigin): String =
        if (r.programmeId == RoutineLoader.POST_RUN_ID && origin.isBuiltIn(r)) ResultExport.ACTIVITY_POST_RUN
        else ResultExport.ACTIVITY_TRAINING
}

/**
 * The [UploadIdTable] in [file], normally noBackupFilesDir/upload/[FILE] ([location]): on a new phone fresh random ids
 * are fine, so it is never backed up. Atomic writes. An undecodable file is quarantined and replaced by a table marked
 * [UploadIdTable.recordLost] (fail closed); a file that can't be read right now throws, so nothing is prepared.
 */
class UploadIdStore(
    private val file: File,
    fileOps: FileOps = RealFileOps,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val dir get() = file.absoluteFile.parentFile
    private val tmpDir get() = File(dir, TMP_DIR)
    private val quarantineDir get() = File(dir, QUARANTINE_DIR)
    private val files = AtomicFiles(fileOps, File(file.absoluteFile.parentFile, TMP_DIR))
    private val mutex = Mutex()

    suspend fun table(): UploadIdTable = io { read() }

    /** Records that an imported plan used [programmeId], so it never counts as built in again. */
    suspend fun markImported(programmeId: String): Unit = io {
        val t = read()
        if (programmeId !in t.imported) write(t.copy(imported = t.imported + programmeId))
    }

    /** [UploadPrep.prepare] with the table loaded and new ids saved first; a failed read or save throws, so nothing is sent. */
    suspend fun prepare(results: List<SessionResult>, origin: (UploadIdTable) -> ProgrammeOrigin, nowMs: Long): ResultExport.UploadPlan = io {
        val ids = UploadIdMap(read())
        val plan = UploadPrep.prepare(results, ids, origin(ids.table), nowMs)
        if (ids.changed) write(ids.table)
        plan
    }

    /**
     * [UploadPrep.progressProgrammeId] with the table loaded (D46). A new swap is saved first; with [save] false it
     * gives null instead, since nothing was ever sent under it. A failed read or save throws.
     */
    suspend fun progressProgrammeId(programmeId: String, origin: (UploadIdTable) -> ProgrammeOrigin, save: Boolean = true): String? = io {
        val ids = UploadIdMap(read())
        val id = UploadPrep.progressProgrammeId(programmeId, ids, origin(ids.table))
        when {
            !ids.changed -> id
            save -> id?.also { write(ids.table) }
            else -> null
        }
    }

    /** "Clear all progress": the table and its temp and quarantined copies go with the results. True when all are gone. */
    suspend fun clear(): Boolean = io {
        val temps = tmpDir.listFiles { f -> f.isFile && f.name.startsWith(FILE) }.orEmpty().toList()
        (temps + quarantined() + file).map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
    }

    private fun read(): UploadIdTable {
        // A set-aside copy without a new table (its write failed) still means the record was lost.
        if (!file.exists()) return UploadIdTable(recordLost = quarantined().isNotEmpty())
        val text = try {
            if (file.length() > MAX_FILE_BYTES) null else files.readText(file)
        } catch (e: java.io.IOException) {
            throw java.io.IOException("Upload id table unreadable", e)
        } catch (e: SecurityException) {
            throw java.io.IOException("Upload id table unreadable", e)
        }
        val decoded = text?.let { runCatching { AppJson.decodeFromString(UploadIdTable.serializer(), it) }.getOrNull() }
        if (decoded != null) return decoded
        AtomicFiles.quarantine(file, quarantineDir, nowMs())
        if (file.exists()) throw java.io.IOException("Upload id table could not be set aside")
        // The flag now carries the fail-closed state; the set-aside copy holds original imported ids, so it goes.
        return UploadIdTable(recordLost = true).also { write(it); quarantined().forEach { f -> files.delete(f) } }
    }

    private fun quarantined(): List<File> =
        quarantineDir.listFiles { f -> f.isFile && f.name.startsWith("$FILE.corrupt-") }.orEmpty().toList()

    private fun write(t: UploadIdTable) {
        dir?.mkdirs()
        files.write(file, AppJson.encodeToString(UploadIdTable.serializer(), t))
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    companion object {
        const val FILE = "upload-ids.json"
        const val TMP_DIR = "tmp"
        const val QUARANTINE_DIR = "quarantine"
        /** Thousands of ids are well under this. */
        const val MAX_FILE_BYTES = 2L * 1024 * 1024

        /** noBackupFilesDir/upload/[FILE], next to the upload switch; never under [filesDir]. */
        fun location(noBackupDir: File, filesDir: File): File =
            File(noBackupChild(noBackupDir, filesDir, UploadSettingsStore.DIR), FILE)
    }
}
