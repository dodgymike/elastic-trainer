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

/**
 * A "Delete all progress" waiting to be sent ([pathId] swapped first); a 400 re-stamps it or holds it. It is never
 * stamped below [floorMs] (stamps answered 2xx) nor [unansweredFloorMs] / [sendingFloorMs] (sent, no answer; capped at
 * server time + 24 h - 1 s).
 */
@Serializable
data class PendingClear(
    val pathId: String,
    val clearedAtEpochMs: Long,
    val restampedFor: String? = null,
    val refusals: Int = 0,
    val notBeforeEpochMs: Long? = null,
    val floorMs: Long? = null,
    /** Phone time of its first 400 (kept by a re-stamp, re-anchored if the clock moved back); see [DaysDone.givesUp]. */
    val firstRefusedMs: Long? = null,
    /** Its newest stamp that went out with no answer yet (saved before sending; a 400 to it takes it back). */
    val sentMs: Long? = null,
    val unansweredFloorMs: Long? = null,
    /** The changes batch in flight when it was queued (capped); only that batch's answer or refusal removes it (ET-97). */
    val sendingFloorMs: Long? = null,
)

/**
 * Per account and programme: days last sent, what is still to send, and the floor of the next clear: [sentMaxMs]
 * (answered 2xx), [sendingMs] (the batch in flight), [unansweredMs] (an earlier batch never answered), [clearedMs].
 */
