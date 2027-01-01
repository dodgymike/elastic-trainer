package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.model.SessionResult
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * What came back from one `POST /v1/results`. The body and Retry-After are optional (API Gateway omits them);
 * [serverDateMs] is the reply's Date header, if readable. [toString] shows the status only: never log the body.
 */
data class UploadHttpReply(val status: Int, val body: String? = null, val retryAfterSeconds: Long? = null, val serverDateMs: Long? = null) {
    override fun toString() = "UploadHttpReply(status=$status)"
}

/**
 * Sends one request body with a bearer token. Throws when there is no reply; the runner treats any exception except
 * cancellation as no reply. The real sender stops reading the reply after about 1 MB
 * ([ResultsReply.MAX_BODY_CHARS]) and treats more as no reply. Callers never log the reply, its body, the request
 * body or exception messages (they can carry tokens or result data).
 */
fun interface UploadSender {
    suspend fun send(body: String, accessToken: String): UploadHttpReply
}

/** An access token and the account it belongs to, so a token can never be sent for another account's results. */
data class AccountToken(val userId: String, val token: String) {
    override fun toString() = "AccountToken(userId=$userId)"
}

enum class RefreshOutcome { Refreshed, SignedOut, AccountGone, Unavailable }

/**
 * Tokens for whoever is signed in now; the account code implements this. [accessToken] is asked before every request,
 * so it should be cheap (cached), and null when nobody is signed in. [refreshAfter401] maps every failure that is not
 * "signed out" or "account gone" (no network, 5xx, 503 while waking, a bad reply) to [RefreshOutcome.Unavailable].
 */
interface UploadTokens {
    suspend fun accessToken(): AccountToken?
    suspend fun refreshAfter401(): RefreshOutcome
}

/** Loads the stored results for these ids; ids with no result are simply left out. */
fun interface UploadResultSource {
    suspend fun results(ids: List<String>): List<SessionResult>
}

/** Builds upload bodies through [UploadPrep.prepare] (in the app, AppContainer.prepareUpload), so ids are swapped (D28). */
fun interface UploadPreparer {
    suspend fun prepare(results: List<SessionResult>, nowMs: Long): ResultExport.UploadPlan
}

/**
 * Applies [change] to the saved outbox and returns the saved state, or null if it could not be saved. A change, not a
 * whole state, so results queued while a run is in flight are not overwritten. The app's adapter (StoreOutboxSaver
 * over OutboxStore.apply) reads, applies and writes under OutboxStore's mutex in one step and returns the saved state.
 */
fun interface OutboxSaver {
    suspend fun save(change: (OutboxState) -> OutboxState): OutboxState?
}

enum class UploadStop {
    /** Uploads are off for this account, nobody is signed in, or the token is another account's: nothing more was sent. */
    NotAllowed,
    /** Nothing was due: nothing was sent. */
    NothingDue,
    /** Every due entry was sent and answered. */
    Drained,
    /** No token: nothing more was sent. */
    NoToken,
    SignedOut,
    /** The server said the account is gone: its entries were purged. The caller turns the upload switch off. */
    AccountGone,
    /** A second 401 after a refresh: the batch backs off. */
    Unauthorized,
    /** 429 (or a 403 with no JSON error code), 5xx, no reply or a bad 200 body: wait until the hint. */
    Waiting,
    /** A 400: the batch is held with the server's code. */
    Held,
    /** The server's storage for this account is full: those results are kept as storage full; nothing more is sent (D36). */
    StorageFull,
    /** Another 4xx (a 403 with another code, 404, 405, ...): entries are left as they were; run again after the long hint (D31). */
    ClientError,
    SaveFailed,
    PrepareFailed,
}

/** The outbox after a run, why the run stopped, and when to run again (null: not until something changes). */
data class UploadRunResult(val state: OutboxState, val stop: UploadStop, val nextRunAtEpochMs: Long?)

