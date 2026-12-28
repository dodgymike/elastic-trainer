package com.elasticninja.trainer.upload

import com.elasticninja.trainer.data.AppJson
import com.elasticninja.trainer.data.AtomicFiles
import com.elasticninja.trainer.data.FileOps
import com.elasticninja.trainer.data.ProgressExport
import com.elasticninja.trainer.data.RealFileOps
import com.elasticninja.trainer.data.ResultExport
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import com.elasticninja.trainer.account.AuthApi
import com.elasticninja.trainer.account.HttpRequest
import com.elasticninja.trainer.account.HttpTransport

/** A day's change waiting to be sent, stamped with the phone time it was noticed (D46). */
@Serializable
data class PendingDay(val day: Int, val done: Boolean, val changedAtEpochMs: Long)

/** A "Delete all progress" waiting to be sent; [pathId] was swapped before the id table was wiped. */
@Serializable
data class PendingClear(val pathId: String, val clearedAtEpochMs: Long)

/** Per account and local programme id: the days last sent as done, and what is still to send. */
@Serializable
data class DaysDoneRecord(
    val userId: String,
    val programmeId: String,
    val sent: Set<Int> = emptySet(),
    val pending: List<PendingDay> = emptyList(),
    val clears: List<PendingClear> = emptyList(),
)

/** An account's wait before the next days-done send (429, 5xx, no reply, another 4xx). */
@Serializable
data class DaysDoneWait(val untilEpochMs: Long, val attempts: Int = 0)

/**
 * When this phone first saw each day of one local programme in its current state (D46): [done] days and days it saw
 * become [notDone], each with that phone time. Phone-level: kept over sign-out and sign-in, reset by Clear all.
 */
@Serializable
data class SeenDays(val done: Map<Int, Long> = emptyMap(), val notDone: Map<Int, Long> = emptyMap()) {
    val latestMs: Long get() = maxOf(done.values.maxOrNull() ?: Long.MIN_VALUE, notDone.values.maxOrNull() ?: Long.MIN_VALUE)
}

@Serializable
data class DaysDoneState(
    val records: List<DaysDoneRecord> = emptyList(),
    val waits: Map<String, DaysDoneWait> = emptyMap(),
    /** Per local programme id; see [SeenDays]. */
    val seen: Map<String, SeenDays> = emptyMap(),
)

/** One request to send; every clear goes before any changes, so a lost agreement never holds a clear back. */
sealed interface DaysDoneRequest {
    val programmeId: String
    data class Clear(override val programmeId: String, val clear: PendingClear) : DaysDoneRequest
    data class Changes(override val programmeId: String, val batch: ProgressExport.StampedBatch) : DaysDoneRequest
}

/** Pure rules for the days-done sync store (D46). Time is passed in. */
object DaysDone {
    /** The days the server is meant to hold once everything pending has gone. */
    fun effective(r: DaysDoneRecord): Set<Int> = r.pending.fold(r.sent) { s, p -> if (p.done) s + p.day else s - p.day }

    /**
     * A save of [programmeId] with [done], whoever is signed in: each day now done or no longer done keeps the time
     * this phone first saw it so ([nowMs]); a day unchanged keeps its time. The same state when nothing changed.
     */
    fun see(state: DaysDoneState, programmeId: String, done: Set<Int>, nowMs: Long): DaysDoneState {
        val old = state.seen[programmeId] ?: SeenDays()
        val now = done.filter { it in 0..ResultExport.MAX_DAY }.toSet()
        val next = SeenDays(
            done = now.associateWith { old.done[it] ?: nowMs },
            notDone = old.notDone.filterKeys { it !in now } + (old.done.keys - now).associateWith { nowMs },
        )
        if (next == old) return state
        val all = if (next.done.isEmpty() && next.notDone.isEmpty()) state.seen - programmeId else state.seen + (programmeId to next)
        // Capped with the file: only the most recently changed programmes keep their times.
        val kept = if (all.size <= MAX_SEEN_PROGRAMMES) all
        else all.entries.sortedByDescending { it.value.latestMs }.take(MAX_SEEN_PROGRAMMES).associate { it.key to it.value }
        return state.copy(seen = kept)
    }

