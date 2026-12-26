package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.AppData
import com.elasticninja.trainer.model.PlannedSession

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
        fun from(data: AppData, todayEpochDay: Long): ProgressSummary = TODO("ET-5")
    }
}
