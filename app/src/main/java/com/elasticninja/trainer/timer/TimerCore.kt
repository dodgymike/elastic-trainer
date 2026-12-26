package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.TimerPlan

/**
 * The timing core [TimerService] drives (D12). All times are injected milliseconds from one
 * monotonic clock. StepClock is one implementation; ET-35 adds a SessionEngine-backed one.
 */
interface TimerCore {
    val isRunning: Boolean
    val isFinished: Boolean

    /** Starts or resumes; after the end it starts again from zero. No-op while running, except past the limit, where it settles Finished. */
    fun start(nowMs: Long): List<TimerCue>
    /** Pauses, returning any cue that was due at [nowMs]. */
    fun stop(nowMs: Long): List<TimerCue>
    fun reset()
    /** Returns the cues that became due since the last call; each cue fires at most once. */
    fun tick(nowMs: Long): List<TimerCue>
    fun snapshot(nowMs: Long): TimerSnapshot
    /** Whole seconds to save for a count-up test (floored) when the snapshot's canSave, else null. */
    fun saveValue(nowMs: Long): Int?
    /** Milliseconds until the display or a cue next changes; null when not running. */
    fun msUntilNextCue(nowMs: Long): Long?

    companion object {
        /** Timed and count-up plans; throws IllegalArgumentException for [TimerPlan.Reps] (SessionEngine's job). */
        fun of(plan: TimerPlan): TimerCore = StepClock(plan)
    }
}
