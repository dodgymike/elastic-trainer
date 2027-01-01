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
 * off. Ask only [uploadEnabledFor]. [afterRunForUserId] is that account agreeing that after-run sessions upload too
 * (D42, D44): set by switching on under the new text or by "Keep uploads on"; a file from before has none.
 * [daysDoneForUserId] is that account agreeing that programme days done upload too (D46): only its one-time notice
 * sets it.
 */
@Serializable
data class UploadSettings(
    val enabledForUserId: String? = null,
    val afterRunForUserId: String? = null,
    /** When [afterRunForUserId] agreed: the start-up sweep only takes after-run sessions started since then (D44). */
    val afterRunSinceEpochMs: Long? = null,
    /** The account that agreed to days done uploading (D46). */
    val daysDoneForUserId: String? = null,
    /** When [daysDoneForUserId] agreed: the stamp on the first send of the days already done (D46). */
    val daysDoneAgreedAtEpochMs: Long? = null,
) {
    fun uploadEnabledFor(userId: String?): Boolean = !userId.isNullOrBlank() && userId == enabledForUserId

    /** Uploads are on for [userId] and it has agreed to after-run sessions being sent. */
    fun afterRunEnabledFor(userId: String?): Boolean = uploadEnabledFor(userId) && userId == afterRunForUserId

    /** Uploads are on for [userId] under the old text: the one-time after-run notice is owed (D42). */
    fun afterRunAskFor(userId: String?): Boolean = uploadEnabledFor(userId) && userId != afterRunForUserId

    /** Uploads are on for [userId] and it has agreed to days done being sent (D46). */
    fun daysDoneEnabledFor(userId: String?): Boolean = uploadEnabledFor(userId) && userId == daysDoneForUserId

    /** Uploads are on for [userId] but days done are not agreed: the one-time days-done notice is owed (D46).
     * Callers must also check UploadFeatures.SEND_DAYS_DONE (ET-80 wires it). */
    fun daysDoneAskFor(userId: String?): Boolean = uploadEnabledFor(userId) && userId != daysDoneForUserId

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

    /**
     * Turns uploads on for the signed-in [userId] (nobody signed in: nothing changes). With [afterRun] the switch's
     * text named after-run sessions, so they are agreed too. Only an off-to-on change rebuilds the settings, dropping
     * any days-done agreement (only the notice grants it, D46); already on for [userId] leaves them as they are.
     * True once durable.
     */
    suspend fun enable(userId: String, afterRun: Boolean = UploadFeatures.SEND_ACTIVITY): Boolean = locked {
        if (userId.isBlank()) false else current().uploadEnabledFor(userId) || save(
            UploadSettings(enabledForUserId = userId, afterRunForUserId = userId.takeIf { afterRun }, afterRunSinceEpochMs = nowMs().takeIf { afterRun }),
        )
    }

    /**
     * Sign-in, sign-out or Clear all: the start-up sweep only takes after-run sessions started from now, so nothing done
     * signed out, under another account or before a reset is ever queued for this one (D44). True once durable.
     */
    suspend fun restartAfterRunWindow(): Boolean = locked {
        val c = current()
        if (c.afterRunForUserId == null) true else save(c.copy(afterRunSinceEpochMs = nowMs()))
    }

    /** "Keep uploads on" in the after-run notice: only while uploads are on for [userId]. True once durable. */
    suspend fun acceptAfterRun(userId: String): Boolean = locked {
        val c = current()
        if (!c.uploadEnabledFor(userId)) false
        else c.afterRunEnabledFor(userId) || save(c.copy(afterRunForUserId = userId, afterRunSinceEpochMs = nowMs()))
    }

    /**
     * "Agree" in the days-done notice: only while uploads are on for [userId]. An existing agreement keeps its first
     * time (D46). True once durable.
     */
    suspend fun acceptDaysDone(userId: String): Boolean = locked {
        val c = current()
        if (!c.uploadEnabledFor(userId)) false
        else c.daysDoneEnabledFor(userId) || save(c.copy(daysDoneForUserId = userId, daysDoneAgreedAtEpochMs = nowMs()))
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

    private fun save(next: UploadSettings): Boolean {
        val text = AppJson.encodeToString(UploadSettings.serializer(), next)
        // Checked on write too, so a file this store wrote is never refused on read.
        if (text.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) return false
        return try {
            dir.mkdirs()
            files.write(file, text)
            cached = next
            true
        } catch (e: java.io.IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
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