    /**
     * A save of [programmeId] with [done] for an account that agreed: [see], then each day that differs from sent
     * plus pending is queued, stamped with its seen time (the time noticed).
     */
    fun noticed(state: DaysDoneState, userId: String, programmeId: String, done: Set<Int>, nowMs: Long): DaysDoneState {
        val seen = see(state, programmeId, done, nowMs)
        val r = find(seen, userId, programmeId) ?: DaysDoneRecord(userId, programmeId)
        val changes = ProgressExport.changes(effective(r), done, nowMs).flatMap { it.changes }
        if (changes.isEmpty()) return seen
        val days = changes.map { it.day }.toSet()
        val stamps = seen.seen[programmeId] ?: SeenDays()
        val queued = changes.map { PendingDay(it.day, it.done, (if (it.done) stamps.done else stamps.notDone)[it.day] ?: nowMs) }
        return put(seen, r.copy(pending = r.pending.filter { it.day !in days } + queued))
    }

    /**
     * Agreement or an agreed sign-in (5a): for each programme in [doneByProgramme], `done: true` for each day done
     * and `done: false` for each day the phone saw become not done, each stamped with its seen time; [atMs] only
     * for days with none. No clear is sent, so days done on another phone after a stamp stay done there.
     */
    fun backfill(state: DaysDoneState, userId: String, doneByProgramme: Map<String, Set<Int>>, atMs: Long): DaysDoneState {
        var next = state.copy(records = state.records.map { if (it.userId == userId) it.copy(sent = emptySet(), pending = emptyList()) else it })
        for ((p, done) in doneByProgramme) {
            next = see(next, p, done, atMs)
            val s = next.seen[p] ?: SeenDays()
            val r = find(next, userId, p) ?: DaysDoneRecord(userId, p)
            val days = s.done.map { (d, t) -> PendingDay(d, true, t) } + s.notDone.map { (d, t) -> PendingDay(d, false, t) }
            next = put(next, r.copy(pending = days.sortedBy { it.day }))
        }
        return tidy(next)
    }

    /**
     * "Delete all progress": every last-sent record, pending change and seen time goes; [userId] (signed in, whatever
     * the switch or agreement says) queues a clear per [pathIds] entry.
     */
    fun clearAll(state: DaysDoneState, userId: String?, pathIds: Map<String, String>, atMs: Long): DaysDoneState {
        var next = state.copy(records = state.records.map { it.copy(sent = emptySet(), pending = emptyList()) }, seen = emptyMap())
        if (userId != null) for ((p, path) in pathIds) next = withClear(next, userId, p, path, atMs)
        return tidy(next)
    }

    /** A clear of [path] stamped [atMs], replacing one already waiting for the same path. */
    private fun withClear(state: DaysDoneState, userId: String, programmeId: String, path: String, atMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: DaysDoneRecord(userId, programmeId)
        return put(state, r.copy(clears = r.clears.filter { it.pathId != path } + PendingClear(path, atMs)))
    }

    /**
     * The results run stopped with a wait (429, 503, no token, a second 401): [userId]'s days done wait until at least
     * [untilMs] too, so one job never hits a known limit twice. Nothing changes when nothing is waiting to send.
     */
    fun inheritWait(state: DaysDoneState, userId: String, untilMs: Long): DaysDoneState {
        val w = state.waits[userId]
        if (nextRunAt(state, userId, untilMs) == null || (w != null && w.untilEpochMs >= untilMs)) return state
        return waitUntil(state, userId, untilMs, w?.attempts ?: 0)
    }

    /** Sign-out, account gone or deleted: that account's pending items, last-sent record and wait all go. */
    fun dropAccount(state: DaysDoneState, userId: String): DaysDoneState =
        state.copy(records = state.records.filter { it.userId != userId }, waits = state.waits - userId)

    /**
     * 403 `too_many_programmes`: the server stored nothing for [programmeId], so its pending changes and clears for
     * [userId] go; last-sent stays as it was, and a later new change may try once more.
     */
    fun dropProgramme(state: DaysDoneState, userId: String, programmeId: String): DaysDoneState =
        find(state, userId, programmeId)?.let { tidy(put(state, it.copy(pending = emptyList(), clears = emptyList()))) } ?: state

