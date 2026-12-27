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

/** An old refresh token kept only to retry `POST /v1/auth/logout`, and how many retries it has had (D34). */
@Serializable
data class PendingLogout(val refreshToken: String, val attempts: Int = 0) {
    override fun toString() = "PendingLogout(attempts=$attempts)"
}

interface PendingLogoutStore {
    /** Null when there is none or it cannot be read (then it is deleted). */
    fun load(): PendingLogout?
    fun save(p: PendingLogout)
    fun clear()
}

/**
 * One encrypted file, [FILE] in [dir] (noBackupFilesDir in the app, never backed up), sealed with [cipher] (its own
 * Keystore key, so destroying the account key leaves it alone). Anything unreadable is deleted.
 */
class FilePendingLogoutStore(private val dir: File, private val cipher: TokenCipher, ops: FileOps = RealFileOps) : PendingLogoutStore {
    private val files = AtomicFiles(ops)
    private val file get() = File(dir, FILE)

    override fun load(): PendingLogout? {
        val f = file
        if (!f.isFile) return null
        val p = try {
            val plain = cipher.decrypt(Base64.getDecoder().decode(files.readText(f).trim()))
            AuthApi.json.decodeFromString(PendingLogout.serializer(), plain.toString(Charsets.UTF_8))
                .takeIf { AuthApi.validToken(it.refreshToken) && it.attempts >= 0 }
        } catch (e: Exception) {
            null
        }
        if (p == null) runCatching { files.delete(f) }
        return p
    }

    override fun save(p: PendingLogout) {
        dir.mkdirs()
        val plain = AuthApi.json.encodeToString(PendingLogout.serializer(), p).toByteArray(Charsets.UTF_8)
        files.write(file, Base64.getEncoder().encodeToString(cipher.encrypt(plain)))
    }

    override fun clear() {
        try {
            files.deleteOrThrow(file)
        } catch (e: Exception) {
            runCatching { cipher.destroyKey() } // a leftover file then fails to decrypt and load() removes it
        }
    }

    companion object {
        const val FILE = "logout-pending.v1"
        const val KEY_ALIAS = "et_logout_v1"
    }
}

/** The background job that retries the logout (WorkManager in the app). */
interface LogoutScheduler {
    fun schedule(delayMs: Long)
    fun cancel()
}

/** What [AccountSession] needs: keep a token whose logout was not confirmed, or forget it. */
interface PendingLogouts {
    suspend fun pend(refreshToken: String, retryAfterMs: Long?)
    suspend fun forget()
}

object NoPendingLogouts : PendingLogouts {
    override suspend fun pend(refreshToken: String, retryAfterMs: Long?) = Unit
    override suspend fun forget() = Unit
}

/**
 * Retries a logout the server could not confirm (503, 429, 5xx or no reply), at most [MAX_ATTEMPTS] times, waiting
 * for Retry-After or a doubling backoff. The token is deleted on success, on a 401 or any other answer, after the
 * last attempt, on [forget] (sign-in, Clear all). Never logs the token or the reply. No Android imports.
 */
class LogoutRetry(
    private val store: PendingLogoutStore,
    private val api: AuthApi,
    private val scheduler: LogoutScheduler,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) : PendingLogouts {
    private val mutex = Mutex()

    override suspend fun pend(refreshToken: String, retryAfterMs: Long?) = mutex.withLock {
        if (!disk { store.save(PendingLogout(refreshToken)) }) return@withLock
        scheduler.schedule(delay(0, retryAfterMs))
    }

    override suspend fun forget() = mutex.withLock {
        scheduler.cancel()
        disk { store.clear() }
        Unit
    }

    /** One attempt (the job). True when nothing is left to retry. */
    suspend fun runOnce(): Boolean = mutex.withLock {
        val p = withContext(io) { runCatching { store.load() }.getOrNull() } ?: return@withLock true
        val r = api.logout(p.refreshToken)
        val retryAfter = when {
            r is ApiResult.NoReply -> null
            r is ApiResult.RateLimited -> r.retryAfterMs
            r is ApiResult.Failed && r.status in 500..599 -> r.retryAfterMs
            else -> return@withLock clear() // 204, 401 or another answer: nothing more to do
        }
        val attempts = p.attempts + 1
        if (attempts >= MAX_ATTEMPTS) return@withLock clear()
        if (!disk { store.save(p.copy(attempts = attempts)) }) return@withLock clear()
        scheduler.schedule(delay(attempts, retryAfter))
        false
    }

    private suspend fun clear(): Boolean {
        disk { store.clear() }
        return true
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
        const val BASE_DELAY_MS = 30_000L
        const val MAX_DELAY_MS = 60L * 60 * 1000

        /** Retry-After when given (already capped at a day), else 30 s doubling per attempt up to an hour. */
        fun delay(attempts: Int, retryAfterMs: Long?): Long =
            retryAfterMs?.takeIf { it > 0 } ?: minOf(MAX_DELAY_MS, BASE_DELAY_MS shl attempts.coerceIn(0, 20))
    }
}
