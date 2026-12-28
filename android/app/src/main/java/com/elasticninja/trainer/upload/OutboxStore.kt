package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The outbox as one JSON file in [dir] (under noBackupFilesDir, D29), written atomically. Its temp and quarantined
 * copies stay inside [dir] too, so [clearAll] removes every trace. [nowMs] and [random] are injected for tests.
 * AppContainer.outbox is the only instance: two would not share the lock or the cache.
 */
class OutboxStore(
    private val dir: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    fileOps: FileOps = RealFileOps,
) {
    private val file get() = File(dir, FILE)
    private val tmpDir get() = File(dir, TMP_DIR)
    private val files = AtomicFiles(fileOps, File(dir, TMP_DIR))
    private val mutex = Mutex()
    private var cached: OutboxState? = null

    /** The saved outbox; empty while the file cannot be read. */
    suspend fun state(): OutboxState = locked { current() ?: OutboxState() }

    suspend fun pendingFor(userId: String): List<OutboxEntry> = locked { Outbox.pendingFor(current() ?: OutboxState(), userId) }

    suspend fun dueFor(userId: String, consent: UploadSettings): List<OutboxEntry> =
        locked { Outbox.dueFor(current() ?: OutboxState(), userId, consent, nowMs()) }

    /** True once durable (or when nothing needed queuing). */
    suspend fun enqueue(resultId: String, userId: String?, consent: UploadSettings): Boolean =
        update { Outbox.enqueue(it, resultId, userId, consent, nowMs()) }

    /** [Outbox.enqueueOnce]: true once durable (or when nothing needed queuing). */
    suspend fun enqueueOnce(resultId: String, userId: String?, consent: UploadSettings): Boolean =
        update { Outbox.enqueueOnce(it, resultId, userId, consent, nowMs()) }

    /** [Outbox.markDecided]: true once durable. */
    suspend fun markDecided(resultId: String): Boolean = update { Outbox.markDecided(it, resultId) }

    /** Applies [outcome]; null if the new state could not be saved (the uploader should stop). */
    suspend fun onOutcome(userId: String, resultIds: Collection<String>, outcome: UploadOutcome, refreshed: Boolean = false): UploadSignal? =
        locked {
            val old = current() ?: return@locked null
            val step = Outbox.onOutcome(old, userId, resultIds, outcome, nowMs(), random, refreshed)
            if (save(step.state)) step.signal else null
        }

    /**
     * Reads, applies [change] and saves in one step under the lock (the runner's OutboxSaver). The state saved (or
     * unchanged), or null if the file cannot be read or the change could not be saved.
     */
    suspend fun apply(change: (OutboxState) -> OutboxState): OutboxState? = locked {
        val old = current() ?: return@locked null
        val next = change(old)
        if (next == old || save(next)) next else null
    }

    suspend fun signOut(userId: String): Boolean = update { Outbox.signOut(it, userId, nowMs()) }
    suspend fun signIn(userId: String): Boolean = update { Outbox.signIn(it, userId) }
    suspend fun releaseStorageFull(): Boolean = update { Outbox.releaseStorageFull(it) }
    suspend fun accountGone(userId: String): Boolean = update { Outbox.accountGone(it, userId) }
    suspend fun accountDeleted(userId: String): Boolean = update { Outbox.accountDeleted(it, userId) }
    suspend fun purgeExpired(): Boolean = update { Outbox.purgeExpired(it, nowMs()) }

    /**
     * "Clear all progress": deletes the outbox file and its temp and quarantined copies. If the file won't delete it
     * is overwritten empty. The cache empties only once the file is gone or empty. True once every copy is gone.
     */
    suspend fun clearAll(): Boolean = locked {
        val main = file
        val leftovers = listOf(dir, tmpDir, File(dir, QUARANTINE_DIR))
            .flatMap { d -> d.listFiles { f -> f.isFile && f != main }.orEmpty().toList() }
        val leftoversGone = leftovers.map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
        val mainGone = runCatching { files.delete(main) }.getOrDefault(false)
        // The after-run memory goes too, so the start-up sweep takes nothing from before now (D44).
        val reset = OutboxState(resetAtEpochMs = nowMs())
        if (mainGone) cached = reset
        val emptied = mainGone || save(reset)
        emptied && leftoversGone
    }

    /** False when the change could not be saved, or the file cannot be read (saving would overwrite it). */
    private suspend fun update(transform: (OutboxState) -> OutboxState): Boolean = locked {
        val old = current() ?: return@locked false
        val next = transform(old)
        next == old || save(next)
    }

    private fun save(next: OutboxState): Boolean = try {
        dir.mkdirs()
        files.write(file, AppJson.encodeToString(OutboxState.serializer(), next))
        cached = next
        true
    } catch (e: java.io.IOException) {
        false
    } catch (e: SecurityException) {
        false
    }

    /**
     * Missing means empty; an oversize or undecodable file is set aside in quarantine/ and treated as empty.
     * Null when the file exists but cannot be read right now; nothing is cached, so a later call tries again.
     */
    private fun current(): OutboxState? {
        cached?.let { return it }
        AtomicFiles.sweepTemp(tmpDir, nowMs())
        val f = file
        val quarantine = File(dir, QUARANTINE_DIR)
        // Missing with a set-aside copy: the after-run memory was lost, so count from now (fail closed, D44).
        val read = if (!f.isFile) {
            if (quarantine.listFiles().isNullOrEmpty()) OutboxState() else OutboxState(resetAtEpochMs = nowMs())
        } else try {
            if (f.length() > MAX_FILE_BYTES) throw IllegalStateException("oversize")
            AppJson.decodeFromString(OutboxState.serializer(), files.readText(f))
        } catch (e: java.io.IOException) {
            return null
        } catch (e: SecurityException) {
            return null
        } catch (e: Exception) {
            AtomicFiles.quarantine(f, quarantine, nowMs())
            return OutboxState(resetAtEpochMs = nowMs()).also { if (!save(it)) cached = it }
        }
        return read.also { cached = it }
    }

    private suspend fun <T> locked(block: () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    companion object {
        const val DIR = "outbox"
        const val FILE = "outbox.json"
        const val TMP_DIR = "tmp"
        const val QUARANTINE_DIR = "quarantine"
        /** Thousands of entries are well under this. */
        const val MAX_FILE_BYTES = 2L * 1024 * 1024

        /**
         * The outbox folder under [noBackupDir]. It holds account ids that mean nothing on another phone, so it must
         * never sit under [filesDir], where the backup rules apply (D29).
         */
        fun location(noBackupDir: File, filesDir: File): File = noBackupChild(noBackupDir, filesDir, DIR)
    }
}

/** [name] under [noBackupDir]; throws if that is under [filesDir], where the backup rules apply (D29). */
internal fun noBackupChild(noBackupDir: File, filesDir: File, name: String): File {
    val child = File(noBackupDir, name).canonicalFile
    require(!child.toPath().startsWith(filesDir.canonicalFile.toPath())) { "Upload data must not be under filesDir" }
    return child
}