    /** Every clear first, then changes; with [changes] false (not agreed), clears only. */
    fun requests(state: DaysDoneState, userId: String, changes: Boolean = true): List<DaysDoneRequest> {
        val mine = state.records.filter { it.userId == userId }
        val clears = mine.flatMap { r -> r.clears.map { DaysDoneRequest.Clear(r.programmeId, it) } }
        if (!changes) return clears
        return clears + mine.flatMap { r ->
            ProgressExport.stamped(r.pending.map { ProgressExport.Stamped(it.day, it.done, it.changedAtEpochMs) })
                .map { DaysDoneRequest.Changes(r.programmeId, it) }
        }
    }

    /** [req] was answered 2xx: it updates last-sent; a newer change to the same day made meanwhile stays pending. */
    fun sent(state: DaysDoneState, userId: String, req: DaysDoneRequest): DaysDoneState = settle(state, userId, req, updateSent = true)

    /** [req] was refused for good (400): it goes without changing last-sent and is never retried. */
    fun dropped(state: DaysDoneState, userId: String, req: DaysDoneRequest): DaysDoneState = settle(state, userId, req, updateSent = false)

    fun waitUntil(state: DaysDoneState, userId: String, untilMs: Long, attempts: Int): DaysDoneState =
        state.copy(waits = state.waits + (userId to DaysDoneWait(untilMs, attempts)))

    fun clearWait(state: DaysDoneState, userId: String): DaysDoneState = state.copy(waits = state.waits - userId)

    /**
     * When [userId] has something to send (clears only, with [changes] false): null when nothing; never before
     * [nowMs]; a wait past the 24 h cap is due now.
     */
    fun nextRunAt(state: DaysDoneState, userId: String?, nowMs: Long, changes: Boolean = true): Long? {
        if (userId.isNullOrBlank() || state.records.none { it.userId == userId && ((changes && it.pending.isNotEmpty()) || it.clears.isNotEmpty()) }) return null
        val until = state.waits[userId]?.untilEpochMs ?: return nowMs
        return if (until - nowMs > Outbox.MAX_RETRY_AFTER_MS) nowMs else maxOf(until, nowMs)
    }

    private fun settle(state: DaysDoneState, userId: String, req: DaysDoneRequest, updateSent: Boolean): DaysDoneState {
        val r = find(state, userId, req.programmeId) ?: return state
        val next = when (req) {
            is DaysDoneRequest.Clear -> r.copy(clears = r.clears - req.clear)
            is DaysDoneRequest.Changes -> {
                val gone = req.batch.changes.map { PendingDay(it.day, it.done, it.changedAtMs) }.toSet()
                // Only changes still pending as sent count: a Clear all or backfill meanwhile reset last-sent.
                val still = r.pending.filter { it in gone }
                val sent = if (!updateSent) r.sent else still.fold(r.sent) { s, c -> if (c.done) s + c.day else s - c.day }
                r.copy(sent = sent, pending = r.pending.filter { it !in gone })
            }
        }
        return tidy(put(state, next))
    }

    private fun find(state: DaysDoneState, userId: String, programmeId: String) =
        state.records.firstOrNull { it.userId == userId && it.programmeId == programmeId }

    private fun put(state: DaysDoneState, r: DaysDoneRecord): DaysDoneState {
        val others = state.records.filterNot { it.userId == r.userId && it.programmeId == r.programmeId }
        return state.copy(records = others + r)
    }

    private fun tidy(state: DaysDoneState) =
        state.copy(records = state.records.filter { it.sent.isNotEmpty() || it.pending.isNotEmpty() || it.clears.isNotEmpty() })

    /** A path segment the contract allows and that is not "." or "..". */
    fun safePathId(id: String): Boolean = ResultExport.isValidId(id) && id.any { it != '.' }

    /** Programmes whose seen times are kept (most recently changed first). */
    const val MAX_SEEN_PROGRAMMES = 50
}

/**
 * [DaysDoneState] as one JSON file in [dir] (noBackupFilesDir/upload, never backed up: it holds account ids, D29),
 * written atomically. Its size is checked on read and on write; an oversize or undecodable file counts as empty.
 */
