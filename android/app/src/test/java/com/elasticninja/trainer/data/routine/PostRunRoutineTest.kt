package com.elasticninja.trainer.data.routine

import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.Step
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.v2.Routine
import com.elasticninja.trainer.model.v2.RoutineSession
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The committed post-run routine (D38): runs everywhere, no designer page needed. */
class PostRunRoutineTest {
    private fun asset(path: String) = File("src/main/assets/$path").readText()
    private val loaded = requireNotNull(
        RoutineLoader.load(
            asset(RoutineLoader.POST_RUN_ASSET), asset(RoutineLoader.POST_RUN_POSES_ASSET),
            asset("diagrams/first-chair-poses.json"),
        ),
    )
    private val routine: Routine = loaded.routine
    private fun session(key: String) = requireNotNull(routine.session(key))

    private fun items(s: RoutineSession): List<List<PlanItem>> = s.items.map {
        it.planItems(routine.exercises.getValue(it.exerciseKey).name, routine.restSeconds)
    }

    /** Seconds spent in the moves themselves, without rests, side switches or get-ready. */
    private fun workSeconds(s: RoutineSession): Double = items(s).flatten().sumOf { p ->
        when {
            p.exercise.kind == ExerciseKind.REPS -> p.sets * p.reps * p.repSeconds
            p.stepKind?.isWork == true -> p.holdSeconds.toDouble()
            else -> 0.0
        }
    }

    /** What the timer runs per dose, rests and switches included, summed over the session. */
    private fun timerSeconds(s: RoutineSession): Long = items(s).sumOf { SessionEngine(it, readyMs = 0).state.estimatedRemainingMs } / 1000

    @Test fun routineLoadsWithBothSessionsAndEveryFigure() {
        assertEquals(RoutineLoader.POST_RUN_ID, routine.id)
        assertEquals(listOf("full", "short"), routine.sessions.map { it.key })
        assertEquals(10, routine.restSeconds)
        routine.exercises.values.forEach { e ->
            assertTrue(e.key, e.name.isNotBlank() && e.howTo.isNotBlank() && !e.cue.isNullOrBlank())
            assertTrue(e.key, !e.easier.isNullOrBlank() && !e.equipment.isNullOrBlank() && !e.why.isNullOrBlank())
            val frames = e.diagramKey?.let { loaded.poses?.forExercise(it, gym = false) }
            assertNotNull(e.key, frames)
            assertTrue(e.key, frames!!.size in 1..2)
        }
        assertEquals(listOf("pr-walk"), session("full").items.filter { it.optional }.map { it.exerciseKey })
    }

    @Test fun codesAreFixedLowercaseAndUnique() {
        val full = listOf(
            "pr-walk", "pr-calf-straight", "pr-calf-bent", "pr-hip-kneel", "pr-hamstring", "pr-glute",
            "pr-thigh", "pr-open-book", "pr-bridge", "pr-bird-dog", "pr-side-plank", "pr-balance",
        )
        val short = listOf("pr-calf-straight", "pr-hip-kneel", "pr-hamstring", "pr-glute", "pr-bridge", "pr-balance")
        assertEquals(full, session("full").items.map { it.exerciseKey })
        assertEquals(short, session("short").items.map { it.exerciseKey })
        assertEquals(full.toSet(), routine.exercises.keys)
        routine.exercises.forEach { (k, e) -> assertEquals(k, e.key); assertTrue(k, Regex("^pr-[a-z]+(-[a-z]+)*$").matches(k)) }
        routine.sessions.forEach { s -> assertEquals(s.items.size, s.items.map { it.exerciseKey }.toSet().size) }
    }

    @Test fun timedDosesCompileToStepsWithTheRoutineRest() {
        val calf = session("full").items.first { it.exerciseKey == "pr-calf-straight" }.timerPlan(routine.restSeconds)
        assertEquals(
            TimerPlan.Steps(listOf(
                Step("Get ready", 5, false, StepKind.GET_READY),
                Step("Set 1 of 2, first side", 20, true), Step("Switch sides", 8, false, StepKind.SWITCH),
                Step("Set 1 of 2, second side", 20, true), Step("Rest", 10, false, StepKind.REST),
                Step("Set 2 of 2, first side", 20, true), Step("Switch sides", 8, false, StepKind.SWITCH),
                Step("Set 2 of 2, second side", 20, true),
            )),
            calf,
        )
        val walk = session("full").items.first().timerPlan(routine.restSeconds)
        assertEquals(TimerPlan.Steps(listOf(Step("Go", 120, true))), walk)
    }

