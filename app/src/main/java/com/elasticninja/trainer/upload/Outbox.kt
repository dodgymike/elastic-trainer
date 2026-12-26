package com.elasticninja.trainer.upload

import kotlin.random.Random
import kotlinx.serialization.Serializable

/**
 * One result waiting to upload. It references `SessionResult.id` only; the body stays in the result store (D29).
 * [lastError] is a machine code ([OutboxError] or a sanitised server reason), never free text.
 */
@Serializable
data class OutboxEntry(
    val resultId: String,
    val userId: String,
    val queuedAtEpochMs: Long,
    val attempts: Int = 0,
    val nextAttemptAtEpochMs: Long = queuedAtEpochMs,
    val lastError: String? = null,
    /** Rejected or stopped by a 4xx: kept, but never retried automatically. */
    val held: Boolean = false,
)

/** The whole outbox: entries plus when each signed-out account signed out (for the 30-day purge). */
@Serializable
data class OutboxState(
    val entries: List<OutboxEntry> = emptyList(),
    val signedOutAtEpochMs: Map<String, Long> = emptyMap(),
)

/** Error codes stored in [OutboxEntry.lastError]. */
object OutboxError {
    const val REJECTED = "rejected"
    const val UNAUTHORIZED = "unauthorized"
    const val RATE_LIMITED = "rate_limited"
    const val SERVER = "server"
    const val NETWORK = "network"
    const val CLIENT = "client"
}

/** What the server (or the network) said about a batch of results. */
sealed interface UploadOutcome {
    data object Accepted : UploadOutcome
    data object Duplicate : UploadOutcome
    /** [reason] is the server's code; anything that is not a short machine code is stored as [OutboxError.REJECTED]. */
    data class Rejected(val reason: String?) : UploadOutcome
    data object Unauthorized : UploadOutcome
    data class RateLimited(val retryAfterSeconds: Long?) : UploadOutcome
    data class ServerError(val status: Int) : UploadOutcome
    data object NetworkError : UploadOutcome
    data class ClientError(val status: Int) : UploadOutcome
}

/** What the uploader should do next. */
sealed interface UploadSignal {
    data object Continue : UploadSignal
    /** Refresh the access token, then retry the same batch once. */
    data object RefreshThenRetry : UploadSignal
    data class WaitUntil(val epochMs: Long) : UploadSignal
    /** Stop this run; held entries wait for the user or a later task. */
    data object Stop : UploadSignal
}

data class OutboxStep(val state: OutboxState, val signal: UploadSignal)

/** Pure outbox rules (D28, D29). Time and randomness are injected. */
object Outbox {
    const val SIGNED_OUT_KEEP_MS = 30L * 24 * 60 * 60 * 1000
    const val BATCH_LIMIT = 50
    const val BASE_BACKOFF_MS = 30_000L
    const val MAX_BACKOFF_MS = 6L * 60 * 60 * 1000
    /** A Retry-After larger than this is treated as this. */
    const val MAX_RETRY_AFTER_MS = 24L * 60 * 60 * 1000
    private val CODE = Regex("^[a-z0-9_]{1,32}$")

    /**
     * Queues [resultId] for [userId] only when someone is signed in and has turned uploads on. A result is queued
     * at most once; queuing also means [userId] is signed in, so its sign-out mark is dropped.
     */
    fun enqueue(state: OutboxState, resultId: String, userId: String?, uploadEnabled: Boolean, nowMs: Long): OutboxState {
        if (userId.isNullOrBlank() || !uploadEnabled || resultId.isBlank()) return state
        val signedIn = state.copy(signedOutAtEpochMs = state.signedOutAtEpochMs - userId)
        if (state.entries.any { it.resultId == resultId }) return signedIn
        return signedIn.copy(entries = state.entries + OutboxEntry(resultId, userId, nowMs))
    }

    /** Every entry queued for [userId]; never another account's. */
    fun pendingFor(state: OutboxState, userId: String): List<OutboxEntry> = state.entries.filter { it.userId == userId }

    /** The next batch to send for [userId]: not held, due by [nowMs], oldest first, at most [BATCH_LIMIT]. */
    fun dueFor(state: OutboxState, userId: String, nowMs: Long): List<OutboxEntry> =
        pendingFor(state, userId).filter { !it.held && it.nextAttemptAtEpochMs <= nowMs }
            .sortedBy { it.queuedAtEpochMs }.take(BATCH_LIMIT)