class DaysDoneStore(
    private val dir: File,
    private val nowMs: () -> Long = System::currentTimeMillis,
    fileOps: FileOps = RealFileOps,
) {
    private val file get() = File(dir, FILE)
    private val files = AtomicFiles(fileOps, File(dir, TMP_DIR))
    private val mutex = Mutex()
    private var cached: DaysDoneState? = null
    private var swept = false

    /** Deletes the file and its temp copies (days done off, D46); true when none is left. Never creates anything. */
    suspend fun deleteAll(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val temps = File(dir, TMP_DIR).listFiles { f -> f.isFile && f.name.startsWith(FILE) }.orEmpty().toList()
            cached = null
            (temps + file).map { runCatching { files.delete(it) }.getOrDefault(false) }.all { it }
        }
    }

    /** The saved state, or null while the file cannot be read. */
    suspend fun state(): DaysDoneState? = locked { current() }

    /** Reads, applies [change] and saves under the lock; the saved state, or null if unreadable or not saved. */
    suspend fun apply(change: (DaysDoneState) -> DaysDoneState): DaysDoneState? = locked {
        val old = current() ?: return@locked null
        val next = change(old)
        if (next == old || save(next)) next else null
    }

    private fun save(next: DaysDoneState): Boolean {
        val text = AppJson.encodeToString(DaysDoneState.serializer(), next)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) return false
        return try {
            dir.mkdirs()
            files.write(file, text)
            cached = next
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    private fun current(): DaysDoneState? {
        cached?.let { return it }
        val f = file
        // Losing it only means days done are sent again; a file this big or undecodable is not ours to keep.
        val read = if (!f.isFile || f.length() > MAX_FILE_BYTES) DaysDoneState() else try {
            AppJson.decodeFromString(DaysDoneState.serializer(), files.readText(f))
        } catch (e: IOException) {
            return null
        } catch (e: SecurityException) {
            return null
        } catch (e: Exception) {
            DaysDoneState()
        }
        return read.also { cached = it }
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
        const val FILE = "days-done.json"
        const val TMP_DIR = "tmp"
        /** Ample for 50 programmes of 28-day plans with their seen times; a write over it is refused. */
        const val MAX_FILE_BYTES = 512L * 1024

        /** noBackupFilesDir/upload/, next to the upload switch; never under [filesDir] (D29). */
        fun location(noBackupDir: File, filesDir: File): File = noBackupChild(noBackupDir, filesDir, UploadSettingsStore.DIR)
    }
}

/** The days-done endpoints (contract section 5a). Throws when there is no reply; never logs. */
interface ProgressSender {
    suspend fun changes(pathId: String, body: String, accessToken: String): UploadHttpReply
    suspend fun clear(pathId: String, body: String, accessToken: String): UploadHttpReply
}

/** `POST /v1/progress/{id}/changes` and `/clear` over [http], as [HttpUploadSender] (bearer, JSON, capped reply). */
class HttpProgressSender(private val http: HttpTransport, private val nowMs: () -> Long) : ProgressSender {
    override suspend fun changes(pathId: String, body: String, accessToken: String) = post(pathId, "changes", body, accessToken)
    override suspend fun clear(pathId: String, body: String, accessToken: String) = post(pathId, "clear", body, accessToken)

    private suspend fun post(pathId: String, action: String, body: String, accessToken: String): UploadHttpReply {
        if (!DaysDone.safePathId(pathId)) throw IOException("Bad programme id")
        val r = http.send(HttpRequest("POST", "$PATH/$pathId/$action", body, bearer = accessToken))
        if (r.body.length > ResultsReply.MAX_BODY_CHARS) throw IOException("Reply too large")
        val retryAfter = AuthApi.retryAfterMs(r.retryAfter, nowMs())?.let { (it + 999) / 1000 }
        return UploadHttpReply(r.code, r.body.ifEmpty { null }, retryAfter)
    }

    companion object {
        const val PATH = "/v1/progress"
    }
}

enum class DaysDoneStop { NotAllowed, NothingDue, Drained, Waiting, NoToken, SignedOut, AccountGone, Unauthorized, ClientError, SaveFailed, PrepareFailed }

data class DaysDoneRunResult(val stop: DaysDoneStop, val nextRunAtEpochMs: Long?)

/**
 * Sends [userId]'s pending days-done requests (D46), after results in the upload job. Pure Kotlin: time, network,
 * tokens and the path-id swap are injected. A clear needs only the flag and a token for [userId] (deleting needs no
 * consent); changes also need the switch and the agreement, checked again before every request.
 */
