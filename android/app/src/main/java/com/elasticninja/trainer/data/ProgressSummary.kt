package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.model.PlannedSession
import kotlin.math.ceil
import kotlin.math.roundToInt

data class WeekProgress(val week: Int, val sessions: List<SessionProgress>)
data class SessionProgress(val session: PlannedSession, val done: Boolean, val isNext: Boolean, val estimatedMinutes: Int)

data class ProgressSummary(
    val daysToEvent: Long,
    val currentWeek: Int,          // 1-based, clamped to programme weeks
    val sessionsDone: Int,
    val sessionsTotal: Int,
    val completionPercent: Int,
    val totalActiveMinutes: Int,
    val totalReps: Int,
    val nextSession: PlannedSession?,
    val weeks: List<WeekProgress>,
) {
    companion object {
        fun from(data: AppData, todayEpochDay: Long): ProgressSummary {
            val programme = data.bundle.programme
            val user = data.user
            val mine = user.results.filter { it.programmeId == programme.id }
            val doneIds = mine.filter { it.completed }.map { it.sessionId }.toSet()
            val ordered = programme.sessions.sortedWith(compareBy({ it.week }, { it.day }))
            val next = ordered.firstOrNull { it.id !in doneIds }
            val weeks = ordered.groupBy { it.week }.toSortedMap().map { (w, list) ->
                WeekProgress(w, list.map {
                    SessionProgress(it, it.id in doneIds, it.id == next?.id, estimateMinutes(it, data))
                })
            }
            val total = ordered.size
            val done = ordered.count { it.id in doneIds }
            val week = (Math.floorDiv(todayEpochDay - user.startEpochDay, 7L) + 1)
                .coerceIn(1L, programme.weeks.toLong().coerceAtLeast(1L)).toInt()
            return ProgressSummary(
                daysToEvent = user.eventEpochDay - todayEpochDay,
                currentWeek = week,
                sessionsDone = done,
                sessionsTotal = total,
                completionPercent = if (total == 0) 0 else (done * 100.0 / total).roundToInt(),
                totalActiveMinutes = (mine.sumOf { it.activeSeconds } + 59) / 60,
                totalReps = mine.sumOf { r -> r.exercises.sumOf { it.repsCompleted } },
                nextSession = next,
                weeks = weeks,
            )
        }

        /** Same estimate the session runner shows before start (READY included), so the two always agree. */
        private fun estimateMinutes(session: PlannedSession, data: AppData): Int {
            val plan = SessionPlanner.plan(session, data.exercisesById, data.user.overrides, data.bundle.programme.id)
            return ceil(SessionEngine(plan).state.estimatedRemainingMs / 60_000.0).toInt()
        }
    }
}
