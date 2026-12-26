package com.elasticninja.trainer.ui.home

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

    fun build(programme: Programme, day: Day, mode: Mode, overrides: Map<String, TimingOverride>): DayRunRequest? {
        val items = positions(day).mapNotNull { TimerStarts.build(programme, day, it, mode, overrides) }
        if (items.isEmpty()) return null
        val tips = items.map { r ->
            programme.exercises[day.items[r.position].exerciseKey]?.how(mode)?.cue?.takeIf { it.isNotBlank() }
        }
        return DayRunRequest(day.title, programme.id, day.index, items, tips)
    }

    /** The overall line as plain values: "Exercise 2 of 6", whole-run elapsed and the estimate left, in seconds. */
    data class Overall(val number: Int, val count: Int, val elapsedSeconds: Int, val leftSeconds: Int, val ticked: Int)

    fun overall(c: ChainInfo): Overall = Overall(
        number = (c.index + 1).coerceAtMost(c.count),
        count = c.count,
        elapsedSeconds = (c.elapsedMs.coerceAtLeast(0) / 1000).toInt(),
        // Rounded up, so "0:00 left" only shows at the end.
        leftSeconds = ((c.leftMs.coerceAtLeast(0) + 999) / 1000).toInt(),
        ticked = c.finishedPositions.size,
    )
}
