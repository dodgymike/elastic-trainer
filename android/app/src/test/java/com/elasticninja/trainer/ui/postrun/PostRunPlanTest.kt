package com.elasticninja.trainer.ui.postrun

import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.Exercise as TimerExercise
import com.elasticninja.trainer.timer.DayChain
import com.elasticninja.trainer.timer.EngineCore
import com.elasticninja.trainer.timer.StepClock
import com.elasticninja.trainer.timer.TimerCore
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The post-run pager plan, timer totals and "About N min" (ET-70, D40). */
class PostRunPlanTest {
    private fun asset(path: String) = File("src/main/assets/$path").readText()
    private val loaded = requireNotNull(
        RoutineLoader.load(asset(RoutineLoader.POST_RUN_ASSET), asset(RoutineLoader.POST_RUN_POSES_ASSET), asset("diagrams/first-chair-poses.json")),
    )
    private val routine = loaded.routine
    private val template = Regex("""<string name="start_post_run_time">(.*?)</string>""")
        .find(File("src/main/res/values/home_strings.xml").readText())!!.groupValues[1].replace("\\u00A0", "\u00A0")

    @Test fun eachDoseTimerSumsToThePinnedTotalsPlusTheRepGetReady() {
        // ET-68 pinned 1086 s and 330 s with no get-ready; a rep card's timer adds its 5 s get-ready (3 full, 1 short).
        assertEquals(1086L + 3 * 5, PostRunPlan.timerSeconds(routine, "full"))
        assertEquals(330L + 5, PostRunPlan.timerSeconds(routine, "short"))
    }

    @Test fun aboutTextRoundsToTheNearestMinute() {
        assertEquals("About 18\u00A0min", PostRunPlan.aboutText(1086, template))
        // 5.5 minutes: a half rounds up.
        assertEquals("About 6\u00A0min", PostRunPlan.aboutText(330, template))
        assertEquals(18, PostRunPlan.aboutMinutes(1079))
        assertEquals(17, PostRunPlan.aboutMinutes(1049))
        assertEquals(1, PostRunPlan.aboutMinutes(5))
        assertEquals(0, PostRunPlan.aboutMinutes(0))
    }

    @Test fun wholeRunAddsTheGetReadyBeforeEachExercise() {
        val full = PostRunPlan.items(routine, "full")
        val short = PostRunPlan.items(routine, "short")
        val gaps = { list: List<PostRunItem> -> list.sumOf { if (it.isReps) DayChain.REP_TRANSITION_MS else DayChain.TRANSITION_MS } / 1000 }
        assertEquals(1101L + gaps(full), PostRunPlan.runSeconds(routine, "full"))
        assertEquals(335L + gaps(short), PostRunPlan.runSeconds(routine, "short"))
        // Pinned, so a dose change is noticed: what the chooser's subtitles say.
        assertEquals(1206L, PostRunPlan.runSeconds(routine, "full"))
        assertEquals(390L, PostRunPlan.runSeconds(routine, "short"))
        assertEquals(20, PostRunPlan.aboutMinutes(loaded, "full"))
        assertEquals(7, PostRunPlan.aboutMinutes(loaded, "short")) // 6.5 min: a half rounds up
        assertEquals(20, postRunAboutMinutes(loaded, "full"))
        assertEquals(null, postRunAboutMinutes(loaded, "nope"))
        // Skipping the optional walk takes its 2 minutes and get-ready off.
        assertEquals(1206L - 120 - 10, PostRunPlan.runSeconds(routine, "full", skipOptional = true))
    }

    @Test fun pagerHasOnePagePerItemInOrder() {
        val items = PostRunPlan.items(routine, "full")
        assertEquals(routine.session("full")!!.items.map { it.exerciseKey }, items.map { it.exercise.key })
        assertEquals((0 until 12).toList(), items.map { it.position })
        assertEquals(listOf("pr-walk"), items.filter { it.item.optional }.map { it.exercise.key })
        assertEquals(listOf("pr-open-book", "pr-bridge", "pr-bird-dog"), items.filter { it.isReps }.map { it.exercise.key })
    }