    @Test fun repDosesCompileToPacedRepsWithTheRoutineRest() {
        val byKey = session("full").items.associateBy { it.exerciseKey }
        assertEquals(TimerPlan.Reps(2, 10, perSide = false), byKey.getValue("pr-bridge").timerPlan(10))
        assertEquals(TimerPlan.Reps(2, 5, perSide = true), byKey.getValue("pr-bird-dog").timerPlan(10))
        assertEquals(TimerPlan.Reps(1, 6, perSide = true), byKey.getValue("pr-open-book").timerPlan(10))
        val bird = byKey.getValue("pr-bird-dog").planItems("Bird dog", 10)
        assertEquals(listOf("left", "right"), bird.map { it.side })
        bird.forEach { assertEquals(5.0, it.repSeconds, 0.0); assertEquals(10, it.restSeconds); assertEquals(2, it.sets) }
        assertEquals(3.0, byKey.getValue("pr-bridge").planItems("Glute bridge", 10).single().repSeconds, 0.0)
    }

    @Test fun everyDoseHasATimer() {
        routine.sessions.flatMap { it.items }.forEach { assertTrue(it.dose, it.planItems("x", routine.restSeconds).isNotEmpty()) }
    }

    @Test fun sessionDurationsMatchTheApprovedLengths() {
        // Exercise time: 880 s full (about 14 min, the walk included), 290 s short (about 5 min).
        assertEquals(880.0, workSeconds(session("full")), 0.0)
        assertEquals(290.0, workSeconds(session("short")), 0.0)
        assertTrue(workSeconds(session("full")) / 60 in 12.0..16.0)
        assertTrue(workSeconds(session("short")) / 60 in 4.0..6.0)
        assertEquals(14, session("full").minutes)
        assertEquals(5, session("short").minutes)
        // With 10 s rests and 8 s side switches the timer runs longer; pinned so a dose change is noticed.
        assertEquals(1086L, timerSeconds(session("full")))
        assertEquals(330L, timerSeconds(session("short")))
    }

    @Test fun safetyTextIsExactAndTheWristTipIsThere() {
        assertEquals(
            "Move slowly and breathe normally. A stretch should feel like a mild pull, never pain, so don't bounce or push " +
                "to your limit. Stop any exercise that causes sharp, pinching or worsening pain, and skip anything that " +
                "doesn't feel right today. If something still hurts the next day, rest it, and check with a " +
                "physiotherapist or doctor before carrying on.",
            routine.safety,
        )
        assertTrue(routine.tips.single().startsWith("Wear wrist guards when you ride"))
    }

    @Test fun routineTextMakesNoPreventionOrRecoveryClaims() {
        val text = buildList {
            add(routine.title); add(routine.safety); addAll(routine.tips)
            routine.sessions.forEach { add(it.title) }
            routine.exercises.values.forEach { e -> addAll(listOfNotNull(e.name, e.howTo, e.cue, e.easier, e.equipment, e.why)) }
        }.joinToString("\n").lowercase()
        val claims = listOf(
            "prevent", "protect", "recover", "recovery", "soreness", "heal", "cure", "treat", "injury-free", "reduce injur",
        ).map { Regex(Regex.escape(it)) } + Regex("""\bease[sd]?\b""")
        claims.forEach { assertTrue("claim word: ${it.pattern}", !it.containsMatchIn(text)) }
    }

    @Test fun loaderRejectsBrokenRoutines() {
        assertNull(RoutineLoader.load(null))
        assertNull(RoutineLoader.load("{not json"))
        assertNull(RoutineLoader.load(ok.replace("\"exerciseKey\": \"pr-glute\"", "\"exerciseKey\": \"pr-missing\"")))
        assertNull(RoutineLoader.load(ok.replace("\"id\": \"post-run-v1\"", "\"id\": \"\"")))
        // Without poses the routine still loads, with no figures.
        val bare = requireNotNull(RoutineLoader.load(ok))
        assertNull(bare.poses)
        assertTrue(bare.routine.exercises.values.all { it.diagramKey == null })
    }

