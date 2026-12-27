package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.ExerciseLogs
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.ExerciseLog

/** Sound/vibration cues. Each fires at most once per run, however late or sparse the ticks are. */
sealed interface TimerCue {
    /** One of the last three seconds of a step ([secondsLeft] is 3, 2 or 1). */
    data class Beep(val stepIndex: Int, val secondsLeft: Int) : TimerCue
    /** A new step began; only the step actually reached is announced, never skipped ones. */
    data class StepChange(val stepIndex: Int, val isWork: Boolean) : TimerCue
    data object Finished : TimerCue
    /** A rep was just completed (engine core only); the voice says it via [Speak]. */
    data class Rep(val rep: Int, val of: Int) : TimerCue
    /** A line for the voice, from audio/SpeechScript; [flush] drops anything still queued. */
    data class Speak(val text: String, val flush: Boolean) : TimerCue
}

/** What the timer shows at one instant. [stepLabel] is null and [countUp] true for a count-up plan. */
data class TimerSnapshot(
    val stepIndex: Int,
    val stepLabel: String?,
    val isWork: Boolean,
    val stepSecondsLeft: Int,
    val totalSecondsLeft: Int,
    val countedSeconds: Int,
    val running: Boolean,
    val finished: Boolean,
    val elapsedMs: Long,
    val totalMs: Long,
    val countUp: Boolean = false,
    /** The page's TEST key a count-up result is saved under; null for steps. */
    val testKey: String? = null,
    /** Count-up only: stopped or finished with at least one whole second counted. */
    val canSave: Boolean = false,
    /** What the step is for; the lock-screen text is built from this, never from [stepLabel]. */
    val stepKind: StepKind? = null,
    /** Work step (or rep set) n of m, for "n of m" text; 0 when not counted. */
    val setNumber: Int = 0,
    val totalSets: Int = 0,
    /** Reps done in this set and the target; 0 for timed steps. */
    val rep: Int = 0,
    val targetReps: Int = 0,
    /** Engine core only: the current plan item, its exercise and its rest (adjustable live). */
    val itemIndex: Int = 0,
    val itemCount: Int = 0,
    val exerciseId: String? = null,
    val restSeconds: Int = 0,
    val restAdjustable: Boolean = false,
    /** Engine core only: the pace of the rep item that counts next, and whether the pace stepper applies. */
    val repSeconds: Double = 0.0,
    val paceAdjustable: Boolean = false,
    /** Whole-day runs only (DayChain): which exercise of the day, and the run's elapsed and estimated time left. */
    val chain: ChainInfo? = null,
    /** The current timed work step's full length (0 for rep sets, rests and count-ups); the figure loops slower in long ones (D26). */
    val stepMs: Long = 0,
)

/**
 * Pure timer over a [TimerPlan]. Time left is derived from injected clock readings
 * (accumulated run time + now - startedAt), never from counting ticks. A Steps plan with an [exerciseId]
 * gives one [RunResult] when it runs to its end (D43); without one (demo, post-run) it gives none.
 */