/**
 * Drains [userId]'s due outbox entries through `POST /v1/results` (D29, D31). Pure Kotlin: time, randomness, the
 * network, tokens, results and persistence are all injected. Each answered batch is saved before the next is sent.
 */
class UploadRunner(
    private val nowMs: () -> Long,
    private val random: Random,
    private val results: UploadResultSource,
    private val preparer: UploadPreparer,
    private val sender: UploadSender,
    private val tokens: UploadTokens,
    private val saver: OutboxSaver,
) {
    suspend fun runOnce(state: OutboxState, userId: String?, consent: suspend () -> UploadSettings): UploadRunResult {
        if (userId.isNullOrBlank() || !consent().uploadEnabledFor(userId)) return UploadRunResult(state, UploadStop.NotAllowed, null)
        if (Outbox.dueFor(state, userId, consent(), nowMs()).isEmpty()) {
            return UploadRunResult(state, UploadStop.NothingDue, earliest(state, userId, nowMs()))
        }
        return Run(state, userId, consent).drain()
    }

    private class Stopped(val stop: UploadStop, val floorMs: Long?) : Exception(null, null, false, false)

    private inner class Run(var state: OutboxState, val userId: String, val consent: suspend () -> UploadSettings) {
        var refreshed = false

        suspend fun drain(): UploadRunResult {
            val attempted = HashSet<String>()
            try {
                while (true) {
                    if (!consent().uploadEnabledFor(userId)) throw Stopped(UploadStop.NotAllowed, null)
                    val due = Outbox.dueFor(state, userId, consent(), nowMs()).map { it.resultId }.filter { it !in attempted }
                    if (due.isEmpty()) break
                    attempted += due
                    val dueSet = due.toSet()
                    val found = results.results(due).filter { it.id in dueSet }.distinctBy { it.id }
                    val missing = due - found.map { it.id }.toSet()
                    if (missing.isNotEmpty()) apply { s -> outcome(s, missing, UploadOutcome.Rejected(RESULT_MISSING)) }
                    sendAll(found)
                }
            } catch (s: Stopped) {
                val now = nowMs()
                val hint = when (s.stop) {
                    UploadStop.NotAllowed, UploadStop.NoToken, UploadStop.SignedOut, UploadStop.AccountGone, UploadStop.StorageFull -> null
                    else -> earliest(state, userId, now)?.let { maxOf(it, s.floorMs ?: now) }
                }
                return UploadRunResult(state, s.stop, hint)
            }
            return UploadRunResult(state, UploadStop.Drained, earliest(state, userId, nowMs()))
        }

        /** Prepares [batchResults] and sends each body; local rejects are held with their reason. */
        suspend fun sendAll(batchResults: List<SessionResult>) {
            if (batchResults.isEmpty()) return
            val plan = try {
                preparer.prepare(batchResults, nowMs())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) { // A failed id-table read or save, or anything else: nothing is sent.
                throw Stopped(UploadStop.PrepareFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
            }
            val byReason = plan.rejected.groupBy({ it.reason }, { it.resultId })
            if (byReason.isNotEmpty()) apply { s ->
                byReason.entries.fold(s) { acc, (reason, ids) -> outcome(acc, ids, UploadOutcome.Rejected(reason)) }
            }
            val byId = batchResults.associateBy { it.id }
            for (batch in plan.batches) sendBatch(batch, byId)
        }

        suspend fun sendBatch(batch: ResultExport.UploadBatch, byId: Map<String, SessionResult>) {
            val ids = batch.resultIds
            var reply = post(batch.body)
            if (reply?.status == 401) {
                if (ResultsReply.errorCode(reply.body) == ResultsReply.ACCOUNT_GONE) gone()
                if (refreshed) unauthorized(ids)
                refreshed = true
                when (tokens.refreshAfter401()) {
                    RefreshOutcome.AccountGone -> gone()
                    RefreshOutcome.SignedOut -> {
                        apply { s -> Outbox.signOut(s, userId, nowMs()) }
                        throw Stopped(UploadStop.SignedOut, null)
                    }
                    RefreshOutcome.Unavailable -> waitOn(ids, UploadOutcome.NetworkError)
                    RefreshOutcome.Refreshed -> {
                        reply = post(batch.body)
                        if (reply?.status == 401) {
                            if (ResultsReply.errorCode(reply.body) == ResultsReply.ACCOUNT_GONE) gone()
                            unauthorized(ids)
                        }
                    }
                }
            }
            val r = reply ?: waitOn(ids, UploadOutcome.NetworkError)
            val status = r.status
            when {
                status == 200 -> accept(ids, r.body)
                status == 413 -> split(ids, byId)
                status == 429 -> waitOn(ids, UploadOutcome.RateLimited(r.retryAfterSeconds))
                ResultsReply.cdnLimited(status, r.body) -> waitOn(ids, UploadOutcome.RateLimited(null))
                status == 400 -> {
                    val code = ResultsReply.errorCode(r.body)
                    hold(ids, if (code != null) UploadOutcome.Rejected(code) else UploadOutcome.ClientError(status))
                }
                status == 403 && ResultsReply.errorCode(r.body) == OutboxError.STORAGE_FULL -> storageFull(ids)
                status in 400..499 -> throw Stopped(UploadStop.ClientError, nowMs() + CLIENT_ERROR_WAIT_MS)
                status == 503 && (r.retryAfterSeconds ?: 0) > 0 -> waitOn(ids, UploadOutcome.ServerError(status), r.retryAfterSeconds)
                status in 500..599 -> waitOn(ids, UploadOutcome.ServerError(status))
                status in 100..599 -> waitOn(ids, UploadOutcome.ServerError(status)) // Another 1xx/2xx/3xx: not a reply we know.
                else -> waitOn(ids, UploadOutcome.NetworkError)
            }
        }

        /**
         * Null when there was no reply. Re-checks consent and asks for the token first, so switching uploads off or
         * another account signing in stops the run before anything more is sent.
         */
        suspend fun post(body: String): UploadHttpReply? {
            if (!consent().uploadEnabledFor(userId)) throw Stopped(UploadStop.NotAllowed, null)
            val t = tokens.accessToken()?.takeIf { it.token.isNotBlank() } ?: throw Stopped(UploadStop.NoToken, null)
            if (t.userId != userId) throw Stopped(UploadStop.NotAllowed, null)
            return try {
                sender.send(body, t.token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }

        /** A 200: accepted and duplicate ids leave the outbox, rejected ones are held; ids the reply skips back off. */
        suspend fun accept(ids: List<String>, body: String?) {
            val reply = ResultsReply.parse(body) ?: return waitOn(ids, UploadOutcome.ServerError(200))
            val sent = ids.toSet()
            val done = (reply.accepted + reply.duplicate).filter { it in sent }.toSet()
            // Accepted or duplicate wins over rejected for an id in more than one list.
            val rejected = reply.rejected.filter { it.resultId in sent && it.resultId !in done }.groupBy({ it.reason }, { it.resultId })
            val unanswered = ids.filter { it !in done && rejected.values.none { r -> it in r } }
            val full = rejected[OutboxError.STORAGE_FULL].orEmpty()
            var wait: Long? = null
            apply { s ->
                var next = outcome(s, done, UploadOutcome.Accepted)
                next = rejected.entries.fold(next) { acc, (reason, r) ->
                    outcome(acc, r, if (reason == OutboxError.STORAGE_FULL) UploadOutcome.StorageFull else UploadOutcome.Rejected(reason))
                }
                if (unanswered.isEmpty()) next else {
                    val step = Outbox.onOutcome(next, userId, unanswered, UploadOutcome.ServerError(200), nowMs(), random)
                    wait = (step.signal as? UploadSignal.WaitUntil)?.epochMs ?: (nowMs() + Outbox.BASE_BACKOFF_MS)
                    step.state
                }
            }
            if (full.isNotEmpty()) throw Stopped(UploadStop.StorageFull, null)
            wait?.let { throw Stopped(UploadStop.Waiting, it) }
        }

        /** A whole-request 403 `storage_full`: the batch is kept as storage full and the run stops. */
        suspend fun storageFull(ids: List<String>): Nothing {
            apply { s -> outcome(s, ids, UploadOutcome.StorageFull) }
            throw Stopped(UploadStop.StorageFull, null)
        }

        /** A 413: send each half again, down to one result, which is then held locally as too large. */
        suspend fun split(ids: List<String>, byId: Map<String, SessionResult>) {
            if (ids.size <= 1) {
                apply { s -> outcome(s, ids, UploadOutcome.Rejected(TOO_LARGE)) }
                return
            }
            val half = ids.size / 2
            for (part in listOf(ids.subList(0, half), ids.subList(half, ids.size))) sendAll(part.mapNotNull { byId[it] })
        }

        /** Backs [ids] off; a positive [retryAfterSeconds] (a 503 while waking) replaces the backoff, capped as for 429. */
        suspend fun waitOn(ids: List<String>, failure: UploadOutcome, retryAfterSeconds: Long? = null): Nothing {
            var wait: Long? = null
            apply { s ->
                val step = Outbox.onOutcome(s, userId, ids, failure, nowMs(), random)
                wait = (step.signal as? UploadSignal.WaitUntil)?.epochMs
                if (retryAfterSeconds == null || retryAfterSeconds <= 0) step.state else {
                    val at = nowMs() + minOf(retryAfterSeconds, Outbox.MAX_RETRY_AFTER_MS / 1000) * 1000
                    val sent = ids.toSet()
                    wait = at
                    step.state.copy(entries = step.state.entries.map {
                        if (it.userId == userId && it.resultId in sent) it.copy(nextAttemptAtEpochMs = at) else it
                    })
                }
            }
            throw Stopped(UploadStop.Waiting, wait ?: (nowMs() + Outbox.BASE_BACKOFF_MS))
        }

        suspend fun hold(ids: List<String>, outcome: UploadOutcome): Nothing {
            apply { s -> outcome(s, ids, outcome) }
            throw Stopped(UploadStop.Held, nowMs() + Outbox.BASE_BACKOFF_MS)
        }

        suspend fun unauthorized(ids: List<String>): Nothing {
            apply { s -> Outbox.onOutcome(s, userId, ids, UploadOutcome.Unauthorized, nowMs(), random, refreshed = true).state }
            throw Stopped(UploadStop.Unauthorized, nowMs() + Outbox.BASE_BACKOFF_MS)
        }

        suspend fun gone(): Nothing {
            apply { s -> Outbox.accountGone(s, userId) }
            throw Stopped(UploadStop.AccountGone, null)
        }

        fun outcome(s: OutboxState, ids: Collection<String>, o: UploadOutcome): OutboxState =
            if (ids.isEmpty()) s else Outbox.onOutcome(s, userId, ids, o, nowMs(), random).state

        suspend fun apply(change: (OutboxState) -> OutboxState) {
            state = saver.save(change) ?: throw Stopped(UploadStop.SaveFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
        }
    }

    /** The earliest retry time among [userId]'s entries that are not held, or null when there are none or storage is full. */
    private fun earliest(state: OutboxState, userId: String, now: Long): Long? =
        if (Outbox.storageFullFor(state, userId)) null else Outbox.pendingFor(state, userId).filter { !it.held }.minOfOrNull { maxOf(it.nextAttemptAtEpochMs, now) }

    companion object {
        /** Held locally: a single result the server still refused as too large (413). */
        const val TOO_LARGE = "too_large"
        /** After a 4xx other than 400, 401, 413, 429 or a bare 403 (often a wrong address): entries wait, unchanged, this long. */
        const val CLIENT_ERROR_WAIT_MS = 60L * 60 * 1000
        /** Held locally: the outbox names a result that is no longer stored. */
        const val RESULT_MISSING = "result_missing"
    }
}
