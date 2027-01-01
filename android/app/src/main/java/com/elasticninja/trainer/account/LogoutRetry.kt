package com.elasticninja.trainer.account

import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.RealFileOps
import java.io.File
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

/**
 * An old refresh token kept only to retry `POST /v1/auth/logout`, when it was kept ([sinceEpochMs]) and how many
 * retries it has had (D34).
 */
@Serializable
data class PendingLogout(val refreshToken: String, val sinceEpochMs: Long, val attempts: Int = 0) {
    override fun toString() = "PendingLogout(attempts=$attempts)"
}

/** Logouts waiting to be retried, oldest first; one per token family. */
interface PendingLogoutStore {
    /** Empty when there are none or the file cannot be read (then it is deleted). */
    fun load(): List<PendingLogout>
    /** An empty list deletes the file. */
    fun save(pending: List<PendingLogout>)
}

/**
 * One encrypted file, [FILE] in [dir] (noBackupFilesDir in the app, never backed up), sealed with [cipher] (its own
 * Keystore key, so destroying the account key leaves it alone). Anything unreadable is deleted.
 */
class FilePendingLogoutStore(private val dir: File, private val cipher: TokenCipher, ops: FileOps = RealFileOps) : PendingLogoutStore {
    private val files = AtomicFiles(ops)
    private val file get() = File(dir, FILE)
    private val serializer = ListSerializer(PendingLogout.serializer())

    override fun load(): List<PendingLogout> {
        val f = file
        if (!f.isFile) return emptyList()
        val list = if (f.length() > MAX_FILE_BYTES) null else try {
            val plain = cipher.decrypt(Base64.getDecoder().decode(files.readText(f).trim()))
            AuthApi.json.decodeFromString(serializer, plain.toString(Charsets.UTF_8))
                .takeIf { l -> l.all { AuthApi.validToken(it.refreshToken) && it.attempts >= 0 } }
        } catch (e: Exception) {
            null
        }
        if (list == null) runCatching { files.delete(f) }
        return list.orEmpty().takeLast(LogoutRetry.MAX_PENDING) // the newest
    }

    override fun save(pending: List<PendingLogout>) {
        if (pending.isEmpty()) {
            try {
                files.deleteOrThrow(file)
            } catch (e: Exception) {
                runCatching { cipher.destroyKey() } // a leftover file then fails to decrypt and load() removes it
            }
            return
        }
        dir.mkdirs()
        val plain = AuthApi.json.encodeToString(serializer, pending).toByteArray(Charsets.UTF_8)
        files.write(file, Base64.getEncoder().encodeToString(cipher.encrypt(plain)))
    }

    companion object {
        const val FILE = "logout-pending.v1"
        const val KEY_ALIAS = "et_logout_v1"
        /** Ten sealed entries are a few KB; anything larger is not ours. */
        const val MAX_FILE_BYTES = 64L * 1024
    }
}

/** The background job that retries the logout (WorkManager in the app). */
interface LogoutScheduler {
    /** [keep]: leave a job already scheduled or running alone, else replace it after the current one. */
    fun schedule(delayMs: Long, keep: Boolean = false)
}

/** What [AccountSession] needs: keep a token whose logout was not confirmed. */
fun interface PendingLogouts {
    suspend fun pend(refreshToken: String, retryAfterMs: Long?)
}

val NoPendingLogouts = PendingLogouts { _, _ -> }

/**
 * Retries logouts the server could not confirm (503, 429 or a bare 403, 5xx or no reply), each at most [MAX_ATTEMPTS]
 * times, waiting for Retry-After or a doubling backoff. A token is deleted only on success, on a 401 or any other final
 * answer, after its last attempt, or once older than [MAX_AGE_MS] (its family has ended by then): it survives a new
 * sign-in and Clear all, since each logout revokes only its own family. The lock is never held across a request, so
 * signing out never waits on the network. Never logs a token or a reply. No Android imports.
 */
