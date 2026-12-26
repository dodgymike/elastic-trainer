package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent

/** Picks which events of one engine batch are worth speaking; pure, so it is unit-tested. */
object SpeechBatch {

    /**
     * After a long gap `tick` can return a burst. Keep only the last Rep, the last Countdown and
     * the last PhaseStarted (earlier ones are stale), plus Finished, in their original order.
     */
    fun latestOnly(events: List<EngineEvent>): List<EngineEvent> {
        val lastRep = events.indexOfLast { it is EngineEvent.Rep }
        val lastCountdown = events.indexOfLast { it is EngineEvent.Countdown }
        val lastPhase = events.indexOfLast { it is EngineEvent.PhaseStarted }
        return events.filterIndexed { i, e ->
            when (e) {
                is EngineEvent.Rep -> i == lastRep
                is EngineEvent.Countdown -> i == lastCountdown
                is EngineEvent.PhaseStarted -> i == lastPhase
                EngineEvent.Finished -> true
            }
        }
    }
}
