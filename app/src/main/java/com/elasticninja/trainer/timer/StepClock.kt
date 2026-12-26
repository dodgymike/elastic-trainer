package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan

/** Sound/vibration cues. Each fires at most once per run, however late or sparse the ticks are. */
sealed interface TimerCue {
    /** One of the last three seconds of a step ([secondsLeft] is 3, 2 or 1). */
    data class Beep(val stepIndex: Int, val secondsLeft: Int) : TimerCue
    /** A new step began; only the step actually reached is announced, never skipped ones. */
    data class StepChange(val stepIndex: Int, val isWork: Boolean) : TimerCue
    data object Finished : TimerCue
}

/** What the timer shows at one instant. [stepLabel] is null for a count-up plan. */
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
)

/**
 * Pure timer over a [TimerPlan]. Time left is derived from injected clock readings
 * (accumulated run time + now - startedAt), never from counting ticks.
 */
class StepClock(val plan: TimerPlan) {
    private val steps: List<Step> = (plan as? TimerPlan.Steps)?.steps ?: emptyList()
    private val stepEndsMs: LongArray = run {
        var acc = 0L
        LongArray(steps.size) { i -> acc += steps[i].seconds.coerceAtLeast(0) * 1000L; acc }
    }
    val totalMs: Long = when (plan) {
        is TimerPlan.Steps -> stepEndsMs.lastOrNull() ?: 0L
        is TimerPlan.CountUp -> plan.maxSeconds.coerceAtLeast(0) * 1000L
    }

    private var accMs = 0L
    private var startedAtMs = 0L
    var isRunning = false
        private set
    var isFinished = false
        private set

    // Cue cursor: the last step and whole second already announced; -1 = not yet primed.
    private var cueStep = 0
    private var cueSec = -1

    fun elapsedMs(nowMs: Long): Long {
        val live = if (isRunning) (nowMs - startedAtMs).coerceAtLeast(0) else 0
        return (accMs + live).coerceAtMost(totalMs)
    }

    /** Starts or resumes. Starting after the end begins again from zero. */
    fun start(nowMs: Long): List<TimerCue> {
        if (isRunning) return emptyList()
        if (isFinished) reset()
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
    fun stop(nowMs: Long): List<TimerCue> {
        val cues = tick(nowMs)
        if (isRunning) {
            accMs = elapsedMs(nowMs)
            isRunning = false
        }
        return cues
    }

    fun reset() {
        accMs = 0
        startedAtMs = 0
        isRunning = false
        isFinished = false
        cueStep = 0
        cueSec = -1
    }

    /** Advances cue state to [nowMs] and returns the cues that became due (usually none). */
    fun tick(nowMs: Long): List<TimerCue> {
        if (!isRunning) return emptyList()
        val t = elapsedMs(nowMs)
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

    fun snapshot(nowMs: Long): TimerSnapshot {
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
        )
    }

    private fun stepIndexAt(t: Long): Int {
        var k = 0
        while (k < stepEndsMs.lastIndex && t >= stepEndsMs[k]) k++
        return k
    }

    private fun secondsLeftIn(k: Int, t: Long): Int = ceilSeconds(stepEndsMs[k] - t)

    private fun ceilSeconds(ms: Long): Int = ((ms.coerceAtLeast(0) + 999) / 1000).toInt()
}

/** The designer's "N × S sec" layout: 5 s get-ready (if N > 1), sets, 20 s rest between sets. */
fun setsPlan(sets: Int, workSeconds: Int, restSeconds: Int = 20, getReadySeconds: Int = 5): TimerPlan.Steps {
    val out = mutableListOf<Step>()
    if (sets > 1) out += Step("Get ready", getReadySeconds, isWork = false)
    for (i in 1..sets) {
        out += Step(if (sets > 1) "Set $i of $sets" else "Go", workSeconds, isWork = true)
        if (i < sets) out += Step("Rest", restSeconds, isWork = false)
    }
    return TimerPlan.Steps(out)
}
