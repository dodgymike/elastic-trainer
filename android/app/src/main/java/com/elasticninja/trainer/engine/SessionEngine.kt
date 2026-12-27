package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.ExerciseLog
import kotlin.math.roundToLong

/** One resolved exercise in the session, with sets/reps/timing already decided. */
data class PlanItem(
    val exercise: Exercise,
    val sets: Int,
    val reps: Int,
    val holdSeconds: Int,
    val repSeconds: Double,
    val restSeconds: Int,
    /** "left"/"right" when a perSide exercise was split into two items; null otherwise. */
    val side: String? = null,
    /** Timer-step label ("Set 1 of 3", "Get ready") for items compiled from a TimerPlan; null otherwise. */
    val label: String? = null,
    /** Step kind of the WORK phase for compiled items; a non-work kind is a standalone non-work hold. */
    val stepKind: StepKind? = null,
    /** Label and kind of the REST phase after this item, for compiled items ("Rest", "Switch sides"). */
    val restLabel: String? = null,
    val restKind: StepKind? = null,
    /** The dose (card) this item came from, so two consecutive doses of one exercise stay apart; null for v1 sessions. */
    val groupId: String? = null,
)

enum class Phase { READY, WORK, REST, DONE }

data class EngineState(
    val phase: Phase,
    val itemIndex: Int,
    val itemCount: Int,
    val item: PlanItem?,
    val nextItem: PlanItem?,
    val setNumber: Int,          // 1-based
    val totalSets: Int,
    val currentRep: Int,         // reps completed in this set (REPS kind)
    val targetReps: Int,
    val phaseElapsedMs: Long,
    val phaseDurationMs: Long,
    val sessionElapsedMs: Long,  // active time, excludes pauses
    val estimatedRemainingMs: Long,
    val paused: Boolean,
) {
    val phaseRemainingMs: Long get() = (phaseDurationMs - phaseElapsedMs).coerceAtLeast(0)
}

sealed interface EngineEvent {
    data class PhaseStarted(val phase: Phase, val item: PlanItem?, val setNumber: Int) : EngineEvent
    /** A rep has just been completed; speak [rep]. */
    data class Rep(val rep: Int, val of: Int) : EngineEvent
    /** Whole seconds left in a timed phase (emitted at 3, 2, 1). */
    data class Countdown(val secondsLeft: Int) : EngineEvent
    data object Finished : EngineEvent
}

/**
 * Pure state machine for one training session. No Android, no clocks: callers pass
 * monotonic `nowMs` to every call. Flow: READY -> (WORK -> REST)* -> DONE; no REST after the last set.
 * A [readyMs] of 0 skips READY entirely: no READY event, the first WORK starts at once.
 */
