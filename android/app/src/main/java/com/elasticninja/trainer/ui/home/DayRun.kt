package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.data.PainCopy
import com.elasticninja.trainer.domain.progress.PainLog
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.DayAdvice
import com.elasticninja.trainer.engine.StepKind
import com.elasticninja.trainer.engine.TimerPlan
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.how
import com.elasticninja.trainer.timer.ChainInfo
import com.elasticninja.trainer.timer.ChainLink
import com.elasticninja.trainer.timer.DayChain
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerState
import java.util.UUID

/**
 * "Run whole day" (ET-48, D22): the day's timed and rep items, in order, as one [DayChain]. Each [items] entry is the
 * request a card's own Start would make, so a chained exercise runs, records and ticks exactly like a single card.
 */
data class DayRunRequest(
    val title: String,
    val programmeId: String,
    val dayIndex: Int,
    val items: List<TimerStartRequest>,
    val tips: List<String?>,
    val tag: String = UUID.randomUUID().toString(),
    val record: Boolean = true,
) {
    val positions: List<Int> get() = items.map { it.position }

    fun core(): TimerCore = DayChain(
        items.mapIndexed { i, r ->
            ChainLink(
                position = r.position, name = r.title, tip = tips.getOrNull(i), core = r.core(),
                transitionMs = if (r.plan is TimerPlan.Reps) DayChain.REP_TRANSITION_MS else DayChain.TRANSITION_MS,
            )
        },
    )
}

object DayRun {
    /**
     * Positions a day run takes: items with a timer plan, except count-up tests, which wait for a Save by hand.
     * Rest, pack and text-only items have no plan and are left out.
     */
    fun positions(day: Day): List<Int> = day.items.indices.filter { i ->
        day.items[i].timerPlan().let { it != null && it !is TimerPlan.CountUp }
    }

    /** The button shows on a day that is not done and has at least one exercise to run. */
    fun shows(day: Day, dayDone: Boolean): Boolean = !dayDone && positions(day).isNotEmpty()

    /** True when today's pain advice says stop: the day run is then off (button hidden, start refused). */
    fun stopAdvice(state: ProgressState, day: Day, copy: PainCopy?): Boolean =
        (PainLog.adviceFor(state, day.index, copy, genericStop = "stop") as? DayAdvice.Lines)?.lines?.any { it.stop } == true

    fun build(programme: Programme, day: Day, mode: Mode, overrides: Map<String, TimingOverride>): DayRunRequest? {
        val items = positions(day).mapNotNull { TimerStarts.build(programme, day, it, mode, overrides) }
        if (items.isEmpty()) return null
        val tips = items.map { r ->
            programme.exercises[day.items[r.position].exerciseKey]?.how(mode)?.cue?.takeIf { it.isNotBlank() }
        }
        return DayRunRequest(day.title, programme.id, day.index, items, tips)
    }

    /** The whole run's estimate in whole minutes (rounded up), the same estimate the panel starts from; 0 when none. */
    fun minutes(programme: Programme, day: Day, mode: Mode, overrides: Map<String, TimingOverride>): Int =
        estimate(programme, day, mode, overrides)?.minutes ?: 0

    /** The button's figures, both from the one run it would start (D23); null when there is nothing to run. */
    fun estimate(programme: Programme, day: Day, mode: Mode, overrides: Map<String, TimingOverride>): DayRunEstimate? {
        val run = build(programme, day, mode, overrides) ?: return null
        val ms = run.core().snapshot(0).chain?.leftMs ?: 0
        return DayRunEstimate(count = run.items.size, minutes = ((ms + 59_999) / 60_000).toInt())
    }
}

/** "Run whole day · [count] timed · [minutes] min": [count] is the timed items the run takes, not every item. */
data class DayRunEstimate(val count: Int, val minutes: Int)

/** What the day-run panel shows: the next exercise's get-ready, an exercise, or the summary at the end. */
enum class DayRunPhase { READY, EXERCISE, DONE }

/** How the run ended: every exercise ticked, some, or none. */
enum class DayRunEnding { ALL, SOME, NONE }

enum class DayRunPrimary { START, PAUSE, RESUME, CLOSE }

/** A unit of a spoken time span ("14 minutes 10 seconds"). */
enum class SpanUnit { HOURS, MINUTES, SECONDS }

/**
 * The one TalkBack live region of the day run (D22): it changes once per exercise ("Exercise 2 of 5: name") and once
 * at the end, never per second, step or rep.
 */
data class DayRunAnnounce(val phase: DayRunPhase, val number: Int, val count: Int, val name: String, val ticked: Int)

