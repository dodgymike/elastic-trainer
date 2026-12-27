package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.UserState
import com.elasticninja.trainer.engine.SessionPlanner
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * JSON-file repository (D2). [dir] is app storage, [seedJson] returns the bundled programme,
 * [todayEpochDay] and [fileOps] are injected for tests. [recordImport] gets an imported plan's programme id before
 * the import commits (D28: its ids must never upload raw); if it throws, the import is refused. [onResultSaved] runs
 * after a result is durably saved (the upload queue, D34); if it throws, the save still counts.
 */
class FileTrainerRepository(
    private val dir: File,
    private val seedJson: () -> String,
    private val todayEpochDay: () -> Long,
    fileOps: FileOps = RealFileOps,
    private val recordImport: suspend (programmeId: String) -> Unit = {},
    private val onResultSaved: suspend (SessionResult) -> Unit = {},
) : TrainerRepository {
    private val _data = MutableStateFlow<AppData?>(null)
    override val data: StateFlow<AppData?> = _data
    private val writeErrors = WriteErrorEvents()
    override val writeError: StateFlow<WriteError?> = writeErrors.flow
    private val files = AtomicFiles(fileOps, File(dir, StorageLayout.TMP_DIR))
    private val quarantineDir get() = File(dir, StorageLayout.QUARANTINE_DIR)
    private val mutex = Mutex()

    private val bundleFile get() = File(dir, BUNDLE_FILE)
    private val userFile get() = File(dir, USER_FILE)
    private val journalFile get() = File(dir, IMPORT_JOURNAL)

    override suspend fun load(): Unit = withContext(Dispatchers.IO) {
        mutex.withLock { loadLocked() }
    }

    override suspend fun importBundle(json: String): ImportResult = withContext(Dispatchers.IO) {
        val (bundle, errors) = BundleValidator.validate(json)
        if (bundle == null) return@withContext ImportResult.Invalid(errors)
        mutex.withLock {
            val old = _data.value ?: loadLocked()
            val user = freshUser(bundle).copy(
                overrides = keptOverrides(old.user.overrides, old.bundle.programme.id, bundle),
                results = old.user.results,
                name = old.user.name,
                keepScreenOn = old.user.keepScreenOn,
                timerNoticeAsked = old.user.timerNoticeAsked,
                importId = UUID.randomUUID().toString(),
            )
            try {
                recordImport(bundle.programme.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock saveFailed(e, "record")
            }
            try {
                commitImport(ImportJournal(bundle, user))
            } catch (e: java.io.IOException) {
                return@withLock saveFailed(e)
            } catch (e: SecurityException) {
                return@withLock saveFailed(e)
            }
            writeErrors.clear()
            _data.value = AppData(bundle, user)
            ImportResult.Ok(bundle.exercises.size, bundle.programme.sessions.size)
        }
    }

    override suspend fun markTimerNoticeAsked(): Boolean =
        update { it.copy(user = it.user.copy(timerNoticeAsked = true)) }

    override suspend fun setEventDate(epochDay: Long) {
        update { it.copy(user = it.user.copy(eventEpochDay = epochDay)) }
    }

    override suspend fun saveOverride(programmeId: String, exerciseId: String, override: TimingOverride): Boolean =
        update { d ->
            // The first keyed write inherits the bare v1 value field by field (SessionPlanner.override merges both).
            val old = SessionPlanner.override(d.user.overrides, programmeId, exerciseId)
            val merged = TimingOverride(
                repSeconds = override.repSeconds ?: old?.repSeconds,
                restSeconds = override.restSeconds ?: old?.restSeconds,
            )
            val key = SessionPlanner.overrideKey(programmeId, exerciseId)
            d.copy(user = d.user.copy(overrides = d.user.overrides + (key to merged)))
        }

    override suspend fun clearProgress(confirm: Boolean): Boolean {
        if (!confirm) return false
        // ET-52: like the page's "clear everything"; the event date and the overrides (preferences) stay.
        // A leftover that will not delete is reported via writeError only; the clear itself still succeeded.
        return update(after = { deleteLeftovers(); true }) { d ->
            d.copy(user = d.user.copy(results = emptyList(), startEpochDay = todayEpochDay()))
        }
    }

    override suspend fun setName(name: String): Boolean {
        val clean = UserPrefs.cleanName(name)
        return update { it.copy(user = it.user.copy(name = clean)) }
    }

    override suspend fun setKeepScreenOn(on: Boolean): Boolean = update { it.copy(user = it.user.copy(keepScreenOn = on)) }

    /** Old copies of user state that could bring cleared results back: quarantined copies, temp files, journals. */
    private fun deleteLeftovers(): Boolean {
        val quarantined = quarantineDir.listFiles { f ->
            f.name.startsWith("$USER_FILE.corrupt-") || f.name.startsWith("$IMPORT_JOURNAL.corrupt-")
        }.orEmpty().toList()
        val temps = File(dir, StorageLayout.TMP_DIR)
            .listFiles { f -> f.name.startsWith(USER_FILE) || f.name.startsWith(IMPORT_JOURNAL) }.orEmpty().toList()
        val ok = (quarantined + temps + journalFile).map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
        if (!ok) writeErrors.emit("Couldn't remove every old copy of your progress (storage not accessible).")
        return ok
    }

    override suspend fun recordResult(result: SessionResult): Boolean {
        val saved = update { d ->
            val kept = d.user.results.filterNot { it.id == result.id }
            d.copy(user = d.user.copy(results = kept + result))
        }
        if (saved) try {
            onResultSaved(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Not queued for upload; the result itself is saved.
        }
        return saved
    }

    /** Applies [transform], persists the user file, publishes, then runs [after] under the same lock. */
    /** Returns true if the change was persisted and published and [after] succeeded. */
    private suspend fun update(after: () -> Boolean = { true }, transform: (AppData) -> AppData): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _data.value ?: loadLocked()
            val next = transform(current)
            try {
                writeAtomic(userFile, AppJson.encodeToString(next.user))
            } catch (e: java.io.IOException) {
                writeErrors.emit("Couldn't save your progress. Check storage space and try again.")
                return@withLock false
            } catch (e: SecurityException) {
                writeErrors.emit("Couldn't save your progress (storage not accessible).")
                return@withLock false
            }
            writeErrors.clear()
            _data.value = next
            after()
        }
    }

    private fun loadLocked(): AppData {
        dir.mkdirs()
        AtomicFiles.sweepTemp(File(dir, StorageLayout.TMP_DIR))
        replayImport()
        val bundle = readOrQuarantine<ProgrammeBundle>(bundleFile) ?: seedBundle()
        val saved = readOrQuarantine<UserState>(userFile)
        val kept = if (saved != null && saved.programmeId == bundle.programme.id) saved
        else freshUser(bundle).copy(
            overrides = saved?.overrides.orEmpty(),
            results = saved?.results.orEmpty(),
            name = saved?.name.orEmpty(),
            keepScreenOn = saved?.keepScreenOn ?: true,
            timerNoticeAsked = saved?.timerNoticeAsked ?: false,
        )
        val migrated = V1Migration.migrate(kept, bundle.programme.id)
        // A hand-edited or restored file may hold characters the settings field would never save (D21).
        val user = migrated.copy(name = UserPrefs.cleanName(migrated.name))
        if (!userFile.exists() || user != saved) bestEffortWrite(userFile, AppJson.encodeToString(user))
        return AppData(bundle, user).also { _data.value = it }
    }

    private fun seedBundle(): ProgrammeBundle {
        val seed = AppJson.decodeFromString<ProgrammeBundle>(seedJson())
        bestEffortWrite(bundleFile, AppJson.encodeToString(seed))
        return seed
    }

    /** Used while loading: a failed write must not stop the app from starting. */
    private fun bestEffortWrite(target: File, text: String) {
        try {
            writeAtomic(target, text)
        } catch (e: java.io.IOException) {
            writeErrors.emit("Couldn't save to storage. Your progress may not be kept.")
        } catch (e: SecurityException) {
            writeErrors.emit("Couldn't save to storage. Your progress may not be kept.")
        }
    }

    internal fun freshUser(bundle: ProgrammeBundle): UserState {
        val today = todayEpochDay()
        return UserState(
            programmeId = bundle.programme.id,
            startEpochDay = today,
            eventEpochDay = today + bundle.programme.weeks * 7L,
        )
    }

    /** Reads [file]; a corrupt file is moved to quarantine/ as <name>.corrupt-<epochMillis> and treated as missing. */
    private inline fun <reified T> readOrQuarantine(file: File): T? {
        if (!file.exists()) return null
        return try {
            AppJson.decodeFromString<T>(file.readText())
        } catch (e: Exception) {
            AtomicFiles.quarantine(file, quarantineDir)
            null
        }
    }

    internal fun writeAtomic(target: File, text: String) = files.write(target, text)

    /**
     * ET-19: the journal's single rename is the commit point. Before it the old programme stands; after it a
     * crash is finished by [replayImport] on the next load, so the dates never reset half way.
     */
    private fun commitImport(journal: ImportJournal) {
        val oldBundle = bundleFile.takeIf { it.isFile }?.let { files.readText(it) }
        val oldUser = userFile.takeIf { it.isFile }?.let { files.readText(it) }
        val text = AppJson.encodeToString(journal.copy(priorUserHash = hashOf(oldUser)))
        if (!journalFits(text)) throw ImportTooLargeException()
        files.write(journalFile, text)
        try {
            applyJournal(journal)
        } catch (e: Exception) {
            // Undo in place. Only a full undo may drop the journal; otherwise the next start finishes the import.
            val restored = listOf(
                runCatching { if (oldBundle != null) files.write(bundleFile, oldBundle) else files.deleteOrThrow(bundleFile) },
                runCatching { if (oldUser != null) files.write(userFile, oldUser) else files.deleteOrThrow(userFile) },
            ).all { it.isSuccess }
            if (!restored || runCatching { files.deleteOrThrow(journalFile) }.isFailure) {
                throw ImportPendingException(e)
            }
            throw e
        }
        // A journal left behind here is harmless: user.json carries its importId, so it is never re-applied.
        runCatching { files.delete(journalFile) }
    }

    private fun applyJournal(journal: ImportJournal) {
        files.write(bundleFile, AppJson.encodeToString(journal.bundle))
        files.write(userFile, AppJson.encodeToString(journal.user))
    }

    /**
     * Finishes a committed import only while user.json is exactly as it was at commit time. Once the import
     * is in (same importId) or anything was saved since, the journal is stale and is just deleted.
     */
    private fun replayImport() {
        if (!journalFile.exists()) return
        // A read failure leaves the journal for the next start; only an oversize, undecodable or invalid one is quarantined.
        val text = try {
            if (journalFile.length() > MAX_JOURNAL_BYTES) null else files.readText(journalFile)
        } catch (e: java.io.IOException) {
            writeErrors.emit(REPLAY_RETRY)
            return
        } catch (e: SecurityException) {
            writeErrors.emit(REPLAY_RETRY)
            return
        }
        val journal = text?.takeIf { journalFits(it) }
            ?.let { runCatching { AppJson.decodeFromString<ImportJournal>(it) }.getOrNull() }
            ?.takeIf { BundleValidator.validate(AppJson.encodeToString(it.bundle)).first != null }
        if (journal == null) {
            AtomicFiles.quarantine(journalFile, quarantineDir)
            return
        }
        try {
            val currentText = userFile.takeIf { it.isFile }?.let { files.readText(it) }
            val current = currentText?.let { runCatching { AppJson.decodeFromString<UserState>(it) }.getOrNull() }
            val applied = journal.user.importId.isNotEmpty() && current?.importId == journal.user.importId
            if (!applied && hashOf(currentText) == journal.priorUserHash) applyJournal(journal)
            files.deleteOrThrow(journalFile)
        } catch (e: java.io.IOException) {
            writeErrors.emit(REPLAY_RETRY)
        } catch (e: SecurityException) {
            writeErrors.emit(REPLAY_RETRY)
        }
    }

    /**
     * ET-29 (b): overrides of the outgoing and incoming v1 programme (and bare v1 ids) are kept only for exercises
     * the new bundle has. Other programmes' keys (e.g. the 28-day plan's) are not this import's business.
     */
    private fun keptOverrides(overrides: Map<String, TimingOverride>, oldId: String, bundle: ProgrammeBundle): Map<String, TimingOverride> {
        val ids = bundle.exercises.map { it.id }.toSet()
        val v1 = setOf(oldId, bundle.programme.id)
        return overrides.filterKeys { key ->
            val v1Key = V1Migration.isBare(key) || key.substringBefore(':') in v1
            !v1Key || key.substringAfter(':') in ids
        }
    }

    /** Everything an import writes, as one file. */
    @Serializable
    internal data class ImportJournal(
        val bundle: ProgrammeBundle,
        val user: UserState,
        /** SHA-256 of user.json when the import committed ("none" if absent). */
        val priorUserHash: String = "",
    )

    companion object {
        const val SEED_ASSET = "programmes/snowboard-5wk.json"
        const val BUNDLE_FILE = "bundle.json"
        const val USER_FILE = "user.json"
        const val IMPORT_JOURNAL = "import.journal"
        /** The bundle limit (up to 3 UTF-8 bytes a char) plus 1 MB for the user state; checked at write and replay. */
        const val MAX_JOURNAL_BYTES = BundleValidator.MAX_CHARS * 3 + 1024 * 1024
        /** Fixed wording, read after "Import failed: ". Exception text can hold a storage path, so it never shows. */
        internal const val IMPORT_SAVE_FAILED = "the plan couldn't be saved. Try again."
        internal const val IMPORT_PENDING = "the plan couldn't be saved yet; it may finish the next time the app starts."
        internal const val IMPORT_TOO_LARGE = "the plan and your history are too large to save."
        private const val LOG_TAG = "TrainerData"

        /** Logs a fixed [reason] only (no message, no path, no class name: release builds obfuscate those). */
        internal fun saveFailed(e: Throwable, reason: String? = null): ImportResult.Invalid {
            val (why, text) = when (e) {
                is ImportPendingException -> "pending" to IMPORT_PENDING
                is ImportTooLargeException -> "too_large" to IMPORT_TOO_LARGE
                is SecurityException -> "security" to IMPORT_SAVE_FAILED
                else -> (reason ?: "io") to IMPORT_SAVE_FAILED
            }
            runCatching { android.util.Log.w(LOG_TAG, "import save failed: $why") }
            return ImportResult.Invalid(listOf(text))
        }
        internal class ImportTooLargeException : java.io.IOException("too large")
        internal class ImportPendingException(cause: Throwable) : java.io.IOException("import pending", cause)
        internal const val REPLAY_RETRY = "Couldn't finish importing the programme. It will be retried next time."

        /** The one journal size check: the UTF-8 encoding of [text] is at most [MAX_JOURNAL_BYTES]. */
        internal fun journalFits(text: String): Boolean = text.toByteArray(Charsets.UTF_8).size <= MAX_JOURNAL_BYTES

        internal fun hashOf(text: String?): String = if (text == null) "none"
        else MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}
