package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.CompletedRun
import com.elasticninja.trainer.timer.OverrideTarget
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Stores what the timer service finished (TimerHub's pending runs and rest choices) under the selected programme,
 * acknowledging each only once it is saved. Failed saves are retried with backoff ([FIRST_RETRY_MS] doubling to
 * [MAX_RETRY_MS]) until everything pending is saved. Ticking the matching day item is left to the v2 UI.
 * A run is filed under the programme it started in (CompletedRun.programmeId, D14); if that is unknown or no
 * longer in the catalog, under the current selection.
 * A pass that throws counts as failed; only the exception type goes to [log].
 */
class TimerResults(
    private val repository: TrainerRepository,
    private val log: (String) -> Unit = {},
    private val knownProgramme: suspend (String) -> Boolean = { true },
    private val selectedProgrammeId: suspend () -> String,
) {
    /** Held by each save and by [clearing], so no run saved before a clear can land after it. */
    private val saving = Mutex()
    @Volatile private var clearedAtMs = Long.MIN_VALUE

    /**
     * Runs [clear] (Clear all) with saving paused; afterwards runs that finished before [nowMs] are acknowledged
     * without being saved (ET-52).
     */
    suspend fun <T> clearing(nowMs: Long, clear: suspend () -> T): T = saving.withLock {
        clearedAtMs = maxOf(clearedAtMs, nowMs)
        clear()
    }

    /**
     * The run id becomes the result id, so a retried save replaces rather than duplicates. The programme id is
     * resolved before taking the lock, so a clear never waits on it.
     */
    suspend fun persist(run: CompletedRun): Boolean {
        val programmeId = resolve(run.programmeId, "Timer run programme unknown; filed under the selection")
        return saving.withLock { save(run, programmeId) }
    }

    /** [wanted] when it is still catalogued, else the selection (logged without the id). */
    private suspend fun resolve(wanted: String, unknown: String): String =
        if (wanted.isNotEmpty() && knownProgramme(wanted)) {
            wanted
        } else {
            if (wanted.isNotEmpty()) log(unknown)
            selectedProgrammeId()
        }

    private suspend fun save(run: CompletedRun, programmeId: String): Boolean {
        if (run.finishedAtEpochMs < clearedAtMs) return true
        val r = run.result
        return repository.recordResult(
            SessionResult(
                id = run.runId,
                programmeId = programmeId,
                sessionId = r.groupId ?: r.exerciseId ?: TIMER_SESSION,
                startedAtEpochMs = run.startedAtEpochMs,
                finishedAtEpochMs = run.finishedAtEpochMs,
                activeSeconds = r.activeSeconds,
                completed = r.completed,
                exercises = r.exercises,
            ),
        )
    }

    /** Saves a rest choice as the override of the run's programme ([programmeId], else the selection); true once durable. */
    suspend fun persistRest(exerciseId: String, restSeconds: Int, programmeId: String = ""): Boolean =
        repository.saveOverride(resolve(programmeId, OVERRIDE_UNKNOWN), exerciseId, TimingOverride(restSeconds = restSeconds))

    /** Saves a rep-pace choice the same way; true once durable. */
    suspend fun persistPace(exerciseId: String, repSeconds: Double, programmeId: String = ""): Boolean =
        repository.saveOverride(resolve(programmeId, OVERRIDE_UNKNOWN), exerciseId, TimingOverride(repSeconds = repSeconds))

    fun collect(
        scope: CoroutineScope,
        runs: StateFlow<List<CompletedRun>>,
        acknowledge: (String) -> Unit,
        rests: StateFlow<Map<OverrideTarget, Int>>,
        acknowledgeRest: (OverrideTarget, Int) -> Unit,
        paces: StateFlow<Map<OverrideTarget, Double>>? = null,
        acknowledgePace: (OverrideTarget, Double) -> Unit = { _, _ -> },
    ) {
        // collectLatest: an acknowledgement (or a new run) restarts the pass with the current pending list.
        scope.launch {
            runs.collectLatest { list ->
                retrying { list.fold(true) { ok, run -> (persist(run).also { if (it) acknowledge(run.runId) }) && ok } }
            }
        }
        scope.launch {
            rests.collectLatest { map ->
                retrying { map.entries.fold(true) { ok, (t, s) -> (persistRest(t.exerciseId, s, t.programmeId).also { if (it) acknowledgeRest(t, s) }) && ok } }
            }
        }
        if (paces != null) scope.launch {
            paces.collectLatest { map ->
                retrying { map.entries.fold(true) { ok, (t, s) -> (persistPace(t.exerciseId, s, t.programmeId).also { if (it) acknowledgePace(t, s) }) && ok } }
            }
        }
    }

    /** Runs [pass] until it reports everything saved, waiting longer after each failure (or exception). */
    private suspend fun retrying(pass: suspend () -> Boolean) {
        var wait = FIRST_RETRY_MS
        while (!guarded(pass)) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    private suspend fun guarded(pass: suspend () -> Boolean): Boolean = try {
        pass()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("Timer save pass failed: ${e.javaClass.simpleName}")
        false
    }

    companion object {
        const val TIMER_SESSION = "timer"
        private const val OVERRIDE_UNKNOWN = "Timer choice programme unknown; saved under the selection"
        const val FIRST_RETRY_MS = 5_000L
        const val MAX_RETRY_MS = 60_000L
    }
}
