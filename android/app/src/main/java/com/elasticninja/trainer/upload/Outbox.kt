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
    /** The server's storage for this account is full: kept, and the account sends nothing until [Outbox.releaseStorageFull]. */
    val storageFull: Boolean = false,
)

/**
 * The whole outbox: entries plus when each signed-out account signed out (for the 30-day purge). [queuedOnce] holds
 * the ids of after-run sessions already queued, or final while they could not be (newest [Outbox.QUEUED_ONCE_KEEP]),
 * so a record is queued at most once and never later than when it became final (D44).
 */
@Serializable
data class OutboxState(
    val entries: List<OutboxEntry> = emptyList(),
    val signedOutAtEpochMs: Map<String, Long> = emptyMap(),
    val queuedOnce: List<String> = emptyList(),
    /** When this outbox was reset (set aside as unreadable, or emptied by Clear all): [queuedOnce] from before is lost. */
    val resetAtEpochMs: Long? = null,
)

/** Error codes stored in [OutboxEntry.lastError]. */
object OutboxError {
    const val REJECTED = "rejected"
    const val UNAUTHORIZED = "unauthorized"
    const val RATE_LIMITED = "rate_limited"
    const val SERVER = "server"
    const val NETWORK = "network"
    const val CLIENT = "client"
    const val STORAGE_FULL = "storage_full"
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
    /** The account is at the server's stored-results cap (`storage_full`). */
    data object StorageFull : UploadOutcome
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
    /** As many as the after-run log keeps (RoutineLog.MAX_RECORDS). */
    const val QUEUED_ONCE_KEEP = 1_000

    /**
     * Queues [resultId] for [userId] only when [consent] says uploads are on for that signed-in account. A result
     * is queued at most once. An account with a sign-out mark is signed out, so nothing is queued for it; only
     * [signIn] clears the mark (D34: a save racing a sign-out must never erase the 30-day clock).
     */
    fun enqueue(state: OutboxState, resultId: String, userId: String?, consent: UploadSettings, nowMs: Long): OutboxState {
        if (userId.isNullOrBlank() || !consent.uploadEnabledFor(userId) || resultId.isBlank()) return state
        if (userId in state.signedOutAtEpochMs || state.entries.any { it.resultId == resultId }) return state
        return state.copy(entries = state.entries + OutboxEntry(resultId, userId, nowMs))
    }

    /**
     * [enqueue] for a record that must upload at most once (a final after-run session, D44): an id queued before,
     * even if since sent or purged, is never queued again, so a later save of the same record makes no second upload.
     */
    fun enqueueOnce(state: OutboxState, resultId: String, userId: String?, consent: UploadSettings, nowMs: Long): OutboxState {
        if (resultId in state.queuedOnce) return state
        val next = enqueue(state, resultId, userId, consent, nowMs)
        if (next === state) return state
        return next.copy(queuedOnce = (state.queuedOnce + resultId).takeLast(QUEUED_ONCE_KEEP))
    }

    /**
     * A final after-run session that may not be queued (signed out, uploads off or not agreed): remembered as decided,
     * so the start-up sweep for stale sessions never queues it later.
     */
    fun markDecided(state: OutboxState, resultId: String): OutboxState =
        if (resultId.isBlank() || resultId in state.queuedOnce) state
        else state.copy(queuedOnce = (state.queuedOnce + resultId).takeLast(QUEUED_ONCE_KEEP))

    /** Every entry queued for [userId]; never another account's. */
    fun pendingFor(state: OutboxState, userId: String): List<OutboxEntry> = state.entries.filter { it.userId == userId }

    /**
     * The next batch to send for [userId]: nothing unless [consent] is on for it (switched off, entries wait unsent)
     * and its server storage is not full ([storageFullFor]);
     * else not held, due by [nowMs], oldest first, at most [BATCH_LIMIT]. A wait longer than any rule sets
     * ([MAX_RETRY_AFTER_MS]) means the clock went back, so that entry is due now.
     */
    fun dueFor(state: OutboxState, userId: String, consent: UploadSettings, nowMs: Long): List<OutboxEntry> {
        if (!consent.uploadEnabledFor(userId) || storageFullFor(state, userId)) return emptyList()
        return pendingFor(state, userId)
            .filter { !it.held && (it.nextAttemptAtEpochMs <= nowMs || it.nextAttemptAtEpochMs - nowMs > MAX_RETRY_AFTER_MS) }
            .sortedBy { it.queuedAtEpochMs }.take(BATCH_LIMIT)
    }

