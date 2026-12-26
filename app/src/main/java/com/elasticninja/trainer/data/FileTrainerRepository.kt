package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.UserState
import com.elasticninja.trainer.engine.SessionPlanner
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
 * [todayEpochDay] and [fileOps] are injected for tests.
 */
class FileTrainerRepository(
    private val dir: File,
    private val seedJson: () -> String,
    private val todayEpochDay: () -> Long,
    fileOps: FileOps = RealFileOps,
) : TrainerRepository {
    private val _data = MutableStateFlow<AppData?>(null)
    override val data: StateFlow<AppData?> = _data
    private val writeErrors = WriteErrorEvents()
    override val writeError: StateFlow<WriteError?> = writeErrors.flow
    private val files = AtomicFiles(fileOps)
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
            val ids = bundle.exercises.map { it.id }.toSet()
            val user = freshUser(bundle).copy(
                // Keys are "programme:exercise" (or a bare v1 id); keep those naming an exercise still present.
                overrides = old.user.overrides.filterKeys { it.substringAfter(':') in ids },
                results = old.user.results,
            )
            try {
                commitImport(ImportJournal(bundle, user))
            } catch (e: java.io.IOException) {
                return@withLock ImportResult.Invalid(listOf("Could not save the programme: ${e.message}"))
            } catch (e: SecurityException) {
                return@withLock ImportResult.Invalid(listOf("Could not save the programme: ${e.message}"))
            }
            writeErrors.clear()
            _data.value = AppData(bundle, user)
            ImportResult.Ok(bundle.exercises.size, bundle.programme.sessions.size)
        }
    }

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

    override suspend fun recordResult(result: SessionResult): Boolean = update { d ->
        val kept = d.user.results.filterNot { it.id == result.id }
        d.copy(user = d.user.copy(results = kept + result))
    }

    /** Applies [transform], persists the user file, then publishes. */
    /** Returns true if the change was persisted and published. */
    private suspend fun update(transform: (AppData) -> AppData): Boolean = withContext(Dispatchers.IO) {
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
            true
        }
    }

    private fun loadLocked(): AppData {
        dir.mkdirs()
        replayImport()
        val bundle = readOrQuarantine<ProgrammeBundle>(bundleFile) ?: seedBundle()
        val saved = readOrQuarantine<UserState>(userFile)
        val kept = if (saved != null && saved.programmeId == bundle.programme.id) saved
        else freshUser(bundle).copy(
            overrides = saved?.overrides.orEmpty(),
            results = saved?.results.orEmpty(),
        )
        val user = V1Migration.migrate(kept, bundle.programme.id)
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

    /** Reads [file]; a corrupt file is renamed to *.corrupt-<epochMillis> and treated as missing. */
    private inline fun <reified T> readOrQuarantine(file: File): T? {
        if (!file.exists()) return null
        return try {
            AppJson.decodeFromString<T>(file.readText())
        } catch (e: Exception) {
            runCatching {
                Files.move(
                    file.toPath(), File("${file.path}.corrupt-${System.currentTimeMillis()}").toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            null
        }
    }

    internal fun writeAtomic(target: File, text: String) = files.write(target, text)

    /**
     * ET-19: the journal's single rename is the commit point. Before it the old programme stands; after it a
     * crash is finished by [replayImport] on the next load, so the dates never reset half way.
     */
    private fun commitImport(journal: ImportJournal) {
        val oldBundle = bundleFile.takeIf { it.isFile }?.readText()
        val oldUser = userFile.takeIf { it.isFile }?.readText()
        files.write(journalFile, AppJson.encodeToString(journal))
        try {
            applyJournal(journal)
        } catch (e: Exception) {
            // Undo in place, then drop the journal, so the next load does not finish an import reported as failed.
            runCatching { if (oldBundle != null) files.write(bundleFile, oldBundle) else files.delete(bundleFile) }
            runCatching { if (oldUser != null) files.write(userFile, oldUser) else files.delete(userFile) }
            runCatching { files.delete(journalFile) }
            throw e
        }
        files.delete(journalFile)
    }

    private fun applyJournal(journal: ImportJournal) {
        files.write(bundleFile, AppJson.encodeToString(journal.bundle))
        files.write(userFile, AppJson.encodeToString(journal.user))
    }

    /** Finishes an import that was committed but not fully applied. */
    private fun replayImport() {
        val journal = readOrQuarantine<ImportJournal>(journalFile) ?: return
        try {
            applyJournal(journal)
            files.delete(journalFile)
        } catch (e: java.io.IOException) {
            writeErrors.emit("Couldn't finish importing the programme. It will be retried next time.")
        } catch (e: SecurityException) {
            writeErrors.emit("Couldn't finish importing the programme. It will be retried next time.")
        }
    }

    /** Everything an import writes, as one file. */
    @Serializable
    internal data class ImportJournal(val bundle: ProgrammeBundle, val user: UserState)

    companion object {
        const val SEED_ASSET = "programmes/snowboard-5wk.json"
        const val BUNDLE_FILE = "bundle.json"
        const val USER_FILE = "user.json"
        const val IMPORT_JOURNAL = "import.journal"
    }
}