    private val ok = asset(RoutineLoader.POST_RUN_ASSET)

    @Test fun loaderRejectsOversizeAndEmptyRoutines() {
        val pad = "x".repeat(com.elasticninja.trainer.data.handover.MAX_HANDOVER_ASSET_BYTES)
        assertNull(RoutineLoader.load(ok.replaceFirst("{", "{\"pad\": \"$pad\",")))
        val noSessions = Regex("\"sessions\": \\[.*?\\],\\s*\"exercises\"", RegexOption.DOT_MATCHES_ALL)
        val none = ok.replace(noSessions, "\"sessions\": [], \"exercises\"")
        assertTrue(none != ok)
        assertNull(RoutineLoader.load(none))
        val shortItems = Regex("(\"key\": \"short\",\\s*\"title\": \"[^\"]*\",\\s*\"minutes\": 5,\\s*\"items\": )\\[.*?\\]", RegexOption.DOT_MATCHES_ALL)
        val emptyShort = ok.replace(shortItems, "$1[]")
        assertTrue(emptyShort != ok)
        assertNull(RoutineLoader.load(emptyShort))
    }

    @Test fun loaderRejectsOutOfRangeTimings() {
        assertNull(RoutineLoader.load(ok.replace("\"restSeconds\": 10", "\"restSeconds\": -1")))
        assertNull(RoutineLoader.load(ok.replace("\"restSeconds\": 10", "\"restSeconds\": 121")))
        assertNotNull(RoutineLoader.load(ok.replace("\"restSeconds\": 10", "\"restSeconds\": 120")))
        assertNull(RoutineLoader.load(ok.replaceFirst("\"repSeconds\": 5.0", "\"repSeconds\": 0.0")))
        assertNull(RoutineLoader.load(ok.replaceFirst("\"repSeconds\": 5.0", "\"repSeconds\": -2.0")))
        assertNull(RoutineLoader.load(ok.replaceFirst("\"repSeconds\": 5.0", "\"repSeconds\": 61.0")))
        assertNotNull(RoutineLoader.load(ok.replaceFirst("\"repSeconds\": 5.0", "\"repSeconds\": 60.0")))
        assertNull(RoutineLoader.load(ok.replace("\"dose\": \"2 × 10\"", "\"dose\": \"as many as you like\"")))
    }

    @Test fun brokenFigureJsonLeavesTheRoutineWithoutFigures() {
        val r = requireNotNull(RoutineLoader.load(ok, "{not json", "{\"diagrams\": 3}"))
        assertNull(r.poses)
        assertTrue(r.routine.exercises.values.all { it.diagramKey == null })
        // A broken routine-poses file still leaves the shared figures in use.
        val shared = requireNotNull(RoutineLoader.load(ok, "{not json", asset("diagrams/first-chair-poses.json")))
        assertEquals("bridge", shared.routine.exercises.getValue("pr-bridge").diagramKey)
        assertNull(shared.routine.exercises.getValue("pr-walk").diagramKey)
    }

    @Test fun reusedFiguresComeFromTheSharedPoses() {
        val keys = routine.exercises.mapValues { it.value.diagramKey }
        assertEquals("bridge", keys["pr-bridge"])
        assertEquals("bird", keys["pr-bird-dog"])
        assertEquals("stand", keys["pr-balance"])
        // Moving doses have two frames, holds one.
        val frames = { k: String -> loaded.poses!!.diagrams.getValue(keys.getValue(k)!!).size }
        listOf("pr-walk", "pr-open-book", "pr-bridge", "pr-bird-dog").forEach { assertEquals(it, 2, frames(it)) }
        listOf("pr-calf-straight", "pr-calf-bent", "pr-hip-kneel", "pr-hamstring", "pr-glute", "pr-thigh", "pr-side-plank", "pr-balance")
            .forEach { assertEquals(it, 1, frames(it)) }
    }
}