    /**
     * Applies [outcome] to [userId]'s entries named in [resultIds]. [refreshed] is true when this batch was already
     * retried after a token refresh, so a second 401 stops instead of looping. One 200 response can need up to three
     * calls (accepted, duplicate, rejected ids); a crash between them is safe, as a resend is reported duplicate.
     * When no id names one of [userId]'s entries, nothing changes and the signal is [UploadSignal.Continue].
     */
    fun onOutcome(
        state: OutboxState, userId: String, resultIds: Collection<String>, outcome: UploadOutcome,
        nowMs: Long, random: Random, refreshed: Boolean = false,
    ): OutboxStep {
        val ids = resultIds.toSet()
        fun hit(e: OutboxEntry) = e.userId == userId && e.resultId in ids
        if (state.entries.none(::hit)) return OutboxStep(state, UploadSignal.Continue)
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
            return next to earliest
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
                // A Retry-After of 0 or less counts as missing, so a 429 never retries at once.
                val after = outcome.retryAfterSeconds?.takeIf { it > 0 }
                    ?.let { minOf(it, MAX_RETRY_AFTER_MS / 1000) * 1000 }
                later(OutboxError.RATE_LIMITED) { after ?: maxOf(BASE_BACKOFF_MS, backoff(it.attempts, random)) }
                    .let { OutboxStep(it.first, UploadSignal.WaitUntil(it.second)) }
            }
            is UploadOutcome.ServerError, UploadOutcome.NetworkError -> {
                val code = if (outcome is UploadOutcome.ServerError) OutboxError.SERVER else OutboxError.NETWORK
                later(code) { backoff(it.attempts, random) }.let { OutboxStep(it.first, UploadSignal.WaitUntil(it.second)) }
            }
            is UploadOutcome.ClientError -> OutboxStep(hold(OutboxError.CLIENT), UploadSignal.Stop)
            UploadOutcome.StorageFull -> OutboxStep(
                map { it.copy(lastError = OutboxError.STORAGE_FULL, storageFull = true) }, UploadSignal.Stop,
            )
        }
    }

    /** Exponential backoff for the [attempts]-th failure, capped at [MAX_BACKOFF_MS], with jitter in [delay/2, delay]. */
    fun backoff(attempts: Int, random: Random): Long {
        val shift = (attempts - 1).coerceIn(0, 30)
        val delay = minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl shift)
        return delay / 2 + random.nextLong(delay / 2 + 1)
    }

    /**
     * Marks [userId] signed out at [nowMs] (the first time only); its entries stay, unsent, for 30 days. A mark
     * later than now (the clock went back) becomes now.
     */
    fun signOut(state: OutboxState, userId: String, nowMs: Long): OutboxState {
        val at = state.signedOutAtEpochMs[userId]
        if (at != null && at <= nowMs) return state
        return state.copy(signedOutAtEpochMs = state.signedOutAtEpochMs + (userId to nowMs))
    }

    /** [userId] signed in again: its entries are no longer counting down, and storage-full ones may be tried again. */
    fun signIn(state: OutboxState, userId: String): OutboxState =
        releaseStorageFull(state.copy(signedOutAtEpochMs = state.signedOutAtEpochMs - userId), userId)

    /** True while any of [userId]'s entries is held as storage full: nothing more is sent for that account. */
    fun storageFullFor(state: OutboxState, userId: String): Boolean = state.entries.any { it.userId == userId && it.storageFull }

    /**
     * Lets storage-full entries ([userId]'s, or every account's when null) be sent again, once, when the app is opened
     * or on sign-in (D36): a still-full server marks them again, so there is never a tight retry.
     */
    fun releaseStorageFull(state: OutboxState, userId: String? = null): OutboxState {
        if (state.entries.none { it.storageFull && (userId == null || it.userId == userId) }) return state
        return state.copy(entries = state.entries.map {
            if (it.storageFull && (userId == null || it.userId == userId)) it.copy(storageFull = false) else it
        })
    }

    /** The server says the account no longer exists: purge its entries at once. */
    fun accountGone(state: OutboxState, userId: String): OutboxState = purge(state, userId)

    /** The user deleted the account (DELETE /v1/me): purge its entries at once. */
    fun accountDeleted(state: OutboxState, userId: String): OutboxState = purge(state, userId)

    /**
     * Purges every account signed out for [SIGNED_OUT_KEEP_MS] or more. A sign-out later than now (the clock went
     * back) is moved to now, so the 30 days count from here rather than from a future time.
     */
    fun purgeExpired(state: OutboxState, nowMs: Long): OutboxState {
        val marks = state.signedOutAtEpochMs.mapValues { minOf(it.value, nowMs) }
        val expired = marks.filterValues { nowMs - it >= SIGNED_OUT_KEEP_MS }.keys
        val next = state.copy(
            entries = state.entries.filterNot { it.userId in expired },
            signedOutAtEpochMs = marks - expired,
        )
        return if (next == state) state else next
    }

    private fun purge(state: OutboxState, userId: String) = state.copy(
        entries = state.entries.filterNot { it.userId == userId },
        signedOutAtEpochMs = state.signedOutAtEpochMs - userId,
    )
}
