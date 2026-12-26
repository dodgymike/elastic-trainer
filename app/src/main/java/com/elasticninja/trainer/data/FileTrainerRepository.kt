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
                writeAtomic(bundleFile, AppJson.encodeToString(bundle))
                writeAtomic(userFile, AppJson.encodeToString(user))
            } catch (e: java.io.IOException) {
                return@withLock ImportResult.Invalid(listOf("Could not save the programme: ${e.message}"))
            }
            _data.value = AppData(bundle, user)
            ImportResult.Ok(bundle.exercises.size, bundle.programme.sessions.size)
        }
    }

    override suspend fun setEventDate(epochDay: Long) =
        update { it.copy(user = it.user.copy(eventEpochDay = epochDay)) }

    override suspend fun saveOverride(exerciseId: String, override: TimingOverride) = update { d ->
        val old = d.user.overrides[exerciseId]
        val merged = TimingOverride(
            repSeconds = override.repSeconds ?: old?.repSeconds,
            restSeconds = override.restSeconds ?: old?.restSeconds,
        )
        d.copy(user = d.user.copy(overrides = d.user.overrides + (exerciseId to merged)))
    }

    override suspend fun recordResult(result: SessionResult) = update { d ->
        val kept = d.user.results.filterNot { it.id == result.id }
        d.copy(user = d.user.copy(results = kept + result))
    }

    /** Applies [transform], persists the user file, then publishes. */
    private suspend fun update(transform: (AppData) -> AppData) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = _data.value ?: loadLocked()
            val next = transform(current)
            writeAtomic(userFile, AppJson.encodeToString(next.user))
            _data.value = next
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
        if (!userFile.exists() || user != saved) writeAtomic(userFile, AppJson.encodeToString(user))
        return AppData(bundle, user).also { _data.value = it }
    }

    private fun seedBundle(): ProgrammeBundle {
        val seed = AppJson.decodeFromString<ProgrammeBundle>(seedJson())
        writeAtomic(bundleFile, AppJson.encodeToString(seed))
        return seed
    }

    internal fun freshUser(bundle: ProgrammeBundle): UserState {
        val today = todayEpochDay()
        return UserState(
            programmeId = bundle.programme.id,
            startEpochDay = today,
            eventEpochDay = today + bundle.programme.weeks * 7L,
        )
    }

    /** Reads [file]; a corrupt file is renamed to *.corrupt and treated as missing. */
    private inline fun <reified T> readOrQuarantine(file: File): T? {
        if (!file.exists()) return null
        return try {
            AppJson.decodeFromString<T>(file.readText())
        } catch (e: Exception) {
            runCatching {
                Files.move(
                    file.toPath(), File(file.path + ".corrupt").toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            null
        }
    }

    internal fun writeAtomic(target: File, text: String) {
        val tmp = File.createTempFile(target.name, ".tmp", target.parentFile)
        try {
            tmp.writeText(text)
            Files.move(
                tmp.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            tmp.delete()
        }
    }

    companion object {
        const val SEED_ASSET = "programmes/snowboard-5wk.json"
        const val BUNDLE_FILE = "bundle.json"
        const val USER_FILE = "user.json"
    }
}