@Serializable
data class DaysDoneRecord(
    val userId: String,
    val programmeId: String,
    val sent: Set<Int> = emptySet(),
    val pending: List<PendingDay> = emptyList(),
    val clears: List<PendingClear> = emptyList(),
    val sentMaxMs: Long? = null,
    val sendingMs: Long? = null,
    val clearedMs: Long? = null,
    val unansweredMs: Long? = null,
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
    /** The server time reference from a days-done reply's Date header ([DaysDone.newServerReference]); kept over sign-out. */
    val serverSeenMs: Long? = null,
    /** Phone time when [serverSeenMs] was read; see [DaysDone.boundedServerMs]. */
    val serverSeenAtMs: Long? = null,
    /**
     * Account -> path ids whose refused clear was given up (ET-95); a path id goes only when a clear of that same path
     * gets a 2xx. Path ids, not programme ids: Delete all swaps an imported programme's path, so the old one stays here.
     */
    val clearGivenUp: Map<String, Set<String>> = emptyMap(),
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
        return put(seen, afterFloors(state.serverSeenMs, r.copy(pending = r.pending.filter { it.day !in days } + queued)))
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
            next = put(next, afterFloors(state.serverSeenMs, r.copy(pending = days.sortedBy { it.day })))
        }
        return tidy(next)
    }

    /**
     * "Delete all progress": last-sent days, pending changes and seen times go; [userId] queues a clear per [pathIds]
     * entry at max([atMs], floor): the record's sentMaxMs, clearedMs, sendingMs, unansweredMs and a replaced clear's floors.
     */
    fun clearAll(state: DaysDoneState, userId: String?, pathIds: Map<String, String>, atMs: Long): DaysDoneState {
        // A record getting no clear here also loses sentMaxMs, so tidy drops it and only queued clears remain.
        val cleared = { r: DaysDoneRecord -> userId != null && r.userId == userId && r.programmeId in pathIds }
        var next = state.copy(
            records = state.records.map {
                val keep = cleared(it)
                it.copy(
                    sent = emptySet(), pending = emptyList(), sentMaxMs = it.sentMaxMs.takeIf { keep },
                    sendingMs = it.sendingMs.takeIf { keep }, clearedMs = it.clearedMs.takeIf { keep },
                    unansweredMs = it.unansweredMs.takeIf { keep },
                )
            },
            seen = emptyMap(),
        )
        if (userId != null) for ((p, path) in pathIds) next = withClear(next, userId, p, path, atMs)
        return tidy(next)
    }

    /**
     * A clear of [path] at max([atMs], floor), replacing one waiting for the same path and taking its floors. Unanswered
     * stamps are capped at [unansweredCap]; sendingMs stays for its reply to settle.
     */
    private fun withClear(state: DaysDoneState, userId: String, programmeId: String, path: String, atMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: DaysDoneRecord(userId, programmeId)
        val old = r.clears.firstOrNull { it.pathId == path }
        val answered = listOfNotNull(r.sentMaxMs, r.clearedMs, old?.floorMs).maxOrNull()
        val cap = unansweredCap(maxOf(state.serverSeenMs ?: atMs, atMs))
        val unanswered = listOfNotNull(r.unansweredMs, old?.sentMs, old?.unansweredFloorMs).maxOrNull()?.let { minOf(it, cap) }
        // Kept apart, so a refusal of the batch in flight takes back only its own stamp.
        val inFlight = r.sendingMs?.let { minOf(it, cap) }
        val floor = listOfNotNull(answered, unanswered, inFlight).maxOrNull()
        val clear = PendingClear(path, maxOf(atMs, floor ?: atMs), floorMs = answered, unansweredFloorMs = unanswered, sendingFloorMs = inFlight)
        val clears = r.clears.filter { it.pathId != path } + clear
        return put(state, afterFloors(state.serverSeenMs, r.copy(clears = clears, sentMaxMs = null, clearedMs = null, unansweredMs = null)))
    }

    /**
     * The newest stamp an unanswered floor may keep when server time is [serverMs]: it refuses one over 24 h ahead; 1 s
     * less leaves changes moved to S + 1 room before `in_future`.
     */
    private fun unansweredCap(serverMs: Long): Long = plus(serverMs, SERVER_AHEAD_MS - CAP_ROOM_MS)

    private fun plus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private fun unansweredOf(c: PendingClear): Long? = listOfNotNull(c.unansweredFloorMs, c.sendingFloorMs).maxOrNull()

    private fun floorOf(c: PendingClear): Long? = listOfNotNull(c.floorMs, unansweredOf(c)).maxOrNull()

    /** [c] floored at [top] (when not null): its floor and stamp are raised to at least [top]. */
    private fun raise(c: PendingClear, top: Long?): PendingClear {
        if (top == null) return c
        val f = maxOf(c.floorMs ?: top, top)
        return c.copy(floorMs = f, clearedAtEpochMs = maxOf(c.clearedAtEpochMs, f))
    }

    /**
     * Pending changes at or before a waiting clear's floor, or a sent clear's [DaysDoneRecord.clearedMs], move just
     * after it, so they stay after a raised clear. With no clear waiting they go after sentMaxMs and the unanswered sends
     * too (capped at [serverMs] + 24 h - 1 s), 1 ms apart in order.
     */
    private fun afterFloors(serverMs: Long?, r: DaysDoneRecord): DaysDoneRecord {
        val top = (r.clears.mapNotNull { floorOf(it) } + listOfNotNull(r.clearedMs)).maxOrNull() ?: return r
        if (r.pending.none { it.changedAtEpochMs <= top }) return r
        // After an accepted clear, a day changed again is never stamped at a time it was already sent with (ET-97).
        val step = r.clears.isEmpty()
        val cap = unansweredCap(maxOf(serverMs ?: top, top))
        val unanswered = listOfNotNull(r.sendingMs, r.unansweredMs).maxOrNull()?.let { minOf(it, cap) }
        var last = if (step) listOfNotNull(top, r.sentMaxMs, unanswered).max() else top
        val after = plus(top, 1)
        return r.copy(pending = r.pending.map {
            // Harmless: at most 1000 days (0..MAX_DAY) step at most 1 s past the base; a capped base leaves that 1 s
            // (CAP_ROOM_MS), an answered one was accepted earlier and server time has moved on since (as for S + 1).
            if (it.changedAtEpochMs > top) it else if (!step) it.copy(changedAtEpochMs = after) else {
                last = plus(last, 1)
                it.copy(changedAtEpochMs = last)
            }
        })
    }

    /**
     * [req] is about to go out (saved first): a clear's saved stamp becomes its [PendingClear.sentMs]; a changes batch's
     * newest stamp becomes [DaysDoneRecord.sendingMs]; an earlier batch's one (not a resend) moves to unansweredMs.
     */
    fun sending(state: DaysDoneState, userId: String, req: DaysDoneRequest): DaysDoneState {
        val r = find(state, userId, req.programmeId) ?: return state
        val next = when (req) {
            is DaysDoneRequest.Clear -> r.copy(clears = r.clears.map {
                if (it.pathId != req.clear.pathId) it else it.copy(sentMs = maxOf(it.sentMs ?: it.clearedAtEpochMs, it.clearedAtEpochMs))
            })
            is DaysDoneRequest.Changes -> {
                val top = req.batch.changes.maxOfOrNull { it.changedAtMs }
                if (r.clears.isNotEmpty() || top == null) return state
                // Changes behind a clear are left. A resend of the same batch (same newest stamp) is not an earlier one.
                val earlier = r.sendingMs?.takeIf { it != top }
                r.copy(unansweredMs = listOfNotNull(r.unansweredMs, earlier).maxOrNull(), sendingMs = top)
            }
        }
        return put(state, next)
    }

    /**
     * The stamp S a re-stamp of [path]'s clear would get: max(min(serverMs, stamp, oldest pending - 1), floor), its
     * unanswered floors capped at [serverMs] + 24 h - 1 s, so an in_future refusal always resolves. Null when no clear waits.
     */
    fun restampAt(state: DaysDoneState, userId: String, programmeId: String, path: String, serverMs: Long): Long? {
        val r = find(state, userId, programmeId) ?: return null
        val c = r.clears.firstOrNull { it.pathId == path } ?: return null
        var base = minOf(serverMs, c.clearedAtEpochMs)
        r.pending.minOfOrNull { it.changedAtEpochMs }?.let { base = minOf(base, if (it == Long.MIN_VALUE) it else it - 1) }
        val unanswered = unansweredOf(c)?.let { minOf(it, unansweredCap(serverMs)) }
        return maxOf(base, c.floorMs ?: Long.MIN_VALUE, unanswered ?: Long.MIN_VALUE)
    }

    /** A 400 to the clear of [path] with [code]: it moves to [restampAt]'s S; pending changes at or before S move to S + 1. */
    fun restampClear(state: DaysDoneState, userId: String, programmeId: String, path: String, code: String, serverMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: return state
        val s = restampAt(state, userId, programmeId, path, serverMs) ?: return state
        val after = if (s == Long.MAX_VALUE) s else s + 1
        // Changes lifted only by the old floor (stamped up to it + 1) come down with a lowered clear, to S + 1.
        val oldTop = r.clears.firstOrNull { it.pathId == path }?.let { floorOf(it) }?.let { if (it == Long.MAX_VALUE) it else it + 1 }
        val pending = r.pending.map {
            if (it.changedAtEpochMs <= s || (oldTop != null && it.changedAtEpochMs <= oldTop)) it.copy(changedAtEpochMs = after) else it
        }
        val cap = unansweredCap(serverMs)
        val clears = r.clears.map {
            if (it.pathId != path) it else it.copy(
                clearedAtEpochMs = s, restampedFor = code,
                unansweredFloorMs = it.unansweredFloorMs?.let { u -> minOf(u, cap) }, sendingFloorMs = it.sendingFloorMs?.let { u -> minOf(u, cap) },
            )
        }
        // Other floors (another clear's, clearedMs) still hold.
        return put(state, afterFloors(serverMs, r.copy(pending = pending, clears = clears)))
    }

    /**
     * A 400 to the clear of [path]: its first-refusal time is set now, or re-anchored now if the clock moved back, and
     * its refused stamp no longer counts as sent.
     */
    fun markRefused(state: DaysDoneState, userId: String, programmeId: String, path: String, nowMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: return state
        // Refused, so its stamp was not stored and floors nothing.
        val clears = r.clears.map {
            if (it.pathId != path) it else it.copy(firstRefusedMs = anchor(it, nowMs), sentMs = it.sentMs?.takeIf { s -> s != it.clearedAtEpochMs })
        }
        return put(state, r.copy(clears = clears))
    }

    private fun anchor(c: PendingClear, nowMs: Long) = c.firstRefusedMs?.takeIf { it <= nowMs } ?: nowMs

    /**
     * True when a 400 with [code] that would hold [c] gives it up instead: never for [CLOCK_CODE]; else [GIVE_UP_AFTER_MS]
     * or more since its first refusal and at least [GIVE_UP_MIN_REFUSALS] holds counting this one.
     */
    fun givesUp(c: PendingClear, code: String, nowMs: Long): Boolean =
        code != CLOCK_CODE && c.refusals + 1 >= GIVE_UP_MIN_REFUSALS && nowMs - anchor(c, nowMs) >= GIVE_UP_AFTER_MS

    /**
     * The [judged] clear is given up if still pending unchanged (same stamp and re-stamp code): it goes, releasing the
     * changes held behind it, its floors stay for the next clear and its path id is remembered for [userId]. Else
     * [state] itself is returned. Its unanswered stamp is capped at [serverMs] + 24 h - 1 s; the batch in flight stays as sendingMs.
     */
    fun giveUpClear(state: DaysDoneState, userId: String, programmeId: String, judged: PendingClear, serverMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: return state
        val now = r.clears.firstOrNull { it.pathId == judged.pathId } ?: return state
        if (now.clearedAtEpochMs != judged.clearedAtEpochMs || now.restampedFor != judged.restampedFor) return state
        val ids = state.clearGivenUp[userId].orEmpty() + judged.pathId
        // An earlier stamp of it that went with no answer may still be stored (not the one just refused).
        val cap = unansweredCap(serverMs)
        val cleared = listOfNotNull(r.clearedMs, now.sentMs?.takeIf { it != now.clearedAtEpochMs }?.let { minOf(it, cap) }).maxOrNull()
        val rest = afterFloors(serverMs, r.copy(
            clears = r.clears.filter { it.pathId != judged.pathId }, clearedMs = cleared,
            sentMaxMs = listOfNotNull(r.sentMaxMs, now.floorMs).maxOrNull(),
            unansweredMs = listOfNotNull(r.unansweredMs, now.unansweredFloorMs?.let { minOf(it, cap) }).maxOrNull(),
        ))
        return tidy(put(state, rest)).copy(clearGivenUp = state.clearGivenUp + (userId to ids))
    }

    /** A clear of [path] refused again: it stays pending, held for 1 h doubling per refusal up to 24 h. */
    fun holdClear(state: DaysDoneState, userId: String, programmeId: String, path: String, nowMs: Long): DaysDoneState {
        val r = find(state, userId, programmeId) ?: return state
        val clears = r.clears.map {
            if (it.pathId != path) it else {
                val n = it.refusals + 1
                it.copy(refusals = n, notBeforeEpochMs = nowMs + minOf(HOLD_BASE_MS shl (n - 1).coerceIn(0, 5), Outbox.MAX_RETRY_AFTER_MS))
            }
        }
        return put(state, r.copy(clears = clears))
    }

    /** False while [c] is held; a hold more than the 24 h cap plus an hour ahead (clock moved back) counts as over. */
    fun due(c: PendingClear, nowMs: Long): Boolean {
        val at = c.notBeforeEpochMs ?: return true
        return at <= nowMs || at - nowMs > Outbox.MAX_RETRY_AFTER_MS + HOLD_BASE_MS
    }

    /** The clear of [path] still waiting for [programmeId], if any. */
    fun pendingClear(state: DaysDoneState, userId: String, programmeId: String, path: String): PendingClear? =
        find(state, userId, programmeId)?.clears?.firstOrNull { it.pathId == path }

    /** True while [programmeId] has a clear waiting: its changes are held so none can land at or before a later re-stamp. */
    fun hasClear(state: DaysDoneState, userId: String, programmeId: String): Boolean =
        find(state, userId, programmeId)?.clears?.isNotEmpty() == true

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
        state.copy(records = state.records.filter { it.userId != userId }, waits = state.waits - userId, clearGivenUp = state.clearGivenUp - userId)

    /**
     * 403 `too_many_programmes`: the server stored nothing for [programmeId], so its pending changes and clears for
     * [userId] go (the batch in flight too); last-sent stays as it was, and a later new change may try once more.
     */
    fun dropProgramme(state: DaysDoneState, userId: String, programmeId: String): DaysDoneState =
        find(state, userId, programmeId)?.let { tidy(put(state, it.copy(pending = emptyList(), clears = emptyList(), sendingMs = null))) } ?: state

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

    /** [req] was refused for good (changes answered 400, or an unusable path id): it goes without changing last-sent. */
    fun dropped(state: DaysDoneState, userId: String, req: DaysDoneRequest): DaysDoneState = settle(state, userId, req, updateSent = false)

    fun waitUntil(state: DaysDoneState, userId: String, untilMs: Long, attempts: Int): DaysDoneState =
        state.copy(waits = state.waits + (userId to DaysDoneWait(untilMs, attempts)))

    fun clearWait(state: DaysDoneState, userId: String): DaysDoneState = state.copy(waits = state.waits - userId)

    /**
     * When [userId] has something to send (clears only, with [changes] false): null when nothing; never before
     * [nowMs]; a held clear counts from its hold, changes behind a clear count with it; a wait past the 24 h cap is due now.
     */
    fun nextRunAt(state: DaysDoneState, userId: String?, nowMs: Long, changes: Boolean = true): Long? {
        if (userId.isNullOrBlank()) return null
        var earliest: Long? = null
        for (r in state.records) if (r.userId == userId) {
            for (c in r.clears) earliest = minOf(earliest ?: Long.MAX_VALUE, if (due(c, nowMs)) nowMs else c.notBeforeEpochMs!!)
            if (changes && r.clears.isEmpty() && r.pending.isNotEmpty()) earliest = nowMs
        }
        if (earliest == null) return null
        val until = state.waits[userId]?.untilEpochMs ?: nowMs
        val wait = if (until - nowMs > Outbox.MAX_RETRY_AFTER_MS) nowMs else until
        return maxOf(earliest, wait, nowMs)
    }

    private fun settle(state: DaysDoneState, userId: String, req: DaysDoneRequest, updateSent: Boolean): DaysDoneState {
        val r = find(state, userId, req.programmeId) ?: return state
        val next = when (req) {
            // By path, as the request may predate a re-stamp; a newer Clear all of the same path stays when sent.
            is DaysDoneRequest.Clear -> {
                val path = req.clear.pathId
                val gone = r.clears.filter { it.pathId == path && (!updateSent || it.clearedAtEpochMs <= req.clear.clearedAtEpochMs) }
                val rest = r.clears - gone.toSet()
                if (!updateSent) r.copy(clears = rest) else {
                    // An accepted clear's stamp floors a newer clear of its path still waiting, and the next Clear all;
                    // an earlier stamp of it sent with no answer joins capped, as the server refuses one over 24 h ahead.
                    val stamp = req.clear.clearedAtEpochMs
                    val cap = unansweredCap(maxOf(state.serverSeenMs ?: stamp, stamp))
                    val top = maxOf(stamp, gone.mapNotNull { it.sentMs }.maxOrNull()?.let { minOf(it, cap) } ?: stamp)
                    val clears = rest.map { if (it.pathId == path) raise(it, top) else it }
                    // Changes held behind it, and later ones, stay stamped after it (S + 1).
                    afterFloors(state.serverSeenMs, r.copy(clears = clears, sentMaxMs = maxOf(r.sentMaxMs ?: top, top), clearedMs = maxOf(r.clearedMs ?: top, top)))
                }
            }
            is DaysDoneRequest.Changes -> {
                val gone = req.batch.changes.map { PendingDay(it.day, it.done, it.changedAtMs) }.toSet()
                // Only changes still pending as sent count: a Clear all or backfill meanwhile reset last-sent.
                val still = r.pending.filter { it in gone }
                val sent = if (!updateSent) r.sent else still.fold(r.sent) { s, c -> if (c.done) s + c.day else s - c.day }
                // An accepted stamp floors the clears queued since it was sent, else the next one's.
                val batchTop = req.batch.changes.maxOfOrNull { it.changedAtMs }
                val top = batchTop?.takeIf { updateSent }
                // This batch, if it was the one in flight, no longer floors a clear as unanswered: answered or refused.
                // Older unanswered stamps stay (ET-97).
                val settled = batchTop != null && batchTop == r.sendingMs
                val clears = r.clears.map { raise(if (settled) it.copy(sendingFloorMs = null) else it, top) }
                val sentMax = if (top == null || r.clears.isNotEmpty()) r.sentMaxMs else maxOf(r.sentMaxMs ?: top, top)
                // Answered (counted above, or in the clears' floors) or refused: no longer in flight.
                val sending = r.sendingMs?.takeIf { it != batchTop }
                afterFloors(state.serverSeenMs, r.copy(sent = sent, pending = r.pending.filter { it !in gone }, clears = clears, sentMaxMs = sentMax, sendingMs = sending))
            }
        }
        // A clear the server accepted clears that path's days there again; other given-up paths stay.
        val ids = if (req is DaysDoneRequest.Clear) state.clearGivenUp[userId].orEmpty() - req.clear.pathId else emptySet()
        val givenUp = if (!updateSent || req !is DaysDoneRequest.Clear) state.clearGivenUp
            else if (ids.isEmpty()) state.clearGivenUp - userId else state.clearGivenUp + (userId to ids)
        return tidy(put(state, next)).copy(clearGivenUp = givenUp)
    }

    private fun find(state: DaysDoneState, userId: String, programmeId: String) =
        state.records.firstOrNull { it.userId == userId && it.programmeId == programmeId }

    private fun put(state: DaysDoneState, r: DaysDoneRecord): DaysDoneState {
        val others = state.records.filterNot { it.userId == r.userId && it.programmeId == r.programmeId }
        return state.copy(records = others + r)
    }

    private fun tidy(state: DaysDoneState) =
        state.copy(records = state.records.filter {
            it.sent.isNotEmpty() || it.pending.isNotEmpty() || it.clears.isNotEmpty() || it.sentMaxMs != null || it.sendingMs != null || it.clearedMs != null ||
                it.unansweredMs != null
        })

    /** A path segment the contract allows and that is not "." or "..". */
    fun safePathId(id: String): Boolean = ResultExport.isValidId(id) && id.any { it != '.' }

    /** Programmes whose seen times are kept (most recently changed first). */
    const val MAX_SEEN_PROGRAMMES = 50
    /** A re-refused clear's first hold; it doubles per refusal up to [Outbox.MAX_RETRY_AFTER_MS]. */
    const val HOLD_BASE_MS = 3600_000L
    /** A refused clear is given up this long after its first refusal (ET-95)... */
    const val GIVE_UP_AFTER_MS = 7L * 24 * 3600_000L
    /** ...and only once it has been held at least this many times, counting the last. */
    const val GIVE_UP_MIN_REFUSALS = 8
    /** The server's code for a stamp over 24 h ahead (backend results.ReasonInFuture): a clock refusal, never given up. */
    const val CLOCK_CODE = "in_future"
    /** With no server time known, a re-stamp uses phone time this far back (the server allows 24 h ahead). */
    const val SERVER_TIME_MARGIN_MS = 48 * 3600_000L
    /** How far after its own time the server stores a stamp (backend results.MaxFutureSkew). */
    const val SERVER_AHEAD_MS = 24 * 3600_000L
    /** How far under server time + [SERVER_AHEAD_MS] an unanswered floor is capped. */
    const val CAP_ROOM_MS = 1000L
    /** A Date may rise at most the phone time since the last one taken plus this (latency, drift). */
    const val SERVER_RISE_MARGIN_MS = 5 * 60_000L
    /** A Date taken as is once the last one taken is this much phone time old, so a wrong one cannot hold the bound. */
    const val SERVER_RECHECK_MS = 24 * 3600_000L
    /** A Date header before 2025-01-01T00:00:00Z is implausible: never used for a re-stamp nor saved. */
    const val MIN_SERVER_MS = 1735689600000L
    /** A Date header more than a year after phone time is implausible too, treated as one before [MIN_SERVER_MS]. */
    const val MAX_SERVER_AHEAD_MS = 365L * 24 * 3600_000L

    /** True when a reply's Date [ms] may be used for a re-stamp and saved: from [MIN_SERVER_MS] to a year after [nowMs]. */
    fun plausibleServerMs(ms: Long, nowMs: Long): Boolean = ms >= MIN_SERVER_MS && ms - nowMs <= MAX_SERVER_AHEAD_MS

    /**
     * The server time to use for a plausible Date [dateMs] read at phone time [nowMs] (ET-97): at most [refMs] (the saved
     * reference, read at phone time [refAtMs]) + the phone time since + [SERVER_RISE_MARGIN_MS]; a lower Date is used as is.
     */
    fun boundedServerMs(refMs: Long?, refAtMs: Long?, dateMs: Long, nowMs: Long): Long {
        val expected = expectedServerMs(refMs, refAtMs, nowMs) ?: return dateMs
        return minOf(dateMs, plus(expected, SERVER_RISE_MARGIN_MS))
    }

    /**
     * True when [dateMs] replaces the saved reference: within [SERVER_RISE_MARGIN_MS] of the expected time, with no
     * reference, after the phone clock moved back, or [SERVER_RECHECK_MS] after it. A lower Date decides only its own run,
     * so one stale or stepped Date cannot clamp correct ones for a day.
     */
    fun newServerReference(refMs: Long?, refAtMs: Long?, dateMs: Long, nowMs: Long): Boolean {
        val expected = expectedServerMs(refMs, refAtMs, nowMs) ?: return true
        return dateMs >= expected - SERVER_RISE_MARGIN_MS && dateMs <= plus(expected, SERVER_RISE_MARGIN_MS)
    }

    /** [refMs] + the phone time since [refAtMs]; null (no bound) when either is missing, stale or the clock moved back. */
    private fun expectedServerMs(refMs: Long?, refAtMs: Long?, nowMs: Long): Long? {
        if (refMs == null || refAtMs == null || refAtMs > nowMs) return null
        val elapsed = nowMs - refAtMs // negative only on overflow: no bound
        if (elapsed < 0 || elapsed > SERVER_RECHECK_MS) return null
        return plus(refMs, elapsed)
    }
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
        return UploadHttpReply(r.code, r.body.ifEmpty { null }, retryAfter, AuthApi.httpDateMs(r.date))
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
        /** Clears (programme to path) re-stamped in this run: at most once each, so cycling codes cannot loop. */
        val restamped = HashSet<Pair<String, String>>()
        /** The server time from this run's latest plausible Date, bounded by [DaysDone.boundedServerMs]. */
        var serverMs: Long? = null
        /** The reference Date and the phone time it was read; saved with the next outcome, not as a write of its own. */
        var refMs: Long? = state.serverSeenMs
        var refAtMs: Long? = state.serverSeenAtMs
        var refNew = false

        /** Clears first (each as currently saved, skipping held ones), then changes rebuilt from the saved state. */
        suspend fun drain(): DaysDoneRunResult {
            try {
                for (req in DaysDone.requests(state, userId, changes = false)) {
                    if (req !is DaysDoneRequest.Clear || req.programmeId in refused) continue
                    val c = DaysDone.pendingClear(state, userId, req.programmeId, req.clear.pathId) ?: continue
                    if (!DaysDone.due(c, nowMs())) continue
                    val now = DaysDoneRequest.Clear(req.programmeId, c)
                    if (!DaysDone.safePathId(c.pathId)) apply { DaysDone.dropped(it, userId, now) } else send(now, c.pathId)
                }
                if (agreed) for (req in DaysDone.requests(state, userId)) {
                    if (req !is DaysDoneRequest.Changes || req.programmeId in refused) continue
                    if (DaysDone.hasClear(state, userId, req.programmeId)) continue
                    val path = resolve(req.programmeId)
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

        suspend fun send(asRead: DaysDoneRequest, path: String) {
            // Its stamp is saved before it goes (a lost reply may hide a stored change); then sent as saved now.
            apply { DaysDone.sending(it, userId, asRead) }
            val req = when (asRead) {
                is DaysDoneRequest.Clear ->
                    DaysDoneRequest.Clear(asRead.programmeId, DaysDone.pendingClear(state, userId, asRead.programmeId, asRead.clear.pathId) ?: return)
                is DaysDoneRequest.Changes -> if (DaysDone.hasClear(state, userId, asRead.programmeId)) return else asRead
            }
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
                status == 400 && req is DaysDoneRequest.Clear -> refusedClear(req, path, r)
                status == 400 -> {
                    // Permanent (e.g. a stamp too far ahead): this one request goes; only a code is logged.
                    val code = ResultsReply.errorCode(r.body)?.takeIf { CODE.matches(it) } ?: "bad_request"
                    log("upload: days done refused (400 $code)")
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

        /**
         * A 400 to a clear (usually a phone clock over a day fast): a new code, or a server time that
         * would stamp it earlier, re-stamps it and retries once now (once per clear per run); else it is held (backing
         * off), or given up per [DaysDone.givesUp], and the run carries on. Only codes are logged.
         */
        suspend fun refusedClear(req: DaysDoneRequest.Clear, path: String, r: UploadHttpReply) {
            val code = ResultsReply.errorCode(r.body)?.takeIf { CODE.matches(it) } ?: "bad_request"
            log("upload: days_done_clear_refused $code")
            // As saved now, so a Clear all that replaced it meanwhile counts as new.
            val current = store.state() ?: state
            val c = DaysDone.pendingClear(current, userId, req.programmeId, path) ?: return
            val server = serverMs ?: maxOf(current.serverSeenMs ?: Long.MIN_VALUE, nowMs() - DaysDone.SERVER_TIME_MARGIN_MS)
            val s = DaysDone.restampAt(current, userId, req.programmeId, path, server)
            val changed = c.restampedFor != code || (s != null && s < c.clearedAtEpochMs)
            val now = nowMs()
            if (changed && restamped.add(req.programmeId to path)) {
                apply { DaysDone.restampClear(DaysDone.markRefused(it, userId, req.programmeId, path, now), userId, req.programmeId, path, code, server) }
                log("upload: days_done_clear_restamped")
                val again = DaysDone.pendingClear(state, userId, req.programmeId, path) ?: return
                send(DaysDoneRequest.Clear(req.programmeId, again), path)
            } else if (DaysDone.givesUp(c, code, now)) {
                // Its changes are no longer held: the changes pass below sends them. A clear replaced meanwhile is left as is.
                var gaveUp = false
                apply { old -> DaysDone.giveUpClear(old, userId, req.programmeId, c, server).also { gaveUp = it !== old } }
                if (gaveUp) log("upload: days_done_clear_given_up $code")
            } else {
                apply { DaysDone.holdClear(DaysDone.markRefused(it, userId, req.programmeId, path, now), userId, req.programmeId, path, now) }
                log("upload: days_done_clear_held $code")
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
                }.also { reply -> reply.serverDateMs?.takeIf { DaysDone.plausibleServerMs(it, nowMs()) }?.let { seeDate(it) } }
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

        /** The latest Date, not the largest: one wrong Date sways only the decisions until the next reply. */
        fun seeDate(dateMs: Long) {
            val now = nowMs()
            serverMs = DaysDone.boundedServerMs(refMs, refAtMs, dateMs, now)
            if (DaysDone.newServerReference(refMs, refAtMs, dateMs, now)) { refMs = dateMs; refAtMs = now; refNew = true }
        }

        /** Saves [change], with the run's server-time reference folded in before it (an accepted clear's cap) and saved with it. */
        suspend fun apply(change: (DaysDoneState) -> DaysDoneState) {
            val ms = refMs; val at = refAtMs
            val fold = { s: DaysDoneState -> if (!refNew) s else s.copy(serverSeenMs = ms, serverSeenAtMs = at) }
            val saved = store.apply { old -> fold(change(fold(old))) }
            state = saved ?: throw Stopped(DaysDoneStop.SaveFailed, nowMs() + Outbox.BASE_BACKOFF_MS)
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
