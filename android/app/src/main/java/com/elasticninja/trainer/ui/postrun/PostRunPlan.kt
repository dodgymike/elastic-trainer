package com.elasticninja.trainer.ui.postrun

import com.elasticninja.trainer.data.routine.LoadedRoutine
import com.elasticninja.trainer.engine.ExerciseLogs
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Routine
import com.elasticninja.trainer.model.v2.RoutineItem
import com.elasticninja.trainer.model.v2.RoutineSession
import com.elasticninja.trainer.timer.ChainLink
import com.elasticninja.trainer.timer.DayChain
import com.elasticninja.trainer.timer.EngineCore
import com.elasticninja.trainer.timer.StepClock
import com.elasticninja.trainer.timer.TimerCore
import kotlin.math.roundToInt

/** One page of a post-run session: the routine item at [position], its exercise and its timer plan. */
data class PostRunItem(val position: Int, val item: RoutineItem, val exercise: Exercise, val plan: TimerPlan) {
    val name: String get() = exercise.name
    val isReps: Boolean get() = plan is TimerPlan.Reps
    val groupId: String get() = "postrun.item$position"
}

/**
 * The post-run routine as timers (D40), free of Compose so it is unit-tested. Timed doses run on StepClock like a
 * day card; rep doses run on EngineCore from [RoutineItem.planItems], so the routine's rest and rep pace are kept.
 */
object PostRunPlan {
    const val FULL = "full"
    const val SHORT = "short"

    fun session(routine: Routine, key: String): RoutineSession? = routine.session(key)

    /** The session's items in order; an item whose exercise or plan is missing is left out (the loader rejects those). */
    fun items(routine: Routine, key: String): List<PostRunItem> =
        session(routine, key)?.items.orEmpty().mapIndexedNotNull { i, item ->
            val ex = routine.exercises[item.exerciseKey] ?: return@mapIndexedNotNull null
            val plan = item.timerPlan(routine.restSeconds) ?: return@mapIndexedNotNull null
            PostRunItem(i, item, ex, plan)
        }

    /** The engine items a rep dose counts through, at the routine's pace and rest; empty for timed doses. */
    fun planItems(routine: Routine, p: PostRunItem): List<PlanItem> = p.item.planItems(p.name, routine.restSeconds, p.groupId)

    /** A fresh timer for one item, as its card's Start runs it. */
    fun core(routine: Routine, p: PostRunItem): TimerCore = when (val plan = p.plan) {
        is TimerPlan.Reps -> EngineCore(planItems(routine, p), readyMs = EngineCore.REP_READY_MS)
        else -> StepClock(plan)
    }

    /** "Run the whole routine": [items] in order with a get-ready before each, as Run whole day does (D22). */
    fun chain(routine: Routine, items: List<PostRunItem>): DayChain = DayChain(
        items.map { p ->
            ChainLink(
                position = p.position, name = p.name, tip = p.exercise.cue?.takeIf { it.isNotBlank() }, core = core(routine, p),
                transitionMs = if (p.isReps) DayChain.REP_TRANSITION_MS else DayChain.TRANSITION_MS,
            )
        },
    )

    /** One item's own timer length in ms (its get-ready, sets, rests and side switches), as its card runs it. */
    fun itemMs(routine: Routine, p: PostRunItem): Long = core(routine, p).snapshot(0).totalMs.coerceAtLeast(0)

    /** Each item's estimate for the pager's minutes left: its own timer plus the get-ready a whole run adds before it. */
    fun pagerMs(routine: Routine, p: PostRunItem): Long =
        itemMs(routine, p) + if (p.isReps) DayChain.REP_TRANSITION_MS else DayChain.TRANSITION_MS

    /** The sum of each card's own timer in whole seconds: ET-68's 1086 s and 330 s plus 5 s get-ready per rep card. */
    fun timerSeconds(routine: Routine, key: String): Long = items(routine, key).sumOf { itemMs(routine, it) } / 1000

    /** "Run the whole routine" from start to end, every get-ready between exercises included, in whole seconds. */
    fun runSeconds(routine: Routine, key: String, skipOptional: Boolean = false): Long {
        val list = items(routine, key).filter { !(skipOptional && it.item.optional) }
        if (list.isEmpty()) return 0
        return (chain(routine, list).snapshot(0).chain?.leftMs ?: 0L).coerceAtLeast(0) / 1000
    }

    /** Whole minutes, rounded to the nearest (a half rounds up), never below 1 for a non-empty session. */
    fun aboutMinutes(seconds: Long): Int = if (seconds <= 0) 0 else (seconds / 60.0).roundToInt().coerceAtLeast(1)

    /** The chooser's subtitle figure for a session: the whole run's real length, about [aboutMinutes] of it. */
    fun aboutMinutes(loaded: LoadedRoutine, key: String): Int = aboutMinutes(runSeconds(loaded.routine, key))

    /** [template] is the chooser's R.string.start_post_run_time ("About %1$d min"). */
    fun aboutText(seconds: Long, template: String): String = String.format(template, aboutMinutes(seconds))

    /** What sits where the run button goes: nothing when all is ticked, the off note while today's advice says stop. */
    enum class RunControl { NONE, OFF_NOTE, BUTTON }

    fun runControl(stopActive: Boolean, itemsLeft: Int): RunControl = when {
        itemsLeft <= 0 -> RunControl.NONE
        stopActive -> RunControl.OFF_NOTE
        else -> RunControl.BUTTON
    }

    /** What a finished item did, as a full run of its plan would log it (sets, reps, work time). */
    fun plannedLog(routine: Routine, p: PostRunItem): ExerciseLog {
        val plan = p.plan
        if (plan is TimerPlan.Reps) {
            val items = planItems(routine, p)
            val logs = items.map {
                ExerciseLog(it.exercise.id, it.sets, it.sets * it.reps, (it.sets * it.reps * it.repSeconds).roundToInt(), skipped = false)
            }
            return ExerciseLogs.foldSteps(items, logs).singleOrNull() ?: ExerciseLog(p.exercise.key, 0, 0, 0, true)
        }
        val work = (plan as? TimerPlan.Steps)?.steps.orEmpty().filter { it.isWork }
        // Each side of a set is its own work step (DosePlanner's "each" rule); a set counts once both sides ran.
        val sides = if ("each" in p.item.dose) 2 else 1
        return ExerciseLog(p.exercise.key, setsCompleted = work.size / sides, repsCompleted = 0, workSeconds = work.sumOf { it.seconds }, skipped = false)
    }

    /** A not-done item's log: nothing completed, marked skipped. */
    fun skippedLog(p: PostRunItem): ExerciseLog = ExerciseLog(p.exercise.key, 0, 0, 0, skipped = true)
}
