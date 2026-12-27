package com.elasticninja.trainer.audio

import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.DosePlanner
import com.elasticninja.trainer.engine.StepCompiler
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.Exercise
import com.elasticninja.trainer.model.ExerciseKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechCuesTest {

    private fun item(name: String, sets: Int = 1, rest: Int = 10, side: String? = null, kind: ExerciseKind = ExerciseKind.REPS) = PlanItem(
        exercise = Exercise(id = name.lowercase(), name = name, howTo = "", kind = kind, perSide = side != null),
        sets = sets, reps = 2, holdSeconds = 20, repSeconds = 1.0, restSeconds = rest, side = side,
    )

    private class Run(plan: List<PlanItem>) {
        val engine = SessionEngine(plan, readyMs = 5_000)
        val cues = SpeechCues()
        fun say(events: List<EngineEvent>): List<String> = cues.utterances(events, engine.state).map { it.text }
    }

    @Test fun setsAreAnnouncedAheadThenStartWithGo() {
        val r = Run(listOf(item("Lunge", side = "left"), item("Lunge", side = "right"), item("Squats", sets = 2)))
        assertEquals(listOf("Get ready. Lunge. Left side. 2 reps."), r.say(r.engine.start(0)))
        assertEquals(listOf("Go."), r.say(r.engine.skip(0)))
        assertEquals(listOf("Rest. Switch sides."), r.say(r.engine.skip(0)))
        assertEquals(listOf("Go."), r.say(r.engine.skip(0)))
        assertEquals(listOf("Rest. Next: Squats, 2 reps."), r.say(r.engine.skip(0)))
        assertEquals(listOf("Go."), r.say(r.engine.skip(0)))
        assertEquals(listOf("Rest. Next: last set, 2 reps."), r.say(r.engine.skip(0)))
    }

    @Test fun unannouncedSetGetsTheFullLine() {
        val r = Run(listOf(item("Lunge", side = "left"), item("Lunge", side = "right")))
        r.say(r.engine.start(0))
        r.say(r.engine.skip(0)) // left WORK
        r.say(r.engine.skip(0)) // REST
        r.say(r.engine.skip(0)) // right WORK
        // "Previous" at the very start of a set jumps back to the left side: not announced.
        assertEquals(listOf("Lunge. Left side. 2 reps."), r.say(r.engine.previous(0)))
    }

    @Test fun zeroRestBetweenSetsAnnouncesInFull() {
        val r = Run(listOf(item("Squats", sets = 2, rest = 0)))
        r.say(r.engine.start(0))
        r.say(r.engine.skip(0))
        assertEquals(listOf("Last set. 2 reps."), r.say(r.engine.skip(0)))
    }

    @Test fun holdStartsWithHoldAndFirstRepDoesNotCutGo() {
        val r = Run(listOf(item("Plank", kind = ExerciseKind.HOLD)))
        r.say(r.engine.start(0))
        assertEquals(listOf("Hold."), r.say(r.engine.skip(0)))

        val reps = Run(listOf(item("Squats")))
        reps.say(reps.engine.start(0))
        reps.cues.utterances(reps.engine.skip(0), reps.engine.state)
        val first = reps.cues.utterances(reps.engine.tick(1_000), reps.engine.state)
        assertEquals("1", first.single().text)
        assertFalse(first.single().flush)
    }

    @Test fun readyCountdownDoesNotCutOffTheAnnouncement() {
        val r = Run(listOf(item("Squats", sets = 4)))
        r.say(r.engine.start(0))
        val three = r.cues.utterances(r.engine.tick(2_000), r.engine.state).single()
        assertEquals("3", three.text)
        assertFalse(three.flush)
        // The set was heard in full, so WORK still only says "Go."
        r.cues.utterances(r.engine.tick(4_000), r.engine.state)
        assertEquals(listOf("Go."), r.say(r.engine.tick(5_000)))
    }

    @Test fun restCountdownDoesNotCutOffTheRestLine() {
        val r = Run(listOf(item("Squats", sets = 2, rest = 5)))
        r.say(r.engine.start(0))
        r.say(r.engine.skip(0)) // WORK
        r.say(r.engine.skip(0)) // REST, 5 s
        val three = r.cues.utterances(r.engine.tick(2_000), r.engine.state).single()
        assertEquals("3", three.text)
        assertFalse(three.flush)
        // Last REST countdown in the same batch as WORK's start still queues.
        val burst = r.cues.utterances(r.engine.tick(5_000), r.engine.state)
        assertFalse(burst.first { it.text == "1" }.flush)
    }

    @Test fun holdWorkCountdownStillFlushes() {
        val r = Run(listOf(item("Plank", kind = ExerciseKind.HOLD)))
        r.say(r.engine.start(0))
        r.say(r.engine.skip(0)) // HOLD WORK, 20 s
        val three = r.cues.utterances(r.engine.tick(17_000), r.engine.state).single()
        assertEquals("3", three.text)
        assertTrue(three.flush)
    }

    /** Speech for a compiled designer plan, one skip per step (readyMs = 0, as the timer runs it). */
    private fun compiledLines(dose: String): List<String> {
        val ex = Exercise(id = "calf", name = "Calf", howTo = "", kind = ExerciseKind.HOLD)
        val plan = StepCompiler.compile(ex, DosePlanner.plan("calf", dose) as TimerPlan.Steps)
        val engine = SessionEngine(plan, readyMs = 0)
        val cues = SpeechCues()
        val out = cues.utterances(engine.start(0), engine.state).map { it.text }.toMutableList()
        repeat(20) { out += cues.utterances(engine.skip(0), engine.state).map { it.text } }
        return out
    }

    @Test fun compiledStepsSpeakGetReadyAndSwitchSidesAsSuch() {
        assertEquals(
            listOf(
                "Get ready.", "Calf. Set 1 of 2, first side.", "Switch sides.", "Calf. Set 1 of 2, second side.",
                "Rest. Next: set 2 of 2, first side.", "Go.", "Switch sides.", "Calf. Set 2 of 2, second side.",
            ),
            compiledLines("2 × 30 sec each"),
        )
    }

    @Test fun compiledEasyStepsAreNotSpokenAsHold() {
        val lines = compiledLines("2 × 30 sec, 30 sec easy")
        assertEquals(listOf("Get ready.", "Calf. Hard 1 of 2.", "Easy 1 of 2.", "Calf. Hard 2 of 2.", "Easy 2 of 2."), lines)
        assertTrue(lines.none { "Hold" in it })
    }

    @Test fun compiledSingleStepNamesTheExercise() {
        assertEquals(listOf("Calf. Go."), compiledLines("30 sec"))
    }
}