class SessionEngine(
    plan: List<PlanItem>,
    private val readyMs: Long = 5_000,
) {
    private val items: MutableList<PlanItem> = plan.map {
        it.copy(
            sets = it.sets.coerceAtLeast(1),
            reps = it.reps.coerceAtLeast(0),
            holdSeconds = it.holdSeconds.coerceAtLeast(0),
            repSeconds = finitePace(it.repSeconds, it.exercise.defaultRepSeconds),
            restSeconds = it.restSeconds.coerceIn(0, MAX_REST_SECONDS),
        )
    }.toMutableList()

    private class SetRecord(val reps: Int, val workMs: Long, val full: Boolean)

    // All timing runs on a virtual "active" clock [t] that only advances while not paused.
    private var started = false
    private var paused = false
    private var lastNow = 0L
    private var t = 0L

    private var phase = Phase.READY
    private var idx = 0
    private var set = 1
    private var phaseStart = 0L
    private var curRep = 0
    private var lastRepAt = 0L
    private var nextCountdown = 0
    private var sessionStart: Long? = null
    private var doneAt: Long? = null

    private val records: List<MutableMap<Int, SetRecord>> = items.map { mutableMapOf() }
    private val pending = mutableListOf<EngineEvent>()

    val state: EngineState
        get() {
            val item = if (phase == Phase.DONE) null else items.getOrNull(idx)
            val elapsed = if (phase == Phase.DONE) 0L else t - phaseStart
            val duration = if (phase == Phase.DONE) 0L else phaseDuration()
            val session = sessionStart?.let { (doneAt ?: t) - it } ?: 0L
            return EngineState(
                phase = phase,
                itemIndex = idx,
                itemCount = items.size,
                item = item,
                nextItem = if (phase == Phase.DONE) null else items.getOrNull(idx + 1),
                setNumber = set,
                totalSets = items.getOrNull(idx)?.sets ?: 0,
                currentRep = if (isRepsWork()) curRep else 0,
                targetReps = item?.takeIf { it.exercise.kind == ExerciseKind.REPS }?.reps ?: 0,
                phaseElapsedMs = elapsed,
                phaseDurationMs = duration,
                sessionElapsedMs = session,
                estimatedRemainingMs = estimateRemaining(),
                paused = paused,
            )
        }

    fun start(nowMs: Long): List<EngineEvent> {
        if (started) return tick(nowMs)
        started = true
        lastNow = nowMs
        t = 0L
        val out = mutableListOf<EngineEvent>()
        if (items.isEmpty()) {
            sessionStart = 0L
            enterDone(0L, out)
        } else if (readyMs <= 0) {
            sessionStart = 0L
            enterWork(0 to 1, 0L, out)
            run(out)
        } else {
            enterTimed(Phase.READY, 0L, out)
            run(out)
        }
        return out
    }

    fun tick(nowMs: Long): List<EngineEvent> {
        if (!started || paused) return emptyList()
        return act(nowMs) {}
    }

    fun pause(nowMs: Long) {
        if (!started || paused) return
        advance(nowMs)
        run(pending)  // events due before the pause are delivered by the next call
        paused = true
    }

    fun resume(nowMs: Long) {
        if (!paused) return
        paused = false
        lastNow = maxOf(lastNow, nowMs)
    }

    /** Skip the rest of the current phase (WORK -> REST, REST -> next WORK). */
    fun skip(nowMs: Long): List<EngineEvent> {
        if (!started) return emptyList()
        return act(nowMs) { out ->
            when (phase) {
                Phase.READY -> finishPhase(t, out)
                Phase.WORK -> endWork(t, full = false, out)
                Phase.REST -> enterWork(next(idx, set)!!, t, out)
                Phase.DONE -> Unit
            }
        }
    }

    /** Jump back to the start of the previous exercise (or restart the current one). */
    fun previous(nowMs: Long): List<EngineEvent> {
        if (!started) return emptyList()
        return act(nowMs) { out ->
            if (phase == Phase.DONE) return@act
            val progressed = set > 1 || phase == Phase.REST ||
                (phase == Phase.WORK && t - phaseStart > PREVIOUS_GRACE_MS)
            val target = if (progressed || phase == Phase.READY) idx else (idx - 1).coerceAtLeast(0)
            for (i in target..idx) records[i].clear()
            if (sessionStart == null) sessionStart = t
            enterWork(target to 1, t, out)
        }
    }

    /**
     * Change rep pace from the next rep. During REST before a different exercise it targets that
     * upcoming item (state.nextItem). Applies to both halves of a per-side pair. NaN/infinite is ignored.
     */
    fun setRepSeconds(seconds: Double) {
        if (!seconds.isFinite() || items.isEmpty() || phase == Phase.DONE) return
        val i = if (phase == Phase.REST) next(idx, set)?.first ?: idx else idx
        val v = seconds.coerceIn(MIN_REP_SECONDS, MAX_REP_SECONDS)
        for (j in withTwin(i)) items[j] = items[j].copy(repSeconds = v)
        // A faster pace whose boundary has already passed completes the rep now, not retroactively.
        if (isRepsWork() && lastRepAt + repMs(idx) < t) lastRepAt = t - repMs(idx)
    }

    /**
     * Change rest for the current item (and its per-side twin); a running rest, including the one
     * between exercises, is adjusted immediately. Values are clamped to 0..600 s.
     */
    fun setRestSeconds(seconds: Int) {
        if (items.isEmpty() || phase == Phase.DONE) return
        val v = seconds.coerceIn(0, MAX_REST_SECONDS)
        for (j in withTwin(idx)) items[j] = items[j].copy(restSeconds = v)
        if (phase == Phase.REST) {
            // An already-elapsed rest ends now (next tick), not retroactively.
            if (phaseStart + phaseDuration() < t) phaseStart = t - phaseDuration()
            val end = phaseStart + phaseDuration()
            // Drop countdowns whose moment has passed; re-arm ones a longer rest moved into the future.
            while (nextCountdown > 0 && end - nextCountdown * 1000L < t) nextCountdown--
            var rearm = 3
            while (rearm > nextCountdown && (rearm * 1000L > phaseDuration() || end - rearm * 1000L <= t)) rearm--
            nextCountdown = maxOf(nextCountdown, rearm)
        }
    }

    fun logs(): List<ExerciseLog> = items.mapIndexed { i, item ->
        val sets = records[i].toMutableMap()
        if (phase == Phase.WORK && idx == i) {
            sets[set] = SetRecord(if (isRepsWork()) curRep else 0, t - phaseStart, full = false)
        }
        val full = sets.values.count { it.full }
        ExerciseLog(
            exerciseId = item.exercise.id,
            setsCompleted = full,
            repsCompleted = sets.values.sumOf { it.reps },
            workSeconds = ((sets.values.sumOf { it.workMs } + 500) / 1000).toInt(),
            skipped = full < item.sets,
        )
    }

    // --- internals ---

    private inline fun act(nowMs: Long, action: (MutableList<EngineEvent>) -> Unit): List<EngineEvent> {
        val out = mutableListOf<EngineEvent>()
        out += pending
        pending.clear()
        advance(nowMs)
        run(out)
        action(out)
        run(out)
        return out
    }

    private fun advance(nowMs: Long) {
        if (!paused && nowMs > lastNow) t += nowMs - lastNow
        lastNow = maxOf(lastNow, nowMs)
    }

    /** [i] plus the other half of its per-side pair, if any. */
    private fun withTwin(i: Int): List<Int> {
        val side = items[i].side ?: return listOf(i)
        val j = if (side == "left") i + 1 else i - 1
        val twin = items.getOrNull(j)
        return if (twin != null && twin.side != null && twin.side != side && twin.exercise.id == items[i].exercise.id) {
            listOf(i, j)
        } else listOf(i)
    }

    private fun isRepsWork() = phase == Phase.WORK && items[idx].exercise.kind == ExerciseKind.REPS

    private fun repMs(i: Int): Long = (items[i].repSeconds * 1000).roundToLong()

    private fun workMs(i: Int): Long = when (items[i].exercise.kind) {
        ExerciseKind.REPS -> items[i].reps * repMs(i)
        ExerciseKind.HOLD -> items[i].holdSeconds * 1000L
    }

    private fun phaseDuration(): Long = when (phase) {
        Phase.READY -> readyMs
        Phase.REST -> items[idx].restSeconds * 1000L
        Phase.WORK -> if (isRepsWork()) {
            (lastRepAt - phaseStart) + (items[idx].reps - curRep) * repMs(idx)
        } else {
            workMs(idx)
        }
        Phase.DONE -> 0L
    }

    private fun next(i: Int, s: Int): Pair<Int, Int>? = when {
        s < items[i].sets -> i to s + 1
        i + 1 < items.size -> i + 1 to 1
        else -> null
    }

    /** Process every rep, countdown and phase end that is due at or before [t], in order. */
    private fun run(out: MutableList<EngineEvent>) {
        while (true) {
            when {
                phase == Phase.DONE -> return
                isRepsWork() -> {
                    val reps = items[idx].reps
                    if (curRep >= reps) {
                        endWork(lastRepAt, full = true, out)
                        continue
                    }
                    val boundary = lastRepAt + repMs(idx)
                    if (boundary > t) return
                    curRep++
                    lastRepAt = boundary
                    out += EngineEvent.Rep(curRep, reps)
                }
                else -> {
                    val end = phaseStart + phaseDuration()
                    if (nextCountdown > 0) {
                        val at = end - nextCountdown * 1000L
                        if (at <= t) {
                            out += EngineEvent.Countdown(nextCountdown)
                            nextCountdown--
                            continue
                        }
                    }
                    if (end > t) return
                    finishPhase(end, out)
                }
            }
        }
    }

    private fun finishPhase(at: Long, out: MutableList<EngineEvent>) {
        when (phase) {
            Phase.READY -> {
                sessionStart = at
                enterWork(0 to 1, at, out)
            }
            Phase.WORK -> endWork(at, full = true, out)
            Phase.REST -> enterWork(next(idx, set)!!, at, out)
            Phase.DONE -> Unit
        }
    }

    private fun endWork(at: Long, full: Boolean, out: MutableList<EngineEvent>) {
        val item = items[idx]
        val reps = when (item.exercise.kind) {
            ExerciseKind.REPS -> if (full) item.reps else curRep
            ExerciseKind.HOLD -> 0  // holds are not reps; sets and workSeconds still count
        }
        records[idx][set] = SetRecord(reps, at - phaseStart, full)
        val n = next(idx, set)
        when {
            n == null -> enterDone(at, out)
            item.restSeconds == 0 -> enterWork(n, at, out)
            else -> enterTimed(Phase.REST, at, out)
        }
    }

    private fun enterWork(target: Pair<Int, Int>, at: Long, out: MutableList<EngineEvent>) {
        idx = target.first
        set = target.second
        curRep = 0
        lastRepAt = at
        enterTimed(Phase.WORK, at, out)
    }

    private fun enterTimed(p: Phase, at: Long, out: MutableList<EngineEvent>) {
        phase = p
        phaseStart = at
        out += EngineEvent.PhaseStarted(p, items[idx], set)
        // Countdowns only for timed phases, and only those that fit (a 2 s phase gives 2, 1).
        nextCountdown = if (isRepsWork()) 0 else 3
        val duration = phaseDuration()
        while (nextCountdown > 0 && nextCountdown * 1000L > duration) nextCountdown--
    }

    private fun enterDone(at: Long, out: MutableList<EngineEvent>) {
        phase = Phase.DONE
        phaseStart = at
        doneAt = at
        nextCountdown = 0
        out += EngineEvent.PhaseStarted(Phase.DONE, null, set)
        out += EngineEvent.Finished
    }

    private fun estimateRemaining(): Long {
        if (items.isEmpty() || phase == Phase.DONE) return 0L
        val current = if (started) (phaseDuration() - (t - phaseStart)).coerceAtLeast(0) else phaseDuration()
        fun restAfter(i: Int, s: Int) = if (next(i, s) == null) 0L else items[i].restSeconds * 1000L
        var total = current
        var p: Pair<Int, Int>? = when (phase) {
            Phase.READY -> 0 to 1
            Phase.WORK -> { total += restAfter(idx, set); next(idx, set) }
            else -> next(idx, set)
        }
        while (p != null) {
            total += workMs(p.first) + restAfter(p.first, p.second)
            p = next(p.first, p.second)
        }
        return total
    }

    private companion object {
        const val DEFAULT_REP_SECONDS = 3.0

        fun finitePace(s: Double, fallback: Double): Double =
            (if (s.isFinite()) s else if (fallback.isFinite()) fallback else DEFAULT_REP_SECONDS)
                .coerceIn(MIN_REP_SECONDS, MAX_REP_SECONDS)

        const val MIN_REP_SECONDS = 0.5
        const val MAX_REP_SECONDS = 30.0
        const val MAX_REST_SECONDS = StepCompiler.MAX_REST_SECONDS
        const val PREVIOUS_GRACE_MS = 2_000L
    }
}
