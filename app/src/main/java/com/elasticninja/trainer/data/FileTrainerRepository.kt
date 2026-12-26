package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.ProgrammeBundle
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.UserState
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

/**
 * JSON-file repository (D2). [dir] is app storage, [seedJson] returns the bundled programme,
 * [todayEpochDay] is injected for tests.
 */
class FileTrainerRepository(
    private val dir: File,
    private val seedJson: () -> String,
    private val todayEpochDay: () -> Long,
) : TrainerRepository {
    private val _data = MutableStateFlow<AppData?>(null)
    override val data: StateFlow<AppData?> = _data
    private val _writeError = MutableStateFlow<String?>(null)
    override val writeError: StateFlow<String?> = _writeError
    private val mutex = Mutex()

    private val bundleFile get() = File(dir, BUNDLE_FILE)
    private val userFile get() = File(dir, USER_FILE)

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
                overrides = old.user.overrides.filterKeys { it in ids },
                results = old.user.results,
            )
            try {
                replaceBoth(AppJson.encodeToString(bundle), AppJson.encodeToString(user))
            } catch (e: java.io.IOException) {
                return@withLock ImportResult.Invalid(listOf("Could not save the programme: ${e.message}"))
            } catch (e: SecurityException) {
                return@withLock ImportResult.Invalid(listOf("Could not save the programme: ${e.message}"))
            }
            _writeError.value = null
            _data.value = AppData(bundle, user)
            ImportResult.Ok(bundle.exercises.size, bundle.programme.sessions.size)
        }
    }

    override suspend fun setEventDate(epochDay: Long) {
        update { it.copy(user = it.user.copy(eventEpochDay = epochDay)) }
    }

    override suspend fun saveOverride(exerciseId: String, override: TimingOverride) {
        update { d ->
            val old = d.user.overrides[exerciseId]
            val merged = TimingOverride(
                repSeconds = override.repSeconds ?: old?.repSeconds,
                restSeconds = override.restSeconds ?: old?.restSeconds,
            )
            d.copy(user = d.user.copy(overrides = d.user.overrides + (exerciseId to merged)))
        }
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
                _writeError.value = "Couldn't save your progress. Check storage space and try again."
                return@withLock false
            } catch (e: SecurityException) {
                _writeError.value = "Couldn't save your progress (storage not accessible)."
                return@withLock false
            }
            _writeError.value = null
            _data.value = next
            true
        }
    }

    private fun loadLocked(): AppData {
        dir.mkdirs()
        val bundle = readOrQuarantine<ProgrammeBundle>(bundleFile) ?: seedBundle()
        val saved = readOrQuarantine<UserState>(userFile)
        val user = if (saved != null && saved.programmeId == bundle.programme.id) saved
        else freshUser(bundle).copy(
            overrides = saved?.overrides.orEmpty(),
            results = saved?.results.orEmpty(),
        )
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
            _writeError.value = "Couldn't save to storage. Your progress may not be kept."
        } catch (e: SecurityException) {
            _writeError.value = "Couldn't save to storage. Your progress may not be kept."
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

    internal fun writeAtomic(target: File, text: String) {
        val tmp = writeTemp(target, text)
        try {
            moveInto(tmp, target)
        } finally {
            tmp.delete()
        }
    }

    /** Writes [text] to a synced temp file next to [target]. */
    private fun writeTemp(target: File, text: String): File {
        val tmp = File.createTempFile(target.name, ".tmp", target.parentFile)
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        return tmp
    }

    private fun moveInto(tmp: File, target: File) = Files.move(
        tmp.toPath(), target.toPath(),
        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
    )

    /** Stages both files, then moves bundle then user; restores the old bundle if anything fails. */
    private fun replaceBoth(bundleText: String, userText: String) {
        val bundleTmp = writeTemp(bundleFile, bundleText)
        var userTmp: File? = null
        var backup: File? = null
        try {
            userTmp = writeTemp(userFile, userText)
            if (bundleFile.exists()) {
                backup = File.createTempFile(bundleFile.name, ".bak", dir)
                Files.copy(bundleFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            moveInto(bundleTmp, bundleFile)
            try {
                moveInto(userTmp, userFile)
            } catch (e: Exception) {
                if (backup != null) runCatching { moveInto(backup, bundleFile) } else bundleFile.delete()
                throw e
            }
        } finally {
            bundleTmp.delete()
            userTmp?.delete()
            backup?.delete()
        }
    }

    companion object {
        const val SEED_ASSET = "programmes/snowboard-5wk.json"
        const val BUNDLE_FILE = "bundle.json"
        const val USER_FILE = "user.json"
    }
}
