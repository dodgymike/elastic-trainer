package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride

/** A live rest change. Only a real Rest between rep sets has [persist] true (saved as the exercise's rest). */
data class RestEdit(val exerciseId: String, val restSeconds: Int, val persist: Boolean, val programmeId: String = "")

/** The result of a rest change: the edit (null when there is no rest to change) and any cues it caused. */
data class RestAdjustment(val edit: RestEdit?, val cues: List<TimerCue>)

/** A live rep-pace change, saved as the exercise's pace override. */
data class PaceEdit(val exerciseId: String, val repSeconds: Double, val programmeId: String = "")

/** Where a saved pace or rest choice goes: the run's programme (empty = the selection) and the exercise. */
data class OverrideTarget(val programmeId: String, val exerciseId: String)

/** The result of a pace change: the edit (null when no rep item takes a pace) and any cues it caused. */
data class PaceAdjustment(val edit: PaceEdit?, val cues: List<TimerCue>)

/** What a finished run did, ready to be stored as a SessionResult (ET-31/ET-34). Wall-clock times come from the service. */
data class RunResult(
    val groupId: String?,
    val exerciseId: String?,
    val activeSeconds: Int,
    /** True when no work step or set was skipped. */
    val completed: Boolean,
    val exercises: List<ExerciseLog>,
    /** Whole-day runs: the injected clock reading when this exercise began (its own start time); null otherwise. */
    val startedAtClockMs: Long? = null,
)

/**
 * The timing core [TimerService] drives (D12). All times are injected milliseconds from one
 * monotonic clock. StepClock runs designer and count-up plans; EngineCore runs plans on SessionEngine.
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
    // snapshot and msUntilNextCue never advance the run; only the calls above that return cues do.

    /** Ends the current step now. Not supported by StepClock. */
    fun skip(nowMs: Long): List<TimerCue> = emptyList()
    /** Back to the start of this exercise item, or the previous one right after it began. */
    fun previous(nowMs: Long): List<TimerCue> = emptyList()
    /** Changes the current item's rest by [deltaSeconds]; the edit is null when there is no rest to change. */
    fun adjustRest(deltaSeconds: Int, nowMs: Long): RestAdjustment = RestAdjustment(null, tick(nowMs))
    /** Steps the rep pace of the item that counts reps next by [steps] x 0.5 s; the edit is null when none does. */
    fun adjustPace(steps: Int, nowMs: Long): PaceAdjustment = PaceAdjustment(null, tick(nowMs))
    /** The run's result, returned once per run after it finishes; null otherwise. */
    fun takeResult(): RunResult? = null

    companion object {
        /** Margin over the run's time left for the wake lock's safety timeout. */
        const val WAKE_LOCK_MARGIN_MS = 60_000L

        /** Wake-lock timeout for a running timer: time left (the whole day's for a day run) plus [WAKE_LOCK_MARGIN_MS]; null when it is not running. */
        fun wakeLockMsFor(s: TimerSnapshot): Long? =
            if (!s.running || s.finished) null
            else ((s.chain?.leftMs ?: (s.totalMs - s.elapsedMs)).coerceAtLeast(0) + WAKE_LOCK_MARGIN_MS).coerceAtMost(MAX_WAKE_LOCK_MS)

        /** No wake lock is held longer than this; a day run re-takes it at each exercise boundary (D22). */
        const val MAX_WAKE_LOCK_MS = 3 * 60 * 60_000L

        /** A rest-change request from an intent: null for a missing or zero delta, else clamped to ±600 s. */
        fun restDelta(raw: Int?): Int? = raw?.takeIf { it != 0 }?.coerceIn(-StepCompiler.MAX_REST_SECONDS, StepCompiler.MAX_REST_SECONDS)

        /** A pace-change request from an intent: null for a missing or zero step count, else clamped to ±18 steps. */
        fun paceSteps(raw: Int?): Int? = raw?.takeIf { it != 0 }?.coerceIn(-MAX_PACE_STEPS, MAX_PACE_STEPS)

        /** Pace stepper limits, as in the v1 runner: 0.5 s steps between 1 and 10 s per rep. */
        const val PACE_STEP_SECONDS = 0.5
        const val PACE_MIN_SECONDS = 1.0
        const val PACE_MAX_SECONDS = 10.0
        private const val MAX_PACE_STEPS = 18

        /** [current] snapped to the 0.5 s grid, moved by [steps] and kept within 1..10 s. */
        fun stepPace(current: Double, steps: Int): Double {
            val base = if (current.isFinite()) current else EngineCore.DEFAULT_PACE_SECONDS
            val snapped = Math.round(base / PACE_STEP_SECONDS) * PACE_STEP_SECONDS
            return (snapped + steps * PACE_STEP_SECONDS).coerceIn(PACE_MIN_SECONDS, PACE_MAX_SECONDS)
        }

        /**
         * Count-up plans, and Steps without an [exercise], run on StepClock ([exerciseId] lets a timed card's
         * run report its result). Steps with an exercise and Reps run on [EngineCore]; Reps needs the [exercise]
         * (IllegalArgumentException otherwise) and uses the saved pace and rest from [overrides] (SessionPlanner.override lookup).
         */
        fun of(
            plan: TimerPlan,
            exercise: Exercise? = null,
            overrides: Map<String, TimingOverride> = emptyMap(),
            programmeId: String? = null,
            groupId: String? = null,
            exerciseId: String? = null,
        ): TimerCore = when {
            exercise == null || plan is TimerPlan.CountUp -> StepClock(plan, groupId, exerciseId ?: exercise?.id)
            plan is TimerPlan.Steps -> EngineCore(StepCompiler.compile(exercise, plan, groupId), readyMs = 0)
            plan is TimerPlan.Reps -> EngineCore(
                StepCompiler.compile(exercise, plan, SessionPlanner.override(overrides, programmeId, exercise.id), groupId),
                readyMs = EngineCore.REP_READY_MS,
            )
            else -> StepClock(plan, groupId, exerciseId ?: exercise.id)
        }
    }
}