class StepClock(
    val plan: TimerPlan,
    private val groupId: String? = null,
    private val exerciseId: String? = null,
) : TimerCore {
    private val steps: List<Step> = (plan as? TimerPlan.Steps)?.steps ?: emptyList()
    private val workOrdinals: IntArray = run {
        var n = 0
        IntArray(steps.size) { i -> if (steps[i].isWork) ++n else n }
    }
    private val stepEndsMs: LongArray = run {
        var acc = 0L
        LongArray(steps.size) { i -> acc += steps[i].seconds.coerceAtLeast(0) * 1000L; acc }
    }
    val totalMs: Long = when (plan) {
        is TimerPlan.Steps -> stepEndsMs.lastOrNull() ?: 0L
        is TimerPlan.CountUp -> plan.maxSeconds * 1000L
        is TimerPlan.Reps -> throw IllegalArgumentException("rep plans run on SessionEngine")
    }

    // Highest clock reading seen by any call; a clock that steps back is clamped to it.
    private var seenMs = Long.MIN_VALUE
    private var accMs = 0L
    private var startedAtMs = 0L
    override var isRunning = false
        private set
    override var isFinished = false
        private set
    private var reported = false

    // Cue cursor: the last step and whole second already announced; -1 = not yet primed.
    private var cueStep = 0
    private var cueSec = -1

    private fun seen(nowMs: Long): Long {
        if (nowMs > seenMs) seenMs = nowMs
        return seenMs
    }

    fun elapsedMs(rawNowMs: Long): Long {
        val nowMs = seen(rawNowMs)
        val live = if (isRunning) (nowMs - startedAtMs).coerceAtLeast(0) else 0
        return (accMs + live).coerceAtMost(totalMs)
    }

    /** Starts or resumes. Starting after the end begins again from zero. */
    override fun start(rawNowMs: Long): List<TimerCue> {
        if (isRunning) {
            // A no-op, except it settles a run already past its limit.
            return if (elapsedMs(rawNowMs) >= totalMs) tick(rawNowMs) else emptyList()
        }
        if (isFinished) reset()
        val nowMs = rawNowMs
        seenMs = nowMs // each run segment gets a fresh high-water mark
        isRunning = true
        startedAtMs = nowMs
        if (cueSec < 0 && steps.isNotEmpty()) {
            val t = elapsedMs(nowMs)
            if (t < totalMs) {
                cueStep = stepIndexAt(t)
                cueSec = secondsLeftIn(cueStep, t)
            }
        }
        return tick(nowMs)
    }

    /** Pauses, keeping the elapsed time. Returns any cue due at [nowMs] first. */
    override fun stop(nowMs: Long): List<TimerCue> {
        val cues = tick(nowMs)
        if (isRunning) {
            accMs = elapsedMs(nowMs)
            isRunning = false
        }
        return cues
    }

    override fun reset() {
        accMs = 0
        startedAtMs = 0
        isRunning = false
        isFinished = false
        reported = false
        cueStep = 0
        cueSec = -1
        seenMs = Long.MIN_VALUE
    }

    /** Advances cue state to [nowMs] and returns the cues that became due (usually none). */
    override fun tick(rawNowMs: Long): List<TimerCue> {
        seen(rawNowMs)
        if (!isRunning) return emptyList()
        val t = elapsedMs(seenMs)
        if (t >= totalMs) {
            accMs = totalMs
            isRunning = false
            isFinished = true
            return listOf(TimerCue.Finished)
        }
        if (steps.isEmpty()) return emptyList()
        val k = stepIndexAt(t)
        val left = secondsLeftIn(k, t)
        // The cursor only moves forward, so a clock that steps back can never re-fire a cue.
        return when {
            k > cueStep -> {
                cueStep = k
                cueSec = left
                listOf(TimerCue.StepChange(k, steps[k].isWork))
            }
            k == cueStep && left < cueSec -> {
                cueSec = left
                if (left <= 3) listOf(TimerCue.Beep(k, left)) else emptyList()
            }
            else -> emptyList()
        }
    }

    override fun snapshot(nowMs: Long): TimerSnapshot {
        val t = elapsedMs(nowMs)
        val done = isFinished || t >= totalMs
        val k = when {
            steps.isEmpty() -> 0
            done -> steps.lastIndex
            else -> stepIndexAt(t)
        }
        val step = steps.getOrNull(k)
        return TimerSnapshot(
            stepIndex = k,
            stepLabel = step?.label,
            isWork = step?.isWork ?: true,
            stepSecondsLeft = if (done || step == null) 0 else secondsLeftIn(k, t),
            totalSecondsLeft = ceilSeconds(totalMs - t),
            countedSeconds = (t / 1000).toInt(),
            running = isRunning && !done,
            finished = done,
            elapsedMs = t,
            totalMs = totalMs,
            countUp = plan is TimerPlan.CountUp,
            testKey = (plan as? TimerPlan.CountUp)?.testKey,
            canSave = plan is TimerPlan.CountUp && !(isRunning && !done) && t >= 1000,
            stepKind = step?.kind,
            setNumber = if (step?.isWork == true) workOrdinals[k] else 0,
            totalSets = workOrdinals.lastOrNull() ?: 0,
            stepMs = if (step?.isWork == true && !done) step.seconds.coerceAtLeast(0) * 1000L else 0L,
        )
    }

    /** Once per run that reached its end; Close before the end gives nothing, as EngineCore (StepClock has no skip). */
    override fun takeResult(): RunResult? {
        val id = exerciseId
        if (!isFinished || reported || plan !is TimerPlan.Steps || id == null) return null
        reported = true
        val items = sidedItems(plan, id)
        val logs = ExerciseLogs.foldSteps(items, items.map { ExerciseLog(id, 1, 0, it.holdSeconds, skipped = false) })
        if (logs.isEmpty()) return null // a plan with no work step has nothing to save
        return RunResult(
            groupId = groupId,
            exerciseId = id,
            activeSeconds = (totalMs / 1000).toInt(),
            completed = logs.isNotEmpty() && logs.none { it.skipped },
            exercises = logs,
        )
    }

    /** The plan as EngineCore would compile it, with the two sides of a set (work, Switch sides, work) marked as a pair. */
    private fun sidedItems(plan: TimerPlan.Steps, id: String): List<PlanItem> {
        val items = StepCompiler.compile(Exercise(id = id, name = "", howTo = "", kind = ExerciseKind.HOLD), plan, groupId).toMutableList()
        for (i in 0 until items.lastIndex) {
            if (items[i].restKind == StepKind.SWITCH && items[i].side == null && items[i + 1].stepKind?.isWork == true) {
                items[i] = items[i].copy(side = "left")
                items[i + 1] = items[i + 1].copy(side = "right")
            }
        }
        return items
    }

    override fun saveValue(nowMs: Long): Int? =
        snapshot(nowMs).takeIf { it.canSave }?.countedSeconds

    /** Steps and the cap are whole seconds, so every change lands on a whole second of run time. */
    override fun msUntilNextCue(nowMs: Long): Long? {
        if (!isRunning) return null
        val t = elapsedMs(nowMs)
        if (t >= totalMs) return 0
        return minOf(1000 - t % 1000, totalMs - t)
    }

    private fun stepIndexAt(t: Long): Int {
        var k = 0
        while (k < stepEndsMs.lastIndex && t >= stepEndsMs[k]) k++
        return k
    }

    private fun secondsLeftIn(k: Int, t: Long): Int = ceilSeconds(stepEndsMs[k] - t)

    private fun ceilSeconds(ms: Long): Int = ((ms.coerceAtLeast(0) + 999) / 1000).toInt()
}
