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
import java.util.UUID

/**
 * What tapping Start on a day item hands TimerService (D20): timed doses run the designer's beeps (StepClock, no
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
    /** Identifies this run in TimerState.tag, so only its own finish ticks the item. */
    val tag: String = UUID.randomUUID().toString(),
    /** False keeps the run and its pace/rest edits out of storage (the debug preview). */
    val record: Boolean = true,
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

/**
 * A test save for the run [tag]: in flight ([saving]), failed, or done with [savedSeconds] (until the screen shows the
 * snackbar and consumes it). Kept in the view model, so a result arriving after a rotation still lands.
 */
data class TimerSaveState(val tag: String = "", val saving: Boolean = false, val failed: Boolean = false, val savedSeconds: Int? = null) {
    fun savingFor(runTag: String) = saving && tag == runTag
    fun failedFor(runTag: String) = failed && tag == runTag
}

/** The panel's two styles plus the count-up test timer. */
enum class PanelStyle { STEPS, COUNT_UP, REPS }

/** The filled button: Pause while running, Resume when paused, Start at zero, Do it again at the end, Save for a test. */
enum class PrimaryAction { PAUSE, RESUME, START, AGAIN, SAVE }

/** What the close button asks first: nothing, "End this exercise?" (time so far is lost) or "Save N seconds first?". */
enum class CloseAsk { NONE, END, SAVE_FIRST }

/** The panel as plain values; strings are chosen by the composable. */
data class TimerPanelUi(
    val title: String,
    val style: PanelStyle,
    /** In a rep set the big figure is the rep ("3", with "of 10"); otherwise it is a time. */
    val bigIsRep: Boolean,
    /** Seconds left in the step, or seconds counted for a count-up; the big figure unless [bigIsRep]. */
    val bigSeconds: Int,
    val stepSecondsLeft: Int,
    /** The core's step label ("Set 1 of 3", "Rest"); null for a count-up. */
    val stepLabel: String?,
    val kind: StepKind?,
    val running: Boolean,
    /** Stopped part way: shown loudly, so it is never mistaken for running. */
    val paused: Boolean,
    val finished: Boolean,
    val primary: PrimaryAction,
    /** A stopped test offers Resume next to Save. */
    val showResume: Boolean,
    val showReset: Boolean,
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
    /** "Save N seconds" for a stopped count-up; null when there is nothing to save. */
    val saveSeconds: Int?,
    val closeAsk: CloseAsk,
    /** A whole-day run (D22): Skip skips the exercise and End ends the whole run. */
    val dayRun: Boolean = false,
)

object TimerPanelModel {
    /** While paused the screen stays on this long, then it may sleep (the timer is not running anyway). */
    const val PAUSED_SCREEN_ON_MS = 5 * 60_000L

    fun from(state: TimerState): TimerPanelUi {
        val s = state.snapshot
        val style = when {
            s.countUp -> PanelStyle.COUNT_UP
            s.itemCount > 0 && (s.paceAdjustable || s.targetReps > 0) -> PanelStyle.REPS
            else -> PanelStyle.STEPS
        }
        val paused = isPaused(state)
        val live = !s.finished
        val save = s.countedSeconds.takeIf { s.countUp && s.canSave }
        return TimerPanelUi(
            title = state.title,
            style = style,
            bigIsRep = style == PanelStyle.REPS && s.stepKind == StepKind.WORK && s.targetReps > 0 && live,
            bigSeconds = if (s.countUp) s.countedSeconds else s.stepSecondsLeft,
            stepSecondsLeft = s.stepSecondsLeft,
            stepLabel = if (s.countUp) null else s.stepLabel,
            kind = s.stepKind,
            running = s.running,
            paused = paused,
            finished = s.finished,
            primary = when {
                save != null -> PrimaryAction.SAVE
                s.running -> PrimaryAction.PAUSE
                s.finished -> PrimaryAction.AGAIN
                paused -> PrimaryAction.RESUME
                else -> PrimaryAction.START
            },
            showResume = save != null && live,
            showReset = paused && save == null,
            rep = s.rep,
            targetReps = s.targetReps,
            elapsedSeconds = (s.elapsedMs.coerceAtLeast(0) / 1000).toInt(),
            remainingSeconds = if (s.finished) 0 else s.totalSecondsLeft.coerceAtLeast(0),
            progress = if (s.totalMs > 0) (s.elapsedMs.toFloat() / s.totalMs).coerceIn(0f, 1f) else if (s.finished) 1f else 0f,
            // Only the engine core skips; StepClock (the designer's timer) has Pause/Resume, Reset and Close, as on the page.
            showSkip = (s.itemCount > 0 || s.chain != null) && live,
            showPace = style == PanelStyle.REPS && s.paceAdjustable && live,
            repSeconds = s.repSeconds,
            showRest = style == PanelStyle.REPS && s.restAdjustable && live,
            restSeconds = s.restSeconds,
            saveSeconds = save,
            closeAsk = when {
                save != null -> CloseAsk.SAVE_FIRST
                (s.chain?.elapsedMs ?: s.elapsedMs) > 0 && live -> CloseAsk.END
                else -> CloseAsk.NONE
            },
            dayRun = s.chain != null,
        )
    }

    /** How much of the paused keep-screen-on grace is left, for a pause that began at [pausedAtMs]. */
    fun pausedGraceLeftMs(pausedAtMs: Long, nowMs: Long): Long = (PAUSED_SCREEN_ON_MS - (nowMs - pausedAtMs)).coerceIn(0L, PAUSED_SCREEN_ON_MS)

    private fun isPaused(state: TimerState): Boolean = state.snapshot.let { !it.running && !it.finished && (it.chain?.elapsedMs ?: it.elapsedMs) > 0 }

    /**
     * The screen stays on while the timer runs, and while it is paused until [pausedLongEnough] (5 minutes), when the
     * user's toggle (default on) allows it.
     */
    fun keepScreenOn(enabled: Boolean, timer: TimerState?, pausedLongEnough: Boolean = false): Boolean =
        enabled && timer != null && (timer.snapshot.running || (isPaused(timer) && !pausedLongEnough))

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