    @Test fun repCardsKeepTheRoutinePaceAndRest() {
        val items = PostRunPlan.items(routine, "full").associateBy { it.exercise.key }
        val bridge = items.getValue("pr-bridge")
        val plan = PostRunPlan.planItems(routine, bridge)
        assertEquals(3.0, plan.single().repSeconds, 0.0)
        assertEquals(10, plan.single().restSeconds)
        assertEquals(bridge.groupId, plan.single().groupId)
        assertTrue(PostRunPlan.core(routine, bridge) is EngineCore)
        val dayCard = TimerCore.of(bridge.plan, TimerExercise(id = "pr-bridge", name = "x", howTo = "", kind = ExerciseKind.REPS)).snapshot(0).totalMs
        // The day-card path uses its default 20 s rest, so it runs 10 s longer than the routine's 10 s rest.
        assertEquals(10_000L, dayCard - PostRunPlan.itemMs(routine, bridge))
        val bird = PostRunPlan.planItems(routine, items.getValue("pr-bird-dog"))
        bird.forEach { assertEquals(5.0, it.repSeconds, 0.0); assertEquals(10, it.restSeconds) }
    }

    @Test fun timedCardsRunTheirStepsWithTheRoutineRest() {
        val calf = PostRunPlan.items(routine, "full").first { it.exercise.key == "pr-calf-straight" }
        assertTrue(PostRunPlan.core(routine, calf) is StepClock)
        val steps = (calf.plan as TimerPlan.Steps).steps
        assertEquals(listOf(10), steps.filter { it.label == "Rest" }.map { it.seconds })
        // Get ready 5 + 4 × 20 work + 2 switches of 8 + one rest of 10.
        assertEquals(111_000L, PostRunPlan.itemMs(routine, calf))
    }

    @Test fun plannedLogsCountSetsRepsAndWorkTime() {
        val items = PostRunPlan.items(routine, "full").associateBy { it.exercise.key }
        val calf = PostRunPlan.plannedLog(routine, items.getValue("pr-calf-straight"))
        assertEquals(2, calf.setsCompleted); assertEquals(0, calf.repsCompleted); assertEquals(80, calf.workSeconds)
        val bird = PostRunPlan.plannedLog(routine, items.getValue("pr-bird-dog"))
        assertEquals("pr-bird-dog", bird.exerciseId)
        assertEquals(2, bird.setsCompleted); assertEquals(20, bird.repsCompleted); assertEquals(100, bird.workSeconds)
        val walk = PostRunPlan.plannedLog(routine, items.getValue("pr-walk"))
        assertEquals(1, walk.setsCompleted); assertEquals(120, walk.workSeconds)
        assertTrue(PostRunPlan.skippedLog(items.getValue("pr-walk")).skipped)
    }

    @Test fun afterRunDatesShowTheYearOnlyWhenItIsNotThisYear() {
        val today = java.time.LocalDate.of(2026, 12, 27)
        assertEquals(AfterRunRows.SKELETON_THIS_YEAR, AfterRunRows.skeleton(java.time.LocalDate.of(2026, 1, 3), today))
        assertEquals(AfterRunRows.SKELETON_OTHER_YEAR, AfterRunRows.skeleton(java.time.LocalDate.of(2025, 12, 30), today))
        assertTrue(!AfterRunRows.SKELETON_THIS_YEAR.contains('y') && AfterRunRows.SKELETON_OTHER_YEAR.contains('y'))
    }

    @Test fun stopAdviceSwapsTheRunButtonForTheOffNote() {
        assertEquals(PostRunPlan.RunControl.BUTTON, PostRunPlan.runControl(stopActive = false, itemsLeft = 3))
        assertEquals(PostRunPlan.RunControl.OFF_NOTE, PostRunPlan.runControl(stopActive = true, itemsLeft = 3))
        assertEquals(PostRunPlan.RunControl.NONE, PostRunPlan.runControl(stopActive = true, itemsLeft = 0))
        assertEquals(PostRunPlan.RunControl.NONE, PostRunPlan.runControl(stopActive = false, itemsLeft = 0))
    }
}
