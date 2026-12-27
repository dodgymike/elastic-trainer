package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * The "Upload my results" choice, given by one signed-in account (D28, D29). Another account, or nobody, sees it
 * off. Ask only [uploadEnabledFor].
 */
@Serializable
data class UploadSettings(val enabledForUserId: String? = null) {
    fun uploadEnabledFor(userId: String?): Boolean = !userId.isNullOrBlank() && userId == enabledForUserId

    companion object {
        val OFF = UploadSettings()
    }
}

/**
 * [UploadSettings] as one JSON file in [dir] (under noBackupFilesDir, so a new phone starts with uploads off, D29).
 * AppContainer.uploadSettings is the only instance: two would not share the lock or the cache.
 */
class UploadSettingsStore(
    private val dir: File,
    fileOps: FileOps = RealFileOps,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val file get() = File(dir, FILE)
    private val files = AtomicFiles(fileOps, File(dir, TMP_DIR))
    private val mutex = Mutex()
    private var cached: UploadSettings? = null
    private var swept = false

    /** The saved choice; off when missing or unreadable. */
    suspend fun get(): UploadSettings = locked { current() }

    /** Turns uploads on for the signed-in [userId] (nobody signed in: nothing changes). True once durable. */
    suspend fun enable(userId: String): Boolean = locked {
        if (userId.isBlank()) false else save(UploadSettings(enabledForUserId = userId))
    }

    /** Turns uploads off. Queued entries stay, unsent (D29). True once durable. */
    suspend fun disable(): Boolean = locked { save(UploadSettings.OFF) }

    /**
     * The account is gone or was deleted: turns the switch off if it was given for [userId], else leaves it. The
     * outbox purge path calls this (UploadCoordinator, D34). True once durable, or when nothing needed changing.
     */
    suspend fun onAccountRemoved(userId: String): Boolean = locked {
        if (userId.isBlank() || current().enabledForUserId != userId) true else save(UploadSettings.OFF)
    }

    private fun current(): UploadSettings {
        cached?.let { return it }
        val f = file
        val read = if (!f.isFile || f.length() > MAX_FILE_BYTES) UploadSettings.OFF else try {
            AppJson.decodeFromString(UploadSettings.serializer(), files.readText(f))
        } catch (e: java.io.IOException) {
            return UploadSettings.OFF // Unreadable right now: off, and not cached, so a later call tries again.
        } catch (e: SecurityException) {
            return UploadSettings.OFF
        } catch (e: Exception) {
            UploadSettings.OFF // Undecodable: off; the next choice overwrites it.
        }
        return read.also { cached = it }
    }

    private fun save(next: UploadSettings): Boolean = try {
        dir.mkdirs()
        files.write(file, AppJson.encodeToString(UploadSettings.serializer(), next))
        cached = next
        true
    } catch (e: java.io.IOException) {
        false
    } catch (e: SecurityException) {
        false
    }

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!swept) {
                swept = true
                AtomicFiles.sweepTemp(File(dir, TMP_DIR), nowMs())
            }
            block()
        }
    }

    companion object {
        const val DIR = "upload"
        const val FILE = "upload-settings.json"
        const val TMP_DIR = "tmp"
        const val MAX_FILE_BYTES = 4096L

        /** The settings folder under [noBackupDir]; refuses anything under [filesDir] (D29). */
        fun location(noBackupDir: File, filesDir: File): File = noBackupChild(noBackupDir, filesDir, DIR)
    }
}
