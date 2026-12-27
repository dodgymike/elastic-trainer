package com.elasticninja.trainer.ui.postrun

import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.v2.Routine
import com.elasticninja.trainer.ui.home.PagerCounts

enum class ItemStatus { TODO, DONE, SKIPPED }

/**
 * One visit to a post-run session (D40): each item's status by position, when it started and the timer time run
 * (pauses excluded). Pure; the view model holds it and the log stores what [result] builds.
 */
data class PostRunProgress(
    val id: String,
    val sessionKey: String,
    val status: Map<Int, ItemStatus>,
    val startedAtMs: Long? = null,
    val activeMs: Long = 0,
    /** Logs taken from finished rep timers, by position; finished timed items log their plan. */
    val runLogs: Map<Int, ExerciseLog> = emptyMap(),
) {
    fun statusOf(position: Int): ItemStatus = status[position] ?: ItemStatus.TODO

    /** Something was done, so leaving saves the session (ended early if not all of it). */
    val anyDone: Boolean get() = status.values.any { it == ItemStatus.DONE }

    fun set(position: Int, s: ItemStatus, nowMs: Long): PostRunProgress =
        copy(status = status + (position to s), startedAtMs = startedAtMs ?: nowMs.takeIf { s == ItemStatus.DONE })

    fun started(nowMs: Long): PostRunProgress = copy(startedAtMs = startedAtMs ?: nowMs)

    /** Every item done, the optional ones done or skipped. */
    fun completed(items: List<PostRunItem>): Boolean =
        items.all { statusOf(it.position) == ItemStatus.DONE || (it.item.optional && statusOf(it.position) == ItemStatus.SKIPPED) }

    /** Done, left (neither done nor skipped) and the left items' estimate ([itemMs]), to the nearest minute like the chooser. */
    fun counts(items: List<PostRunItem>, itemMs: (PostRunItem) -> Long): PagerCounts {
        val left = items.filter { statusOf(it.position) == ItemStatus.TODO }
        val ms = left.sumOf(itemMs)
        return PagerCounts(items.count { statusOf(it.position) == ItemStatus.DONE }, left.size, items.size, PostRunPlan.aboutMinutes(ms / 1000))
    }

    /** What the log keeps: programme "post-run-v1", session "full"/"short", one log per item like other results. */
    fun result(routine: Routine, items: List<PostRunItem>, nowMs: Long, runningMs: Long = 0): SessionResult {
        val logs = items.map { p ->
            if (statusOf(p.position) == ItemStatus.DONE) runLogs[p.position] ?: PostRunPlan.plannedLog(routine, p)
            else PostRunPlan.skippedLog(p)
        }
        return SessionResult(
            id = id,
            programmeId = routine.id.ifBlank { RoutineLoader.POST_RUN_ID },
            sessionId = sessionKey,
            startedAtEpochMs = startedAtMs ?: nowMs,
            finishedAtEpochMs = nowMs,
            activeSeconds = ((activeMs + runningMs) / 1000).toInt(),
            completed = completed(items),
            exercises = logs,
        )
    }
}
