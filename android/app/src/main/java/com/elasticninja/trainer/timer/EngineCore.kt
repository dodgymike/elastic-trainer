package com.elasticninja.trainer.timer

import com.elasticninja.trainer.audio.SpeechCues
import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.ExerciseLogs
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.model.ExerciseKind
import kotlin.math.roundToLong

/**
 * A [TimerCore] on [SessionEngine] (D12), for compiled Steps (readyMs = 0) and rep plans. Pure: no
 * Android, time injected. Beeps and step changes match StepClock; it adds Rep cues and the voice's
 * lines (audio/SpeechCues) as [TimerCue.Speak], so the service can count reps with the screen off.
 */
class EngineCore(
    private val plan: List<PlanItem>,
    private val readyMs: Long = 0,
) : TimerCore {

    private class Seg(val item: Int, val set: Int, val phase: Phase)

    // Every step the run can show, in order; a step's index matches StepClock's for a compiled Steps plan.
    private val segs: List<Seg> = buildList {
        if (readyMs > 0 && plan.isNotEmpty()) add(Seg(0, 1, Phase.READY))
        plan.forEachIndexed { i, item ->
            val sets = item.sets.coerceAtLeast(1)
            for (s in 1..sets) {
                add(Seg(i, s, Phase.WORK))
                val last = i == plan.lastIndex && s == sets
                if (!last && (item.restSeconds > 0 || item.restLabel != null || item.stepKind == null)) add(Seg(i, s, Phase.REST))
            }
        }
    }
    private val workSegs: List<Int> = segs.indices.filter { segs[it].phase == Phase.WORK && plan[segs[it].item].stepKind?.isWork != false }

    private var engine = SessionEngine(plan, readyMs)
    private var cues = SpeechCues()
    private var started = false
    private var reported = false
    private val buffer = mutableListOf<TimerCue>()
    // Clock reading of the last call that advanced the engine; msUntilNextCue projects from it.
    private var lastCallMs = 0L

    override var isRunning = false
        private set
    override val isFinished: Boolean get() = started && engine.state.phase == Phase.DONE

    override fun start(nowMs: Long): List<TimerCue> {
        if (isRunning) {
            pump(nowMs)
            return drain()
        }
        if (isFinished) reset()
        isRunning = true
        lastCallMs = nowMs
        if (!started) {
            started = true
            emit(engine.start(nowMs), first = true)
        } else {
            engine.resume(nowMs)
            emit(engine.tick(nowMs))
        }
        settle()
        return drain()
    }

    override fun stop(nowMs: Long): List<TimerCue> {
        pump(nowMs)
        if (isRunning) {
            engine.pause(nowMs)
            isRunning = false
        }
        return drain()
    }

    /** Back to the start, not running; a fresh engine, so edits made during the run are dropped. */
    override fun reset() {
        engine = SessionEngine(plan, readyMs)
        cues = SpeechCues()
        started = false
        reported = false
        isRunning = false
        buffer.clear()
    }

    override fun tick(nowMs: Long): List<TimerCue> {
        pump(nowMs)
        return drain()
    }

    override fun skip(nowMs: Long): List<TimerCue> = act(nowMs) { engine.skip(it) }

    /** During a rep run's Get ready this is a no-op: SessionEngine's previous would skip straight to work. */
    override fun previous(nowMs: Long): List<TimerCue> = act(nowMs) {
        if (engine.state.phase == Phase.READY) emptyList() else engine.previous(it)
    }

    /** Cues a shortened rest crosses (it ends now) are returned at once, not on the next tick. */
    override fun adjustRest(deltaSeconds: Int, nowMs: Long): RestAdjustment {
        pump(nowMs)
        val s = engine.state
        val item = s.item
        // Nothing to change when done, or in a standalone Get ready / Easy hold (it has no rest of its own).
        if (item == null || s.phase == Phase.DONE || item.stepKind?.isWork == false) return RestAdjustment(null, drain())
        // In WORK this is the rest after the set, as it will run.
        val kind = restKind(s)
        // Long arithmetic, so Int.MAX_VALUE clamps to the maximum instead of overflowing.
        val v = (item.restSeconds.toLong() + deltaSeconds.toLong()).coerceIn(0L, StepCompiler.MAX_REST_SECONDS.toLong()).toInt()
        engine.setRestSeconds(v)
        pump(nowMs)
        // Only a real Rest between rep sets is the user's rest choice; compiled steps keep the page's timings.
        return RestAdjustment(RestEdit(item.exercise.id, v, persist = item.stepKind == null && kind == StepKind.REST), drain())
    }

    /** Changes the pace of the rep item counting now, or of the next one during the rest before it. */
    override fun adjustPace(steps: Int, nowMs: Long): PaceAdjustment {
        pump(nowMs)
        val target = paceTarget(engine.state) ?: return PaceAdjustment(null, drain())
        val v = TimerCore.stepPace(target.repSeconds, steps)
        engine.setRepSeconds(v)
        pump(nowMs)
        return PaceAdjustment(PaceEdit(target.exercise.id, v), drain())
    }

    override fun takeResult(): RunResult? {
        if (!isFinished || reported) return null
        reported = true
        val logs = ExerciseLogs.foldSteps(plan, engine.logs())
        return RunResult(
            groupId = plan.firstOrNull()?.groupId,
            exerciseId = plan.firstOrNull()?.exercise?.id,
            activeSeconds = (engine.state.sessionElapsedMs / 1000).toInt(),
            completed = logs.isNotEmpty() && logs.none { it.skipped },
            exercises = logs,
        )
    }

    /** The state as of the last start/stop/tick/command: it never advances the run, so no cue is held back. */
    override fun snapshot(nowMs: Long): TimerSnapshot {
        val s = engine.state
        val done = s.phase == Phase.DONE
        // Before start, show the first step as it will run (with readyMs = 0 the engine still says READY).
        val seg = when {
            done -> segs.lastOrNull()
            !started -> segs.firstOrNull()
            else -> segs.firstOrNull { it.item == s.itemIndex && it.set == s.setNumber && it.phase == s.phase }
                ?: segs.firstOrNull { it.item == s.itemIndex && it.set == s.setNumber && it.phase == Phase.WORK }
        }
        val index = seg?.let(segs::indexOf)?.coerceAtLeast(0) ?: 0
        val item = seg?.let { plan[it.item] }
        val phase = seg?.phase ?: Phase.WORK
        val kind = when (phase) {
            Phase.READY -> StepKind.GET_READY
            Phase.REST -> if (started && !done) restKind(s) else item?.restKind ?: StepKind.REST
            else -> item?.stepKind ?: StepKind.WORK
        }
        val label = when (phase) {
            Phase.READY -> "Get ready"
            Phase.REST -> item?.restLabel ?: if (kind == StepKind.SWITCH) "Switch sides" else "Rest"
            else -> item?.label ?: item?.let { repLabel(it, seg.set) }
        }
        val stepLeftMs = when {
            done -> 0L
            !started -> if (phase == Phase.READY) readyMs else item?.let(::workMs) ?: 0L
            else -> s.phaseRemainingMs
        }
        val elapsed = elapsedMs(s)
        val remaining = if (done) 0L else s.estimatedRemainingMs
        val reps = item?.exercise?.kind == ExerciseKind.REPS && phase == Phase.WORK
        val pace = if (done) null else if (started) paceTarget(s) else plan.firstOrNull()?.takeIf(::countsReps)
        return TimerSnapshot(
            stepIndex = index,
            stepLabel = label,
            isWork = kind.isWork,
            stepSecondsLeft = ceilSeconds(stepLeftMs),
            totalSecondsLeft = ceilSeconds(remaining),
            countedSeconds = (elapsed / 1000).toInt(),
            running = isRunning && !done,
            finished = done,
            elapsedMs = elapsed,
            totalMs = elapsed + remaining,
            stepKind = kind,
            setNumber = workSegs.indexOf(index).let { if (it >= 0) it + 1 else 0 },
            totalSets = workSegs.size,
            rep = if (reps && started && !done) s.currentRep else 0,
            targetReps = if (reps) item?.reps ?: 0 else 0,
            itemIndex = seg?.item ?: 0,
            itemCount = plan.size,
            exerciseId = item?.exercise?.id,
            restSeconds = if (started && !done) s.item?.restSeconds ?: 0 else item?.restSeconds ?: 0,
            restAdjustable = !done && item != null && item.stepKind?.isWork != false,
            repSeconds = pace?.repSeconds ?: 0.0,
            paceAdjustable = pace != null,
            stepMs = if (!done && !reps && kind.isWork && item != null) workMs(item) else 0L,
        )
    }

    override fun saveValue(nowMs: Long): Int? = null

    /** The next rep boundary, or the next whole second of the step's time left; projected, never advances the run. */
    override fun msUntilNextCue(nowMs: Long): Long? {
        if (!isRunning) return null
        val s = engine.state
        val since = (nowMs - lastCallMs).coerceAtLeast(0)
        val left = s.phaseRemainingMs - since
        if (left <= 0) return 0
        val second = left % 1000L
        var next = if (second == 0L) minOf(1000L, left) else second
        val item = s.item
        if (s.phase == Phase.WORK && item != null && item.exercise.kind == ExerciseKind.REPS) {
            val repMs = (item.repSeconds * 1000).roundToLong()
            val toRep = left - (s.targetReps - s.currentRep - 1).coerceAtLeast(0) * repMs
            if (toRep > 0) next = minOf(next, toRep)
        }
        return next
    }

    // --- internals ---

    private inline fun act(nowMs: Long, block: (Long) -> List<EngineEvent>): List<TimerCue> {
        if (!started) return emptyList()
        pump(nowMs)
        if (!isFinished) emit(block(nowMs))
        settle()
        return drain()
    }

    private fun pump(nowMs: Long) {
        if (!isRunning) return
        lastCallMs = maxOf(lastCallMs, nowMs)
        emit(engine.tick(nowMs))
        settle()
    }

    private fun settle() {
        if (isFinished) isRunning = false
    }

    private fun drain(): List<TimerCue> = buffer.toList().also { buffer.clear() }

    /**
     * Like StepClock, one batch gives at most the latest step change and beep. The first step of a run
     * is not a change, and a countdown at a step's very start is not beeped.
     */
    private fun emit(events: List<EngineEvent>, first: Boolean = false) {
        if (events.isEmpty()) return
        val s = engine.state
        val lastPhase = events.indexOfLast { it is EngineEvent.PhaseStarted }
        val finished = EngineEvent.Finished in events
        val index = snapshotIndex(s)
        if (lastPhase >= 0 && !finished && !first) buffer += TimerCue.StepChange(index, isWorkNow(s))
        val beep = events.withIndex().lastOrNull { it.index > lastPhase && it.value is EngineEvent.Countdown }
            ?.value as EngineEvent.Countdown?
        if (beep != null && !finished && beep.secondsLeft * 1000L < s.phaseDurationMs) buffer += TimerCue.Beep(index, beep.secondsLeft)
        (events.lastOrNull { it is EngineEvent.Rep } as EngineEvent.Rep?)?.let { buffer += TimerCue.Rep(it.rep, it.of) }
        cues.utterances(events, s).forEach { buffer += TimerCue.Speak(it.text, it.flush) }
        if (finished) {
            buffer += TimerCue.Speak(SpeechScript.DONE_LINE, flush = false)
            buffer += TimerCue.Finished
        }
    }

    private fun snapshotIndex(s: EngineState): Int {
        val i = segs.indexOfFirst { it.item == s.itemIndex && it.set == s.setNumber && it.phase == s.phase }
        return if (i >= 0) i else segs.indexOfFirst { it.item == s.itemIndex && it.set == s.setNumber && it.phase == Phase.WORK }
            .coerceAtLeast(0)
    }

    private fun isWorkNow(s: EngineState): Boolean =
        s.phase == Phase.WORK && (s.item?.stepKind?.isWork ?: true)

    /** The kind of the running rest: its compiled kind, or Switch sides between the halves of a rep pair. */
    private fun restKind(s: EngineState): StepKind {
        val item = s.item ?: return StepKind.REST
        item.restKind?.let { return it }
        val next = s.nextItem
        val switching = s.setNumber >= s.totalSets && next != null && item.side != null && next.side != null &&
            next.side != item.side && next.exercise.id == item.exercise.id
        return if (switching) StepKind.SWITCH else StepKind.REST
    }

    /** The item SessionEngine.setRepSeconds changes, when it counts reps; null when done or for compiled steps. */
    private fun paceTarget(s: EngineState): PlanItem? {
        if (s.phase == Phase.DONE) return null
        val item = if (s.phase == Phase.REST && s.setNumber >= s.totalSets) s.nextItem ?: s.item else s.item
        return item?.takeIf(::countsReps)
    }

    private fun countsReps(item: PlanItem) = item.exercise.kind == ExerciseKind.REPS && item.stepKind == null

    private fun elapsedMs(s: EngineState): Long = when {
        !started -> 0L
        s.phase == Phase.READY -> s.phaseElapsedMs
        else -> readyMs.coerceAtLeast(0) + s.sessionElapsedMs
    }

    private fun workMs(item: PlanItem): Long = when (item.exercise.kind) {
        ExerciseKind.REPS -> item.reps * (item.repSeconds * 1000).roundToLong()
        ExerciseKind.HOLD -> item.holdSeconds * 1000L
    }

    private fun repLabel(item: PlanItem, set: Int): String {
        val base = if (item.sets > 1) "Set $set of ${item.sets}" else "Go"
        return item.side?.let { "$base, $it side" } ?: base
    }

    private fun ceilSeconds(ms: Long): Int = ((ms.coerceAtLeast(0) + 999) / 1000).toInt()

    companion object {
        /** A rep run starts with the v1 runner's 5 s "Get ready", which also announces the first set. */
        const val REP_READY_MS = 5_000L
        /** The pace a stepper starts from when the item's pace is not a number. */
        const val DEFAULT_PACE_SECONDS = 3.0
    }
}