class LogoutRetry(
    private val store: PendingLogoutStore,
    private val api: AuthApi,
    private val scheduler: LogoutScheduler,
    private val nowMs: () -> Long,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) : PendingLogouts {
    private val mutex = Mutex()

    override suspend fun pend(refreshToken: String, retryAfterMs: Long?) = mutex.withLock {
        val kept = current().filter { it.refreshToken != refreshToken }.takeLast(MAX_PENDING - 1)
        if (!disk { store.save(kept + PendingLogout(refreshToken, nowMs())) }) return@withLock
        scheduler.schedule(delay(0, retryAfterMs))
    }

    /** At app start: make sure a job exists while anything is pending (WorkManager may not have been ready). */
    suspend fun resume() = mutex.withLock {
        if (current().isNotEmpty()) scheduler.schedule(0, keep = true)
    }

    /**
     * One pass over every pending logout (the job): requests go out without the lock, then each answer is applied
     * to the entries saved by then, so one added meanwhile is kept. True when nothing is left to retry.
     */
    suspend fun runOnce(): Boolean {
        val snapshot = mutex.withLock { current() }
        val answers = snapshot.associate { it.refreshToken to api.logout(it.refreshToken) }
        return mutex.withLock {
            val left = ArrayList<PendingLogout>()
            var wait: Long? = null
            for (p in current()) {
                val r = answers[p.refreshToken]
                if (r == null) { // added during this pass: its own pend scheduled a job
                    left += p
                    continue
                }
                val retryAfter = when {
                    r is ApiResult.NoReply -> null
                    r is ApiResult.RateLimited -> r.retryAfterMs
                    r is ApiResult.Failed && r.status in 500..599 -> r.retryAfterMs
                    else -> continue // 204, 401 or another answer: done with this token
                }
                val attempts = p.attempts + 1
                if (attempts >= MAX_ATTEMPTS) continue
                left += p.copy(attempts = attempts)
                wait = maxOf(wait ?: 0L, delay(attempts, retryAfter))
            }
            if (!disk { store.save(left) }) return@withLock true
            wait?.let { scheduler.schedule(it) }
            left.isEmpty()
        }
    }

    /**
     * The saved entries without those older than [MAX_AGE_MS] (removed from the file too). A time later than now (the
     * clock went back) becomes now, as in Outbox.purgeExpired, so the 60 days count from here. Call under the lock.
     */
    private suspend fun current(): List<PendingLogout> {
        val all = withContext(io) { runCatching { store.load() }.getOrDefault(emptyList()) }
        val now = nowMs()
        val fresh = all.map { if (it.sinceEpochMs > now) it.copy(sinceEpochMs = now) else it }
            .filter { now - it.sinceEpochMs < MAX_AGE_MS }
        if (fresh != all) disk { store.save(fresh) }
        return fresh
    }

    private suspend fun disk(block: () -> Unit): Boolean = withContext(io) {
        try {
            block()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("logout retry: storage failed (${e.javaClass.simpleName})")
            false
        }
    }

    companion object {
        const val MAX_ATTEMPTS = 5
        /** More than this many signed-out families waiting is not a real use; the oldest is dropped. */
        const val MAX_PENDING = 10
        const val BASE_DELAY_MS = 30_000L
        const val MAX_DELAY_MS = 60L * 60 * 1000
        /** A refresh-token family ends after 60 days without a refresh (contract section 2): nothing left to revoke. */
        const val MAX_AGE_MS = 60L * 24 * 60 * 60 * 1000

        /** Retry-After when given (already capped at a day), else 30 s doubling per attempt up to an hour. */
        fun delay(attempts: Int, retryAfterMs: Long?): Long =
            retryAfterMs?.takeIf { it > 0 } ?: minOf(MAX_DELAY_MS, BASE_DELAY_MS shl attempts.coerceIn(0, 20))
    }
}
