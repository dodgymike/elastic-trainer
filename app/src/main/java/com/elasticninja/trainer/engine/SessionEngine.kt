package com.elasticninja.trainer.engine

import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseLog

/** One resolved exercise in the session, with sets/reps/timing already decided. */
data class PlanItem(
    val exercise: Exercise,
    val sets: Int,
    val reps: Int,
    val holdSeconds: Int,
    val repSeconds: Double,
    val restSeconds: Int,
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
 */
class SessionEngine(
    private val plan: List<PlanItem>,
    private val readyMs: Long = 5_000,
) {
    val state: EngineState get() = TODO("ET-6")

    fun start(nowMs: Long): List<EngineEvent> = TODO("ET-6")
    fun tick(nowMs: Long): List<EngineEvent> = TODO("ET-6")
    fun pause(nowMs: Long): Unit = TODO("ET-6")
    fun resume(nowMs: Long): Unit = TODO("ET-6")
    /** Skip the rest of the current phase (WORK -> REST, REST -> next WORK). */
    fun skip(nowMs: Long): List<EngineEvent> = TODO("ET-6")
    /** Jump back to the start of the previous exercise (or restart the current one). */
    fun previous(nowMs: Long): List<EngineEvent> = TODO("ET-6")
    /** Change rep timing for the current exercise; applies from the next rep. */
    fun setRepSeconds(seconds: Double): Unit = TODO("ET-6")
    /** Change rest for the current exercise; applies to a running rest immediately. */
    fun setRestSeconds(seconds: Int): Unit = TODO("ET-6")
    fun logs(): List<ExerciseLog> = TODO("ET-6")
}
