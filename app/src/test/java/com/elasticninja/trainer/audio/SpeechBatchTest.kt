package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.Phase
import org.junit.Assert.assertEquals
import org.junit.Test

class SpeechBatchTest {

    private fun started(p: Phase, set: Int = 1) = EngineEvent.PhaseStarted(p, null, set)

    @Test fun normalTickIsUnchanged() {
        val batch = listOf(EngineEvent.Rep(10, 10), started(Phase.REST))
        assertEquals(batch, SpeechBatch.latestOnly(batch))
    }

    @Test fun burstKeepsOnlyLatestRepCountdownAndPhase() {
        val batch = listOf(
            EngineEvent.Rep(1, 3), EngineEvent.Rep(2, 3), EngineEvent.Rep(3, 3),
            started(Phase.REST, 1), EngineEvent.Countdown(3), EngineEvent.Countdown(2), EngineEvent.Countdown(1),
            started(Phase.WORK, 2), EngineEvent.Rep(1, 3), EngineEvent.Rep(2, 3),
        )
        assertEquals(
            listOf(EngineEvent.Countdown(1), started(Phase.WORK, 2), EngineEvent.Rep(2, 3)),
            SpeechBatch.latestOnly(batch),
        )
    }

    @Test fun finishedIsAlwaysKept() {
        val batch = listOf(EngineEvent.Rep(5, 5), started(Phase.DONE), EngineEvent.Finished)
        assertEquals(batch, SpeechBatch.latestOnly(batch))
    }

    @Test fun emptyBatch() {
        assertEquals(emptyList<EngineEvent>(), SpeechBatch.latestOnly(emptyList()))
    }
}
