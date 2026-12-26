package com.elasticninja.trainer.timer

import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.TimerPlan
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerHubTest {

    private val core = StepClock(TimerPlan.Steps(listOf(Step("Go", 10, true))))

    @After fun clear() {
        TimerHub.pending = null
        TimerHub.publish(null)
    }

    @Test fun dropsCommandsWhenNoTimerIsOpenOrPending() {
        assertFalse(TimerHub.acceptsCommands())
    }

    @Test fun keepsAToggleSentBetweenStartAndTheFirstStartCommand() {
        TimerHub.pending = "Demo" to core // what TimerService.start() sets before the service runs
        assertTrue(TimerHub.acceptsCommands())
    }

    @Test fun acceptsCommandsWhileATimerIsOpen() {
        TimerHub.publish(TimerState("Demo", core.snapshot(0)))
        assertTrue(TimerHub.acceptsCommands())
    }
}
