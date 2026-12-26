package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.CompletedRun
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Stores what the timer service finished (TimerHub's pending runs and rest choices) under the selected programme,
 * acknowledging each only once it is saved; a failed save stays pending and is retried on the next change.
 * Ticking the matching day item is left to the v2 UI, which can map a run's groupId to a day item.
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
        scope.launch { runs.collect { list -> for (run in list) if (persist(run)) acknowledge(run.runId) } }
        scope.launch {
            rests.collect { map -> for ((id, s) in map) if (persistRest(id, s)) acknowledgeRest(id, s) }
        }
    }

    companion object { const val TIMER_SESSION = "timer" }
}