/** The day-run panel as plain values; strings are chosen by the composable (DayRunPanel). */
data class DayRunUi(
    val phase: DayRunPhase,
    val number: Int,
    val count: Int,
    val name: String,
    val tip: String?,
    /** In a rep set the big figure is the rep; otherwise the step's seconds left. */
    val bigIsRep: Boolean,
    val rep: Int,
    val targetReps: Int,
    val bigSeconds: Int,
    val stepLabel: String?,
    val kind: StepKind?,
    val progress: Float,
    val running: Boolean,
    val paused: Boolean,
    /** Whole-run running time (pauses excluded) and the estimate of what is left, in seconds. */
    val sessionSeconds: Int,
    val leftSeconds: Int,
    val ticked: Int,
    val ending: DayRunEnding?,
    val primary: DayRunPrimary,
    val showSkip: Boolean,
    val showRestart: Boolean,
    val closeAsk: CloseAsk,
    val announce: DayRunAnnounce,
)

object DayRunPanelModel {
    fun from(state: TimerState): DayRunUi? {
        val s = state.snapshot
        val c = s.chain ?: return null
        val phase = when {
            s.finished -> DayRunPhase.DONE
            c.transition -> DayRunPhase.READY
            else -> DayRunPhase.EXERCISE
        }
        val started = c.elapsedMs > 0 || s.running
        val paused = !s.running && !s.finished && c.elapsedMs > 0
        val number = (c.index + 1).coerceAtMost(c.count)
        val ticked = c.finishedPositions.size
        val ending = if (phase != DayRunPhase.DONE) null else ending(c.count, ticked)
        val exercise = phase == DayRunPhase.EXERCISE
        return DayRunUi(
            phase = phase,
            number = number,
            count = c.count,
            name = c.name,
            tip = c.tip,
            bigIsRep = exercise && s.stepKind == StepKind.WORK && s.targetReps > 0,
            rep = s.rep,
            targetReps = s.targetReps,
            bigSeconds = if (phase == DayRunPhase.DONE) seconds(c.elapsedMs) else s.stepSecondsLeft,
            stepLabel = if (exercise) s.stepLabel else null,
            kind = s.stepKind,
            progress = if (s.totalMs > 0) (s.elapsedMs.toFloat() / s.totalMs).coerceIn(0f, 1f) else 0f,
            running = s.running,
            paused = paused,
            sessionSeconds = seconds(c.elapsedMs),
            leftSeconds = if (phase == DayRunPhase.DONE) 0 else ((c.leftMs.coerceAtLeast(0) + 999) / 1000).toInt(),
            ticked = ticked,
            ending = ending,
            primary = when {
                phase == DayRunPhase.DONE -> DayRunPrimary.CLOSE
                s.running -> DayRunPrimary.PAUSE
                started -> DayRunPrimary.RESUME
                else -> DayRunPrimary.START
            },
            showSkip = phase != DayRunPhase.DONE,
            showRestart = paused,
            closeAsk = if (phase != DayRunPhase.DONE && c.elapsedMs > 0) CloseAsk.END else CloseAsk.NONE,
            announce = DayRunAnnounce(phase.takeIf { it == DayRunPhase.DONE } ?: DayRunPhase.EXERCISE, number, c.count,
                if (phase == DayRunPhase.DONE) "" else c.name, if (phase == DayRunPhase.DONE) ticked else 0),
        )
    }

    /** How a run of [count] exercises ended with [ticked] of them ticked. */
    fun ending(count: Int, ticked: Int): DayRunEnding = when (ticked) {
        count -> DayRunEnding.ALL
        0 -> DayRunEnding.NONE
        else -> DayRunEnding.SOME
    }

    /** The session's two clocks, done then left: "About 12:48 left" leads, "0:20 done" follows (ET-60). */
    fun sessionClocks(ui: DayRunUi): Pair<String, String> =
        TimerPanelModel.clock(ui.sessionSeconds) to TimerPanelModel.clock(ui.leftSeconds)

    /** [seconds] as spoken parts, largest first, zero parts dropped: 850 is 14 minutes 10 seconds; 0 is 0 seconds. */
    fun spokenParts(seconds: Int): List<Pair<SpanUnit, Int>> {
        val t = seconds.coerceAtLeast(0)
        val parts = listOf(SpanUnit.HOURS to t / 3600, SpanUnit.MINUTES to (t % 3600) / 60, SpanUnit.SECONDS to t % 60)
            .filter { it.second > 0 }
        return parts.ifEmpty { listOf(SpanUnit.SECONDS to 0) }
    }

    /** Time left as spoken: whole minutes, rounded up so it never says less than is left; seconds only under a minute. */
    fun spokenLeftParts(seconds: Int): List<Pair<SpanUnit, Int>> {
        val t = seconds.coerceAtLeast(0)
        return if (t < 60) spokenParts(t) else spokenParts((t + 59) / 60 * 60)
    }

    private fun seconds(ms: Long) = (ms.coerceAtLeast(0) / 1000).toInt()
}
