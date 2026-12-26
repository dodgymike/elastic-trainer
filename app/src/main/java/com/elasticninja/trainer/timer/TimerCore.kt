package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride

/** A live rest change. Only a real Rest between rep sets has [persist] true (saved as the exercise's rest). */
data class RestEdit(val exerciseId: String, val restSeconds: Int, val persist: Boolean)

/** What a finished run did, ready to be stored as a SessionResult (ET-31/ET-34). Wall-clock times come from the service. */
data class RunResult(
    val groupId: String?,
    val exerciseId: String?,
    val activeSeconds: Int,
    /** True when no work step or set was skipped. */
    val completed: Boolean,
    val exercises: List<ExerciseLog>,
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

    /** Ends the current step now. Not supported by StepClock. */
    fun skip(nowMs: Long): List<TimerCue> = emptyList()
    /** Back to the start of this exercise item, or the previous one right after it began. */
    fun previous(nowMs: Long): List<TimerCue> = emptyList()
    /** Changes the current item's rest by [deltaSeconds]; null when there is no rest to change. */
    fun adjustRest(deltaSeconds: Int, nowMs: Long): RestEdit? = null
    /** The run's result, returned once per run after it finishes; null otherwise. */
    fun takeResult(): RunResult? = null

    companion object {
        /**
         * Count-up plans, and Steps without an [exercise], run on StepClock. Steps with an exercise and
         * Reps run on [EngineCore]; Reps needs the [exercise] (IllegalArgumentException otherwise) and
         * uses the saved pace and rest from [overrides] (SessionPlanner.override lookup).
         */
        fun of(
            plan: TimerPlan,
            exercise: Exercise? = null,
            overrides: Map<String, TimingOverride> = emptyMap(),
            programmeId: String? = null,
            groupId: String? = null,
        ): TimerCore = when {
            exercise == null || plan is TimerPlan.CountUp -> StepClock(plan)
            plan is TimerPlan.Steps -> EngineCore(StepCompiler.compile(exercise, plan, groupId), readyMs = 0)
            plan is TimerPlan.Reps -> EngineCore(
                StepCompiler.compile(exercise, plan, SessionPlanner.override(overrides, programmeId, exercise.id), groupId),
                readyMs = EngineCore.REP_READY_MS,
            )
            else -> StepClock(plan)
        }
    }
}
