package com.elasticninja.trainer.ui

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.ui.session.SessionText
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTextTest {

    private fun log(sets: Int, reps: Int, skipped: Boolean = false) =
        ExerciseLog(exerciseId = "x", setsCompleted = sets, repsCompleted = reps, workSeconds = 0, skipped = skipped)

    @Test fun elapsedRoundsDownAndPads() {
        assertEquals("0:00", SessionText.elapsed(0))
        assertEquals("0:59", SessionText.elapsed(59_999))
        assertEquals("12:05", SessionText.elapsed(725_000))
        assertEquals("1:02:03", SessionText.elapsed(3_723_000))
        assertEquals("0:00", SessionText.elapsed(-5))
    }

    @Test fun countdownRoundsUp() {
        assertEquals("0:23", SessionText.countdown(22_001))
        assertEquals("0:01", SessionText.countdown(1))
        assertEquals("0:00", SessionText.countdown(0))
        assertEquals("1:05", SessionText.countdown(65_000))
        assertEquals(5L, SessionText.secondsLeft(4_200))
    }

    @Test fun paceAndRestLabels() {
        assertEquals("3.0 s", SessionText.repPace(3.0, Locale.US))
        assertEquals("2.5 s", SessionText.repPace(2.5, Locale.US))
        assertEquals("45 s", SessionText.rest(45))
    }

    @Test fun repStepsByHalfSecondWithinBounds() {
        assertEquals(3.5, SessionText.stepRep(3.0, +1), 1e-9)
        assertEquals(2.5, SessionText.stepRep(3.0, -1), 1e-9)
        assertEquals(1.0, SessionText.stepRep(1.0, -1), 1e-9)
        assertEquals(10.0, SessionText.stepRep(10.0, +1), 1e-9)
        assertEquals(3.5, SessionText.stepRep(3.2, +1), 1e-9) // snaps to the 0.5 grid first
    }

    @Test fun restStepsByFiveSecondsWithinBounds() {
        assertEquals(50, SessionText.stepRest(45, +1))
        assertEquals(40, SessionText.stepRest(45, -1))
        assertEquals(5, SessionText.stepRest(5, -1))
        assertEquals(300, SessionText.stepRest(300, +1))
        assertEquals(45, SessionText.stepRest(42, +1))
    }

    @Test fun completedOnlyWhenNothingSkipped() {
        assertTrue(SessionText.completed(listOf(log(3, 30), log(3, 30))))
        assertFalse(SessionText.completed(listOf(log(3, 30), log(0, 0, skipped = true))))
        assertFalse(SessionText.completed(emptyList()))
    }

    @Test fun earlyExitRecordedOnlyAfterASet() {
        assertFalse(SessionText.worthRecordingEarly(listOf(log(0, 4), log(0, 0))))
        assertTrue(SessionText.worthRecordingEarly(listOf(log(1, 10), log(0, 0))))
    }

    @Test fun summaryCountsExercisesAndReps() {
        val s = SessionText.summary(listOf(log(3, 30), log(2, 16), log(0, 0, skipped = true)), 754_000, 3)
        assertEquals(SessionText.Summary("12:34", 2, 3, 46, completed = false, anySets = true), s)
    }

    @Test fun summaryOnlyPraisesAFullSession() {
        val done = SessionText.summary(listOf(log(3, 30), log(2, 20)), 0, 2)
        assertEquals("Session complete", done.headline)
        assertEquals("Great work!", done.subline)
        assertEquals("Session complete. Great work.", done.spoken)

        val partial = SessionText.summary(listOf(log(3, 30), log(1, 10, skipped = true), log(0, 0, skipped = true)), 0, 3)
        assertEquals("Session ended", partial.headline)
        assertEquals("You finished 1 of 3 exercises.", partial.subline)
        assertEquals("Session ended. You finished 1 of 3 exercises.", partial.spoken)

        val none = SessionText.summary(listOf(log(0, 4, skipped = true), log(0, 0, skipped = true)), 0, 2)
        assertEquals("No sets logged", none.headline)
        assertEquals("Try again when you're ready.", none.subline)
        assertEquals("No sets logged. Try again when you're ready.", none.spoken)
    }
}
