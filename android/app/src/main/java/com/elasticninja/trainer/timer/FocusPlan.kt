package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.StepKind

/** When the service keeps duck focus for a whole rep-counted work step, so music does not dip on each rep. */
object FocusPlan {
    /** True while a running, unfinished timer is in a WORK step that counts reps; rests and timed holds use per-cue focus. */
    fun shouldHold(isRunning: Boolean, finished: Boolean, stepKind: StepKind?, targetReps: Int): Boolean =
        isRunning && !finished && stepKind == StepKind.WORK && targetReps > 0

    fun shouldHold(core: TimerCore, nowMs: Long): Boolean {
        val s = core.snapshot(nowMs)
        return shouldHold(core.isRunning, core.isFinished, s.stepKind, s.targetReps)
    }
}
