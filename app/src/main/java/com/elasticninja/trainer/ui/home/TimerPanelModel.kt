package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.how
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.model.Exercise as TimerExercise
import java.util.Locale

/**
 * What tapping Start on a day item hands TimerService (D19): timed doses run the designer's beeps (StepClock, no
 * voice); rep doses count out loud on EngineCore with the saved pace and rest. [programmeId] files the run.
 */
data class TimerStartRequest(
    val title: String,
    val plan: TimerPlan,
    val programmeId: String,
    val dayIndex: Int,
    val position: Int,
    /** The test a count-up item saves to; null otherwise. */
    val resultKey: String?,
    /** Only for rep doses (the voice needs the exercise); null runs the plan on StepClock. */
    val exercise: TimerExercise?,
    val overrides: Map<String, TimingOverride> = emptyMap(),
) {
    val groupId: String get() = "day$dayIndex.item$position"
    fun core(): TimerCore = TimerCore.of(plan, exercise, overrides, programmeId, groupId)
}

object TimerStarts {
    /** The request for [day]'s item at [position], or null when that item has no timer (rest, pack, unparsed dose). */
    fun build(programme: Programme, day: Day, position: Int, mode: Mode, overrides: Map<String, TimingOverride>): TimerStartRequest? {
        val item = day.items.getOrNull(position) ?: return null
        val plan = item.timerPlan() ?: return null
        val name = programme.exercises[item.exerciseKey]?.how(mode)?.name?.takeIf { it.isNotBlank() } ?: item.exerciseKey
        val reps = plan is TimerPlan.Reps
        return TimerStartRequest(
            title = name,
            plan = plan,
            programmeId = programme.id,
            dayIndex = day.index,
            position = position,
            resultKey = item.resultKey.takeIf { plan is TimerPlan.CountUp },
            exercise = if (reps) TimerExercise(id = item.exerciseKey, name = name, howTo = "", kind = ExerciseKind.REPS) else null,
            overrides = if (reps) overrides else emptyMap(),
        )
    }
}

/** The panel's two styles plus the count-up test timer. */
enum class PanelStyle { STEPS, COUNT_UP, REPS }

enum class PrimaryAction { STOP, START, AGAIN }

/** The panel as plain values; strings are chosen by the composable. */
data class TimerPanelUi(
    val title: String,
    val style: PanelStyle,
    /** The big number: seconds left in the step, or seconds counted for a count-up. */
    val bigSeconds: Int,
    /** The core's step label ("Set 1 of 3", "Rest"); null for a count-up. */
    val stepLabel: String?,
    val kind: StepKind?,
    val running: Boolean,
    /** Stopped part way: shown loudly, so it is never mistaken for running. */
    val paused: Boolean,
    val finished: Boolean,
    val primary: PrimaryAction,
    val rep: Int,
    val targetReps: Int,
    val elapsedSeconds: Int,
    val remainingSeconds: Int,
    val progress: Float,
    val showSkip: Boolean,
    val showPace: Boolean,
    val repSeconds: Double,
    val showRest: Boolean,
    val restSeconds: Int,
    /** "Save N sec" for a stopped count-up; null when there is nothing to save. */
    val saveSeconds: Int?,
    /** Changes only on a step change, pause/resume or finish: what TalkBack is told about (never per tick). */
    val announceKey: String,
)

object TimerPanelModel {
    fun from(state: TimerState): TimerPanelUi {
        val s = state.snapshot
        val style = when {
            s.countUp -> PanelStyle.COUNT_UP
            s.itemCount > 0 && (s.paceAdjustable || s.targetReps > 0) -> PanelStyle.REPS
            else -> PanelStyle.STEPS
        }
        val paused = !s.running && !s.finished && s.elapsedMs > 0
        val elapsed = (s.elapsedMs.coerceAtLeast(0) / 1000).toInt()
        val remaining = if (s.finished) 0 else s.totalSecondsLeft.coerceAtLeast(0)
        val live = !s.finished
        return TimerPanelUi(
            title = state.title,
            style = style,
            bigSeconds = if (s.countUp) s.countedSeconds else s.stepSecondsLeft,
            stepLabel = if (s.countUp) null else s.stepLabel,
            kind = s.stepKind,
            running = s.running,
            paused = paused,
            finished = s.finished,
            primary = when {
                s.running -> PrimaryAction.STOP
                s.finished -> PrimaryAction.AGAIN
                else -> PrimaryAction.START
            },
            rep = s.rep,
            targetReps = s.targetReps,
            elapsedSeconds = elapsed,
            remainingSeconds = remaining,
            progress = if (s.totalMs > 0) (s.elapsedMs.toFloat() / s.totalMs).coerceIn(0f, 1f) else if (s.finished) 1f else 0f,
            // Only the engine core skips; StepClock (the designer's timer) has Start/Stop, Reset and Close, as on the page.
            showSkip = s.itemCount > 0 && live,
            showPace = style == PanelStyle.REPS && s.paceAdjustable && live,
            repSeconds = s.repSeconds,
            showRest = style == PanelStyle.REPS && s.restAdjustable && live,
            restSeconds = s.restSeconds,
            saveSeconds = s.countedSeconds.takeIf { s.countUp && s.canSave },
            announceKey = "${s.stepIndex}/${if (s.finished) "done" else if (paused) "paused" else if (s.running) "run" else "idle"}",
        )
    }

    /** Keep the screen on only while a timer counts and the user's toggle (default on) allows it. */
    fun keepScreenOn(enabled: Boolean, timer: TimerState?): Boolean = enabled && timer?.snapshot?.running == true

    /** "m:ss", or "h:mm:ss" past an hour. */
    fun clock(seconds: Int): String {
        val t = seconds.coerceAtLeast(0)
        val h = t / 3600
        val m = (t % 3600) / 60
        val sec = t % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec) else String.format(Locale.ROOT, "%d:%02d", m, sec)
    }

    /** Rest stepper moves 5 s a press, as in the v1 runner; the core clamps to 0..600 s. */
    const val REST_STEP_SECONDS = 5
}