class DaysDoneRunner(
    private val nowMs: () -> Long,
    private val random: Random,
    private val store: DaysDoneStore,
    private val sender: ProgressSender,
    private val tokens: UploadTokens,
    /** The swapped `{programmeId}` (saved first); null when unusable. */
    private val pathId: suspend (programmeId: String) -> String?,
    private val log: (String) -> Unit = {},
    private val sendDaysDone: Boolean = UploadFeatures.SEND_DAYS_DONE,
) {
    suspend fun runOnce(userId: String?, consent: suspend () -> UploadSettings): DaysDoneRunResult {
        if (!sendDaysDone || userId.isNullOrBlank()) return DaysDoneRunResult(DaysDoneStop.NotAllowed, null)
        val agreed = consent().daysDoneEnabledFor(userId)
        val state = store.state() ?: return DaysDoneRunResult(DaysDoneStop.SaveFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
        val next = DaysDone.nextRunAt(state, userId, nowMs(), changes = agreed)
            ?: return DaysDoneRunResult(if (agreed) DaysDoneStop.NothingDue else DaysDoneStop.NotAllowed, null)
        if (next > nowMs()) return DaysDoneRunResult(DaysDoneStop.Waiting, next)
        return Run(state, userId, agreed, consent).drain()
    }

    private class Stopped(val stop: DaysDoneStop, val nextMs: Long?) : Exception(null, null, false, false)

    private inner class Run(var state: DaysDoneState, val userId: String, val agreed: Boolean, val consent: suspend () -> UploadSettings) {
        var refreshed = false
        val paths = HashMap<String, String?>()
        /** Programmes refused with 403 too_many_programmes in this run: nothing more is sent for them. */
        val refused = HashSet<String>()

        suspend fun drain(): DaysDoneRunResult {
            try {
                for (req in DaysDone.requests(state, userId, changes = agreed)) {
                    if (req.programmeId in refused) continue
                    val path = when (req) {
                        is DaysDoneRequest.Clear -> req.clear.pathId.takeIf(DaysDone::safePathId)
                        is DaysDoneRequest.Changes -> resolve(req.programmeId)
                    }
                    if (path == null) apply { DaysDone.dropped(it, userId, req) } else send(req, path)
                }
                // Nothing failed (at most some requests were dropped): the backoff starts over.
                if (userId in state.waits) apply { DaysDone.clearWait(it, userId) }
            } catch (s: Stopped) {
                return DaysDoneRunResult(s.stop, s.nextMs)
            }
            return DaysDoneRunResult(DaysDoneStop.Drained, DaysDone.nextRunAt(state, userId, nowMs(), changes = agreed))
        }

        /** Null for an unusable id (its changes are dropped); a failed id-table read or save stops the run. */
        suspend fun resolve(programmeId: String): String? {
            if (programmeId in paths) return paths[programmeId]
            val id = try {
                pathId(programmeId)?.takeIf(DaysDone::safePathId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw Stopped(DaysDoneStop.PrepareFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
            }
            if (id == null) log("upload: days done not sent (bad_programme_id)")
            paths[programmeId] = id
            return id
        }

        suspend fun send(req: DaysDoneRequest, path: String) {
            var reply = post(req, path)
            if (reply?.status == 401) {
                if (ResultsReply.errorCode(reply.body) == ResultsReply.ACCOUNT_GONE) gone()
                if (refreshed) backOff(DaysDoneStop.Unauthorized)
                refreshed = true
                when (tokens.refreshAfter401()) {
                    RefreshOutcome.AccountGone -> gone()
                    RefreshOutcome.SignedOut -> {
                        apply { DaysDone.dropAccount(it, userId) }
                        throw Stopped(DaysDoneStop.SignedOut, null)
                    }
                    RefreshOutcome.Unavailable -> backOff(DaysDoneStop.Waiting)
                    RefreshOutcome.Refreshed -> {
                        reply = post(req, path)
                        if (reply?.status == 401) {
                            if (ResultsReply.errorCode(reply.body) == ResultsReply.ACCOUNT_GONE) gone()
                            backOff(DaysDoneStop.Unauthorized)
                        }
                    }
                }
            }
            val r = reply ?: backOff(DaysDoneStop.Waiting)
            val status = r.status
            when {
                status in 200..299 -> apply { DaysDone.clearWait(DaysDone.sent(it, userId, req), userId) }
                status == 400 -> {
                    // Permanent (e.g. a stamp too far ahead): this one request goes; only a code is logged.
                    val code = ResultsReply.errorCode(r.body)?.takeIf { CODE.matches(it) } ?: "bad_request"
                    // A refused clear is logged apart; it is never retried (the next Clear all sends a new one).
                    log(if (req is DaysDoneRequest.Clear) "upload: days_done_clear_refused $code" else "upload: days done refused (400 $code)")
                    apply { DaysDone.dropped(it, userId, req) }
                }
                status == 429 -> waitFor(r.retryAfterSeconds)
                status == 403 && ResultsReply.errorCode(r.body) == TOO_MANY_PROGRAMMES -> {
                    // Nothing was stored for this programme: its items go, others and results carry on; never looped.
                    log("upload: days_done_too_many_programmes")
                    refused += req.programmeId
                    apply { DaysDone.dropProgramme(it, userId, req.programmeId) }
                }
                status in 400..499 -> {
                    val at = nowMs() + UploadRunner.CLIENT_ERROR_WAIT_MS
                    apply { DaysDone.waitUntil(it, userId, at, it.waits[userId]?.attempts ?: 0) }
                    throw Stopped(DaysDoneStop.ClientError, at)
                }
                status == 503 && (r.retryAfterSeconds ?: 0) > 0 -> waitFor(r.retryAfterSeconds)
                else -> backOff(DaysDoneStop.Waiting)
            }
        }

        /** Null when there was no reply. The flag, consent (changes only) and the token's account are checked first. */
        suspend fun post(req: DaysDoneRequest, path: String): UploadHttpReply? {
            if (!sendDaysDone) throw Stopped(DaysDoneStop.NotAllowed, null)
            if (req is DaysDoneRequest.Changes && !consent().daysDoneEnabledFor(userId)) throw Stopped(DaysDoneStop.NotAllowed, null)
            val t = tokens.accessToken()?.takeIf { it.token.isNotBlank() }
                ?: throw Stopped(DaysDoneStop.NoToken, nowMs() + UploadSchedule.NO_TOKEN_WAIT_MS)
            if (t.userId != userId) throw Stopped(DaysDoneStop.NotAllowed, null)
            return try {
                when (req) {
                    is DaysDoneRequest.Clear -> sender.clear(path, ProgressExport.clearBody(req.clear.clearedAtEpochMs), t.token)
                    is DaysDoneRequest.Changes -> sender.changes(path, req.batch.body, t.token)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }

        /** 429, or 503 while waking: Retry-After capped at 24 h, else a backoff of at least 30 s. */
        suspend fun waitFor(retryAfterSeconds: Long?): Nothing {
            val after = retryAfterSeconds?.takeIf { it > 0 }?.let { minOf(it, Outbox.MAX_RETRY_AFTER_MS / 1000) * 1000 }
            val attempts = (state.waits[userId]?.attempts ?: 0) + 1
            val at = nowMs() + (after ?: maxOf(Outbox.BASE_BACKOFF_MS, Outbox.backoff(attempts, random)))
            apply { DaysDone.waitUntil(it, userId, at, attempts) }
            throw Stopped(DaysDoneStop.Waiting, at)
        }

        suspend fun backOff(stop: DaysDoneStop): Nothing {
            val attempts = (state.waits[userId]?.attempts ?: 0) + 1
            val at = nowMs() + Outbox.backoff(attempts, random)
            apply { DaysDone.waitUntil(it, userId, at, attempts) }
            throw Stopped(stop, at)
        }

        suspend fun gone(): Nothing {
            apply { DaysDone.dropAccount(it, userId) }
            throw Stopped(DaysDoneStop.AccountGone, null)
        }

        suspend fun apply(change: (DaysDoneState) -> DaysDoneState) {
            state = store.apply(change) ?: throw Stopped(DaysDoneStop.SaveFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
        }
    }

    private companion object {
        val CODE = Regex("^[a-z0-9_]{1,40}$")
        const val TOO_MANY_PROGRAMMES = "too_many_programmes"
    }
}

/** The days-done pieces the upload coordinator needs; built only with a backend (D46). */
class DaysDoneSync(
    val store: DaysDoneStore,
    val runner: DaysDoneRunner,
    /** Days done per day-based programme, read from ProgrammeStore. */
    val doneDays: suspend () -> Map<String, Set<Int>>,
    /** The path id already used for a programme, without making a new swap; null when none. */
    val existingPathId: suspend (programmeId: String) -> String?,
)