    /**
     * Applies [outcome] to [userId]'s entries named in [resultIds]. [refreshed] is true when this batch was already
     * retried after a token refresh, so a second 401 stops instead of looping.
     */
    fun onOutcome(
        state: OutboxState, userId: String, resultIds: Collection<String>, outcome: UploadOutcome,
        nowMs: Long, random: Random, refreshed: Boolean = false,
    ): OutboxStep {
        val ids = resultIds.toSet()
        fun hit(e: OutboxEntry) = e.userId == userId && e.resultId in ids
        fun map(f: (OutboxEntry) -> OutboxEntry) = state.copy(entries = state.entries.map { if (hit(it)) f(it) else it })
        fun hold(code: String) = map { it.copy(attempts = it.attempts + 1, lastError = code, held = true) }
        fun later(code: String, delay: (OutboxEntry) -> Long): Pair<OutboxState, Long> {
            var earliest = Long.MAX_VALUE
            val next = map {
                val attempts = it.attempts + 1
                val at = nowMs + delay(it.copy(attempts = attempts))
                earliest = minOf(earliest, at)
                it.copy(attempts = attempts, nextAttemptAtEpochMs = at, lastError = code)
            }
            return next to (if (earliest == Long.MAX_VALUE) nowMs else earliest)
        }
        return when (outcome) {
            UploadOutcome.Accepted, UploadOutcome.Duplicate ->
                OutboxStep(state.copy(entries = state.entries.filterNot(::hit)), UploadSignal.Continue)
            is UploadOutcome.Rejected ->
                OutboxStep(hold(outcome.reason?.takeIf { CODE.matches(it) } ?: OutboxError.REJECTED), UploadSignal.Continue)
            UploadOutcome.Unauthorized ->
                if (!refreshed) OutboxStep(state, UploadSignal.RefreshThenRetry)
                else later(OutboxError.UNAUTHORIZED) { backoff(it.attempts, random) }.let { OutboxStep(it.first, UploadSignal.Stop) }
            is UploadOutcome.RateLimited -> {
                val after = outcome.retryAfterSeconds?.takeIf { it >= 0 }
                    ?.let { minOf(it, MAX_RETRY_AFTER_MS / 1000) * 1000 }
                later(OutboxError.RATE_LIMITED) { after ?: backoff(it.attempts, random) }
                    .let { OutboxStep(it.first, UploadSignal.WaitUntil(it.second)) }
            }
            is UploadOutcome.ServerError, UploadOutcome.NetworkError -> {
                val code = if (outcome is UploadOutcome.ServerError) OutboxError.SERVER else OutboxError.NETWORK
                later(code) { backoff(it.attempts, random) }.let { OutboxStep(it.first, UploadSignal.WaitUntil(it.second)) }
            }
            is UploadOutcome.ClientError -> OutboxStep(hold(OutboxError.CLIENT), UploadSignal.Stop)
        }
    }

    /** Exponential backoff for the [attempts]-th failure, capped at [MAX_BACKOFF_MS], with jitter in [delay/2, delay]. */
    fun backoff(attempts: Int, random: Random): Long {
        val shift = (attempts - 1).coerceIn(0, 30)
        val delay = minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl shift)
        return delay / 2 + random.nextLong(delay / 2 + 1)
    }

    /** Marks [userId] signed out at [nowMs] (the first time only); its entries stay, unsent, for 30 days. */
    fun signOut(state: OutboxState, userId: String, nowMs: Long): OutboxState =
        if (userId in state.signedOutAtEpochMs) state
        else state.copy(signedOutAtEpochMs = state.signedOutAtEpochMs + (userId to nowMs))

    /** [userId] signed in again: its entries are no longer counting down. */
    fun signIn(state: OutboxState, userId: String): OutboxState =
        state.copy(signedOutAtEpochMs = state.signedOutAtEpochMs - userId)

    /** The server says the account no longer exists: purge its entries at once. */
    fun accountGone(state: OutboxState, userId: String): OutboxState = purge(state, userId)

    /** The user deleted the account (DELETE /v1/me): purge its entries at once. */
    fun accountDeleted(state: OutboxState, userId: String): OutboxState = purge(state, userId)

    /** Purges every account signed out for [SIGNED_OUT_KEEP_MS] or more. */
    fun purgeExpired(state: OutboxState, nowMs: Long): OutboxState {
        val expired = state.signedOutAtEpochMs.filterValues { nowMs - it >= SIGNED_OUT_KEEP_MS }.keys
        if (expired.isEmpty()) return state
        return OutboxState(
            entries = state.entries.filterNot { it.userId in expired },
            signedOutAtEpochMs = state.signedOutAtEpochMs - expired,
        )
    }

    private fun purge(state: OutboxState, userId: String) = OutboxState(
        entries = state.entries.filterNot { it.userId == userId },
        signedOutAtEpochMs = state.signedOutAtEpochMs - userId,
    )
}
