package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.CompletedRun
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Stores what the timer service finished (TimerHub's pending runs and rest choices) under the selected programme,
 * acknowledging each only once it is saved. Failed saves are retried with backoff ([FIRST_RETRY_MS] doubling to
 * [MAX_RETRY_MS]) until everything pending is saved. Ticking the matching day item is left to the v2 UI.
 * Limitation: a run is filed under the programme selected when it is SAVED, not when it started (normally the
 * same; carrying the programme id in CompletedRun is a follow-up, ET-50).
 */
class TimerResults(
    private val repository: TrainerRepository,
    private val selectedProgrammeId: suspend () -> String,
) {
    /** The run id becomes the result id, so a retried save replaces rather than duplicates. */
    suspend fun persist(run: CompletedRun): Boolean {
        val r = run.result
        return repository.recordResult(
            SessionResult(
                id = run.runId,
                programmeId = selectedProgrammeId(),
                sessionId = r.groupId ?: r.exerciseId ?: TIMER_SESSION,
                startedAtEpochMs = run.startedAtEpochMs,
                finishedAtEpochMs = run.finishedAtEpochMs,
                activeSeconds = r.activeSeconds,
                completed = r.completed,
                exercises = r.exercises,
            ),
        )
    }

    /** Saves a rest choice as the per-programme override; true once durable. */
    suspend fun persistRest(exerciseId: String, restSeconds: Int): Boolean =
        repository.saveOverride(selectedProgrammeId(), exerciseId, TimingOverride(restSeconds = restSeconds))

    fun collect(
        scope: CoroutineScope,
        runs: StateFlow<List<CompletedRun>>,
        acknowledge: (String) -> Unit,
        rests: StateFlow<Map<String, Int>>,
        acknowledgeRest: (String, Int) -> Unit,
    ) {
        // collectLatest: an acknowledgement (or a new run) restarts the pass with the current pending list.
        scope.launch {
            runs.collectLatest { list ->
                retrying { list.fold(true) { ok, run -> (persist(run).also { if (it) acknowledge(run.runId) }) && ok } }
            }
        }
        scope.launch {
            rests.collectLatest { map ->
                retrying { map.entries.fold(true) { ok, (id, s) -> (persistRest(id, s).also { if (it) acknowledgeRest(id, s) }) && ok } }
            }
        }
    }

    /** Runs [pass] until it reports everything saved, waiting longer after each failure. */
    private suspend fun retrying(pass: suspend () -> Boolean) {
        var wait = FIRST_RETRY_MS
        while (!pass()) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    companion object {
        const val TIMER_SESSION = "timer"
        const val FIRST_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 60_000L
    }
}
