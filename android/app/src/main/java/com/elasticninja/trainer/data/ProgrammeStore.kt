package com.elasticninja.trainer.data

import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.upload.OutboxStore
import com.elasticninja.trainer.upload.UploadIdStore
import java.io.File
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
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
 * [root] is app storage (normally [dir]'s parent); temp and quarantined files go to its tmp/ and quarantine/.
 * [onDoneChanged] hears each durable save whose days done differ from the last known (the days-done upload, D46).
 */
class ProgrammeStore(
    private val dir: File,
    fileOps: FileOps = RealFileOps,
    private val root: File = dir.absoluteFile.parentFile ?: dir,
    private val onDoneChanged: (programmeId: String, done: Set<Int>) -> Unit = { _, _ -> },
) {
    private val tmpDir get() = File(root, StorageLayout.TMP_DIR)
    private val quarantineDir get() = File(root, StorageLayout.QUARANTINE_DIR)
    private val files = AtomicFiles(fileOps, File(root, StorageLayout.TMP_DIR))
    private val mutex = Mutex()
    private val writeErrors = WriteErrorEvents()
    val writeError: StateFlow<WriteError?> = writeErrors.flow
    private var swept = false
    /** Programmes whose file exists but could not be read: saving over them would lose it. */
    private val unreadable = mutableSetOf<String>()
    /** The last progress loaded or saved per programme, handed back when a read fails. */
    private val last = mutableMapOf<String, ProgrammeProgress>()
    /** Read failures in a row per programme; at [MAX_READ_FAILURES] the file is quarantined. */
    private val readFailures = mutableMapOf<String, Int>()

    @Serializable
    internal data class Selection(val programmeId: String = "")

    /** The saved choice, or null when none was made (the catalog then picks its default). */
    suspend fun selectedId(): String? = io { readSelection() }

    suspend fun select(programmeId: String): Boolean = io { writeSelection(programmeId) }

    /**
     * The selected entry. With no saved choice, a user with results on the v1 plan stays on it, and that choice
     * is saved (owner default, D14); otherwise the catalog's default, unsaved.
     */
    suspend fun selectedEntry(catalog: ProgrammeCatalog, hasV1Results: Boolean): CatalogEntry = io {
        val saved = readSelection()
        val v1 = catalog.entries.firstOrNull { it.source is CatalogSource.Bundled }
        if (saved == null && hasV1Results && v1 != null) {
            writeSelection(v1.id)
            v1
        } else catalog.selected(saved)
    }

    /** How a load went: read (or no file), [UNREADABLE] (saves blocked), or [SET_ASIDE] (quarantined, fresh record). */
    enum class LoadStatus { OK, UNREADABLE, SET_ASIDE }

    data class LoadOutcome(val progress: ProgrammeProgress, val status: LoadStatus)

    /**
     * Saved progress for [programme], reconciled with its current content; fresh when none. A file that cannot
     * be read right now gives the last known progress and blocks [save] until a later load reads it.
     */
    suspend fun load(programme: Programme): ProgrammeProgress = loadOutcome(programme).progress

    /** [load], plus what happened to the file, reported in the same locked step. */
    suspend fun loadOutcome(programme: Programme): LoadOutcome = io {
        val f = fileFor(programme.id)
        val fresh = ProgrammeProgress(ProgressState(programmeId = programme.id))
        fun ok(p: ProgrammeProgress) = LoadOutcome(p.also { last[programme.id] = it }, LoadStatus.OK)
        fun setAside() = LoadOutcome(fresh.also { last[programme.id] = it }, LoadStatus.SET_ASIDE)
        // Quarantine swallows a failed move: only a file that is really gone counts as set aside; else keep it and block saves.
        fun quarantined(): LoadOutcome {
            AtomicFiles.quarantine(f, quarantineDir)
            if (!f.exists()) {
                forget(listOf(programme.id))
                return setAside()
            }
            unreadable += programme.id
            writeErrors.emit("Couldn't read your progress. Changes won't be saved until it can be read.")
            return LoadOutcome(last[programme.id] ?: fresh, LoadStatus.UNREADABLE)
        }
        if (!f.isFile) {
            forget(listOf(programme.id))
            return@io ok(fresh)
        }
        if (f.length() > MAX_FILE_BYTES) return@io quarantined()
        val text = try {
            files.readText(f)
        } catch (e: Exception) {
            if (e !is java.io.IOException && e !is SecurityException) throw e
            val failures = (readFailures[programme.id] ?: 0) + 1
            // A rename often works when a read doesn't; once moved aside, saving is safe again.
            if (failures >= MAX_READ_FAILURES) AtomicFiles.quarantine(f, quarantineDir)
            if (failures >= MAX_READ_FAILURES && !f.exists()) {
                forget(listOf(programme.id))
                writeErrors.emit("Your saved progress couldn't be read, so it was set aside and a new record started.")
                return@io setAside()
            }
            readFailures[programme.id] = failures
            unreadable += programme.id
            writeErrors.emit("Couldn't read your progress. Changes won't be saved until it can be read.")
            return@io LoadOutcome(last[programme.id] ?: fresh, LoadStatus.UNREADABLE)
        }
        readFailures -= programme.id
        unreadable -= programme.id
        val root = try {
            AppJson.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return@io quarantined()
        }
        ok(ProgressCodec.decode(root, programme))
    }

    /** True once durably saved; false on a write failure or over an unreadable file (see [writeError]). */
    suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean = io {
        if (programme.id in unreadable) {
            writeErrors.emit("Couldn't save: your saved progress could not be read, so it was not overwritten.")
            return@io false
        }
        val saved = write(fileFor(programme.id), ProgressCodec.encode(programme, progress))
        if (saved) {
            val changed = last[programme.id]?.state?.done != progress.state.done
            last[programme.id] = progress
            // Under the lock, so notices keep save order; the listener only posts and never calls back in.
            if (changed) onDoneChanged(programme.id, progress.state.done)
        }
        saved
    }

    /** Deletes one programme's progress (and its leftovers); nothing happens unless [confirm] (D11). */
    suspend fun clear(programmeId: String, confirm: Boolean): Boolean = io {
        if (!confirm) return@io false
        val name = fileFor(programmeId).name
        forget(listOf(programmeId))
        // The file, its quarantined copies and its temp files all start with its name (ids have no '.').
        deleteAll(listOf(dir, quarantineDir, tmpDir).flatMap { d -> d.listFiles { f -> f.name.startsWith(name) }.orEmpty().toList() })
    }

    /** Deletes every programme's progress files and leftovers (not the selection); nothing happens unless [confirm]. */
    suspend fun clearAll(confirm: Boolean): Boolean = io {
        if (!confirm) return@io false
        forget(last.keys.toList() + unreadable + readFailures.keys)
        deleteAll(listOf(dir, quarantineDir, tmpDir).flatMap { d -> d.listFiles { f -> f.name.startsWith(PREFIX) }.orEmpty().toList() })
    }

    /**
     * Plain ids map to `progress-<id>.json`. Any other id is hashed into `progress-~<hex>.json`; '~' is not an
     * id character, so the two forms never collide and no id can name a path.
     */
    internal fun fileFor(programmeId: String): File {
        val safe = if (SAFE_ID.matches(programmeId)) programmeId
        else "~" + MessageDigest.getInstance("SHA-256").digest(programmeId.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) }
        return File(dir, "$PREFIX$safe.json")
    }

    private fun readSelection(): String? {
        val f = File(dir, SELECTION_FILE)
        if (!f.isFile) return null
        return runCatching { AppJson.decodeFromString<Selection>(files.readText(f)).programmeId }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun writeSelection(programmeId: String): Boolean =
        write(File(dir, SELECTION_FILE), AppJson.encodeToString(Selection.serializer(), Selection(programmeId)))

    private fun forget(ids: List<String>) {
        ids.forEach { last -= it; unreadable -= it; readFailures -= it }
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
        val ok = targets.map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
        if (ok) writeErrors.clear() else writeErrors.emit("Couldn't clear your progress (storage not accessible).")
        return ok
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!swept) {
                swept = true
                AtomicFiles.sweepTemp(tmpDir)
            }
            block()
        }
    }

    companion object {
        const val SELECTION_FILE = "selection.json"
        const val PREFIX = "progress-"
        /** Progress for 28 days is a few KB; anything this big is not ours and is quarantined unread. */
        const val MAX_FILE_BYTES = 256 * 1024L
        /** Read failures in a row before an unreadable progress file is moved to quarantine. */
        const val MAX_READ_FAILURES = 3
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

/**
 * "Clear all" like the page's "clear everything" (D11, D14): every v2 progress file (ticks, scores, notes, start
 * date) and the v1 results in user.json, whose start date becomes today, plus the upload [outbox] (D29) and the
 * upload id table [uploadIds] (D28), in which the loaded plan is marked imported again if it came from a file.
 * Event date and overrides stay. Every part is cleared even if an earlier one fails.
 */
suspend fun clearAllProgress(
    store: ProgrammeStore, repository: TrainerRepository, confirm: Boolean, outbox: OutboxStore? = null,
    uploadIds: UploadIdStore? = null,
): Boolean {
    if (!confirm) return false
    val cleared = store.clearAll(confirm = true)
    val outboxCleared = outbox?.clearAll() ?: true
    val idsCleared = uploadIds?.let { ids ->
        val gone = ids.clear()
        val current = repository.data.value?.takeIf { it.user.importId.isNotEmpty() }?.bundle?.programme?.id
        val remarked = current == null || try {
            ids.markImported(current); true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        gone && remarked
    } ?: true
    return repository.clearProgress(confirm = true) && cleared && outboxCleared && idsCleared
}
