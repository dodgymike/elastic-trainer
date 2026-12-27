package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.ResultExport
import com.elasticninja.trainer.model.SessionResult
import kotlin.random.Random

/** What came back from one `POST /v1/results`. The body and Retry-After are optional (API Gateway omits them). */
data class UploadHttpReply(val status: Int, val body: String? = null, val retryAfterSeconds: Long? = null)

/** Sends one request body with a bearer token. Throws [java.io.IOException] when there is no reply. */
fun interface UploadSender {
    suspend fun send(body: String, accessToken: String): UploadHttpReply
}

enum class RefreshOutcome { Refreshed, SignedOut, AccountGone, Unavailable }

/** Tokens for the signed-in account; the account code implements this. */
interface UploadTokens {
    suspend fun accessToken(): String?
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
 * Applies [change] to the saved outbox under its lock and returns the saved state, or null if it could not be saved.
 * A change, not a whole state, so results queued while a run is in flight are not overwritten.
 */
fun interface OutboxSaver {
    suspend fun save(change: (OutboxState) -> OutboxState): OutboxState?
}

enum class UploadStop {
    /** Uploads are off for this account, or nobody is signed in: nothing was sent. */
    NotAllowed,
    /** Nothing was due: nothing was sent. */
    NothingDue,
    /** Every due entry was sent and answered. */
    Drained,
    NoToken,
    SignedOut,
    /** The server said the account is gone: its entries were purged. The caller turns the upload switch off. */
    AccountGone,
    /** A second 401 after a refresh: the batch backs off. */
    Unauthorized,
    /** 429, 5xx, no reply or a bad 200 body: wait until the hint. */
    Waiting,
    /** A 400 or other 4xx: the batch is held. */
    Held,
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
        var token: String? = null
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
                    UploadStop.NotAllowed, UploadStop.NoToken, UploadStop.SignedOut, UploadStop.AccountGone -> null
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
            } catch (e: java.io.IOException) {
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
                        token = null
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
                status == 400 -> {
                    val code = ResultsReply.errorCode(r.body)
                    hold(ids, if (code != null) UploadOutcome.Rejected(code) else UploadOutcome.ClientError(status))
                }
                status in 400..499 -> hold(ids, UploadOutcome.ClientError(status))
                status in 500..599 -> waitOn(ids, UploadOutcome.ServerError(status))
                status in 100..599 -> waitOn(ids, UploadOutcome.ServerError(status)) // Another 1xx/2xx/3xx: not a reply we know.
                else -> waitOn(ids, UploadOutcome.NetworkError)
            }
        }

        /** Null when there was no reply. Re-checks consent first, so turning the switch off stops at once. */
        suspend fun post(body: String): UploadHttpReply? {
            if (!consent().uploadEnabledFor(userId)) throw Stopped(UploadStop.NotAllowed, null)
            val t = token ?: tokens.accessToken()?.takeIf { it.isNotBlank() } ?: throw Stopped(UploadStop.NoToken, null)
            token = t
            return try {
                sender.send(body, t)
            } catch (e: java.io.IOException) {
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
            var wait: Long? = null
            apply { s ->
                var next = outcome(s, done, UploadOutcome.Accepted)
                next = rejected.entries.fold(next) { acc, (reason, r) -> outcome(acc, r, UploadOutcome.Rejected(reason)) }
                if (unanswered.isEmpty()) next else {
                    val step = Outbox.onOutcome(next, userId, unanswered, UploadOutcome.ServerError(200), nowMs(), random)
                    wait = (step.signal as? UploadSignal.WaitUntil)?.epochMs ?: (nowMs() + Outbox.BASE_BACKOFF_MS)
                    step.state
                }
            }
            wait?.let { throw Stopped(UploadStop.Waiting, it) }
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

        suspend fun waitOn(ids: List<String>, failure: UploadOutcome): Nothing {
            var wait: Long? = null
            apply { s ->
                val step = Outbox.onOutcome(s, userId, ids, failure, nowMs(), random)
                wait = (step.signal as? UploadSignal.WaitUntil)?.epochMs
                step.state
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

    /** The earliest retry time among [userId]'s entries that are not held, or null when there are none. */
    private fun earliest(state: OutboxState, userId: String, now: Long): Long? =
        Outbox.pendingFor(state, userId).filter { !it.held }.minOfOrNull { maxOf(it.nextAttemptAtEpochMs, now) }

    companion object {
        /** Held locally: a single result the server still refused as too large (413). */
        const val TOO_LARGE = "too_large"
        /** Held locally: the outbox names a result that is no longer stored. */
        const val RESULT_MISSING = "result_missing"
    }
}
