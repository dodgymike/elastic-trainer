package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechScriptTest {

    private fun item(
        name: String = "Squats",
        kind: ExerciseKind = ExerciseKind.REPS,
        sets: Int = 3,
        reps: Int = 10,
        hold: Int = 30,
        perSide: Boolean = false,
        side: String? = null,
    ) = PlanItem(
        exercise = Exercise(id = name.lowercase(), name = name, howTo = "", kind = kind, perSide = perSide),
        sets = sets, reps = reps, holdSeconds = hold, repSeconds = 3.0, restSeconds = 45, side = side,
    )

    private fun started(phase: Phase, item: PlanItem?, set: Int) =
        SpeechScript.forEvent(EngineEvent.PhaseStarted(phase, item, set))

    @Test fun repNumberIsSpokenAndFlushes() {
        val u = SpeechScript.forEvent(EngineEvent.Rep(7, 10))!!
        assertEquals("7", u.text)
        assertTrue(u.flush)
    }

    @Test fun firstRepQueuesBehindGo() {
        val u = SpeechScript.forEvent(EngineEvent.Rep(1, 10))!!
        assertEquals("1", u.text)
        assertFalse(u.flush)
    }

    @Test fun countdownSpeaksThreeTwoOne() {
        assertEquals(listOf("3", "2", "1"), (3 downTo 1).map { SpeechScript.forEvent(EngineEvent.Countdown(it))!!.text })
        assertTrue(SpeechScript.forEvent(EngineEvent.Countdown(1))!!.flush)
    }

    @Test fun readyAndRestCountdownsQueue() {
        assertFalse(SpeechScript.forEvent(EngineEvent.Countdown(3), Phase.READY)!!.flush)
        assertFalse(SpeechScript.forEvent(EngineEvent.Countdown(3), Phase.REST)!!.flush)
        assertTrue(SpeechScript.forEvent(EngineEvent.Countdown(3), Phase.WORK)!!.flush)
    }

    @Test fun countdownOutsideRangeIsSilent() {
        assertNull(SpeechScript.forEvent(EngineEvent.Countdown(0)))
        assertNull(SpeechScript.forEvent(EngineEvent.Countdown(4)))
    }

    @Test fun firstSetAnnouncesNameSetAndReps() {
        assertEquals("Squats. Set 1 of 3. 10 reps.", started(Phase.WORK, item(), 1)!!.text)
    }

    @Test fun middleSetAnnouncesSetNumber() {
        assertEquals("Set 2 of 3. 10 reps.", started(Phase.WORK, item(), 2)!!.text)
    }

    @Test fun lastSetIsCalledOut() {
        assertEquals("Last set. 10 reps.", started(Phase.WORK, item(), 3)!!.text)
    }

    @Test fun singleSetHasNoSetCount() {
        assertEquals("Squats. 10 reps.", started(Phase.WORK, item(sets = 1), 1)!!.text)
    }

    @Test fun holdAnnouncesDuration() {
        val plank = item(name = "Plank", kind = ExerciseKind.HOLD, hold = 30)
        assertEquals("Plank. Set 1 of 3. Hold for 30 seconds.", started(Phase.WORK, plank, 1)!!.text)
        val long = item(name = "Wall sit", kind = ExerciseKind.HOLD, hold = 60, sets = 1)
        assertEquals("Wall sit. Hold for 1 minute.", started(Phase.WORK, long, 1)!!.text)
    }

    @Test fun perSideAndSingularRep() {
        assertEquals("Lunges. Set 1 of 2. 8 reps each side.",
            started(Phase.WORK, item(name = "Lunges", sets = 2, reps = 8, perSide = true), 1)!!.text)
        assertEquals("Jump. 1 rep.", started(Phase.WORK, item(name = "Jump", sets = 1, reps = 1), 1)!!.text)
    }

    @Test fun restReadyAndFinished() {
        assertEquals("Rest.", started(Phase.REST, item(), 1)!!.text)
        assertEquals("Get ready. Squats. Set 1 of 3. 10 reps.", started(Phase.READY, item(), 1)!!.text)
        // The ViewModel speaks the summary's own line instead.
        assertNull(SpeechScript.forEvent(EngineEvent.Finished))
        assertNull(started(Phase.DONE, null, 0))
    }

    @Test fun restLineAnnouncesWhatIsNext() {
        val lunge = item(name = "Lunge", sets = 1, reps = 10, perSide = true, side = "left")
        assertEquals("Rest. Next: Lunge, left side, 10 reps.", SpeechScript.restLine(lunge, 1, switchSides = false))
        assertEquals("Rest. Switch sides.", SpeechScript.restLine(lunge.copy(side = "right"), 1, switchSides = true))
        assertEquals("Rest. Next: set 2 of 3, 10 reps.", SpeechScript.restLine(item(), 2, switchSides = false))
        assertEquals("Rest. Next: last set, 10 reps.", SpeechScript.restLine(item(), 3, switchSides = false))
        val plank = item(name = "Plank", kind = ExerciseKind.HOLD, hold = 30)
        assertEquals("Rest. Next: Plank, hold for 30 seconds.", SpeechScript.restLine(plank, 1, switchSides = false))
    }

    @Test fun goLineIsShort() {
        assertEquals("Go.", SpeechScript.goLine(item()))
        assertEquals("Hold.", SpeechScript.goLine(item(kind = ExerciseKind.HOLD)))
    }

    @Test fun splitSideIsAnnouncedOnFirstSetOnly() {
        val left = item(name = "Side plank", kind = ExerciseKind.HOLD, sets = 2, hold = 30, perSide = true, side = "left")
        assertEquals("Side plank. Left side. Set 1 of 2. Hold for 30 seconds.", started(Phase.WORK, left, 1)!!.text)
        assertEquals("Last set. Hold for 30 seconds.", started(Phase.WORK, left, 2)!!.text)
        val right = left.copy(side = "right", sets = 1)
        assertEquals("Side plank. Right side. Hold for 30 seconds.", started(Phase.WORK, right, 1)!!.text)
    }

    @Test fun sideLabels() {
        assertEquals("Left side", SpeechScript.sideLabel("left"))
        assertEquals("Right side", SpeechScript.sideLabel("RIGHT"))
        assertNull(SpeechScript.sideLabel(null))
        assertNull(SpeechScript.sideLabel(" "))
    }
}
