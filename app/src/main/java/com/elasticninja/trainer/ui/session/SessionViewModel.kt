package com.elasticninja.trainer.ui.session

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.audio.SpeechBatch
import com.elasticninja.trainer.audio.SpeechScript
import com.elasticninja.trainer.audio.Voice
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.engine.EngineEvent
import com.elasticninja.trainer.engine.ExerciseLogs
import com.elasticninja.trainer.engine.EngineState
import com.elasticninja.trainer.engine.Phase
import com.elasticninja.trainer.engine.PlanItem
import com.elasticninja.trainer.engine.SessionEngine
import com.elasticninja.trainer.engine.SessionPlanner
import com.elasticninja.trainer.model.ExerciseKind
import com.elasticninja.trainer.model.SessionResult
import com.elasticninja.trainer.model.TimingOverride
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Everything the runner screen draws, besides the raw engine state. */
data class RunnerUi(
    val title: String,
    val engine: EngineState,
    /** 0..1 through the current rep interval (REPS work only). */
    val repFraction: Float,
    /** Pace shown on the stepper: of [pace]'s item, which may be the upcoming one during REST. */
    val repSeconds: Double,
    val pace: SessionText.PaceTarget?,
    val restSeconds: Int,
    val muted: Boolean,
    val summary: SessionText.Summary? = null,
)

/**
 * Owns the SessionEngine for one session and ticks it every [tickMs] with the injected
 * monotonic [clock]. Survives rotation (nav-entry scoped); engine events go to the [voice].
 */
class SessionViewModel(
    private val sessionId: String,
    private val repository: TrainerRepository,
    private val voice: Voice,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val tickMs: Long = 100,
) : ViewModel() {

    private val data = repository.data.value
    private val session = data?.bundle?.programme?.sessions?.firstOrNull { it.id == sessionId }
    private val plan: List<PlanItem> =
        if (data != null && session != null) SessionPlanner.plan(session, data.exercisesById, data.user.overrides)
        else emptyList()

    /** Null if the session is missing or empty. */
    private val engine: SessionEngine? = if (plan.isNotEmpty()) SessionEngine(plan) else null

    private val _engineState = MutableStateFlow(engine?.state)
    val engineState: StateFlow<EngineState?> = _engineState.asStateFlow()

    /** Last persistence failure from the repository, shown as a snackbar. */
    val writeError: StateFlow<String?> = repository.writeError

    private val _ui = MutableStateFlow<RunnerUi?>(null)
    val ui: StateFlow<RunnerUi?> = _ui.asStateFlow()

    private val startedAtEpochMs = wallClock()
    private val repOverride = mutableMapOf<String, Double>()
    private val restOverride = mutableMapOf<String, Int>()
    private var lastRepAtPhaseMs = 0L
    private var summary: SessionText.Summary? = null
    private val saveLock = Mutex()
    private var saved = false

    init {
        val e = engine
        if (e != null) {
            handle(e.start(clock()))
            publish()
            viewModelScope.launch {
                while (isActive && e.state.phase != Phase.DONE) {
                    delay(tickMs)
                    // Paused: nothing to advance (resume re-bases the clock, so no catch-up burst).
                    if (e.state.paused) continue
                    handle(e.tick(clock()))
                    publish()
                }
            }
        }
    }

    val isMissing: Boolean get() = engine == null

    fun togglePause() = act { e ->
        if (e.state.paused) e.resume(clock()) else e.pause(clock())
        emptyList()
    }

    /** The app went to the background: pause, so the user resumes it on return. */
    fun pauseForBackground() {
        val e = engine ?: return
        if (e.state.phase == Phase.DONE || e.state.paused) return
        e.pause(clock())
        publish()
    }

    fun skip() = act { it.skip(clock()) }
    fun previous() = act { it.previous(clock()) }

    fun toggleMute() {
        voice.muted = !voice.muted
        publish()
    }

    fun changeRepSeconds(delta: Int) {
        val e = engine ?: return
        if (e.state.phase == Phase.DONE) return
        // During the REST before a different item, the pace applies to that upcoming item.
        val item = SessionText.paceTarget(e.state)?.item ?: return
        if (item.exercise.kind != ExerciseKind.REPS) return
        val next = SessionText.stepRep(repSecondsFor(item), delta)
        repOverride[item.exercise.id] = next
        e.setRepSeconds(next)
        persist(item.exercise.id) { it.copy(repSeconds = next) }
        publish()
    }

    fun changeRestSeconds(delta: Int) {
        val e = engine ?: return
        val item = e.state.item ?: return
        val next = SessionText.stepRest(restSecondsFor(item), delta)
        restOverride[item.exercise.id] = next
        e.setRestSeconds(next)
        persist(item.exercise.id) { it.copy(restSeconds = next) }
        publish()
    }

    /** True while ending would throw away an active session (used for the confirm dialog). */
    val isRunning: Boolean get() = engine?.state?.phase?.let { it != Phase.DONE } ?: false

    /** Called from "Done": makes sure the result is written before navigating away. */
    suspend fun finish() {
        val e = engine ?: return
        if (e.state.phase == Phase.DONE) save(completed = SessionText.completed(ExerciseLogs.mergeSides(e.logs())))
    }

    /** Ending early: record a partial result only if at least one set was done. */
    suspend fun endEarly() {
        val e = engine ?: return
        if (e.state.phase == Phase.DONE) return finish()
        if (SessionText.worthRecordingEarly(e.logs())) save(completed = false)
    }

    override fun onCleared() {
        voice.shutdown()
    }

    private fun act(block: (SessionEngine) -> List<EngineEvent>) {
        val e = engine ?: return
        if (e.state.phase == Phase.DONE) return
        handle(block(e))
        publish()
    }

    private fun handle(events: List<EngineEvent>) {
        val e = engine ?: return
        for (event in events) {
            when (event) {
                is EngineEvent.Rep -> lastRepAtPhaseMs = e.state.phaseElapsedMs
                is EngineEvent.PhaseStarted -> lastRepAtPhaseMs = 0L
                EngineEvent.Finished -> onFinished(e)
                is EngineEvent.Countdown -> Unit
            }
        }
        // State follows every event; speech only the latest ones, so a burst is not read out.
        for (event in SpeechBatch.latestOnly(events)) {
            SpeechScript.forEvent(event)?.let { voice.speak(it.text, it.flush) }
        }
    }

    private fun onFinished(e: SessionEngine) {
        summary = SessionText.summary(ExerciseLogs.mergeSides(e.logs()), e.state.sessionElapsedMs, ExerciseLogs.exerciseCount(plan))
        // Save as soon as the session ends, so the result survives even if "Done" is never tapped.
        viewModelScope.launch { save(completed = SessionText.completed(ExerciseLogs.mergeSides(e.logs()))) }
    }

    private suspend fun save(completed: Boolean) {
        val e = engine ?: return
        val d = data ?: return
        saveLock.withLock {
            if (saved) return
            val result = SessionResult(
                id = UUID.randomUUID().toString(),
                programmeId = d.bundle.programme.id,
                sessionId = sessionId,
                startedAtEpochMs = startedAtEpochMs,
                finishedAtEpochMs = wallClock(),
                activeSeconds = (e.state.sessionElapsedMs / 1000).toInt(),
                completed = completed,
                exercises = ExerciseLogs.mergeSides(e.logs()),
            )
            try {
                // Only a durable write counts: on failure "Done" retries (writeError shows why).
                saved = withContext(NonCancellable) { repository.recordResult(result) }
            } catch (t: Exception) {
                Log.e(TAG, "Could not save the session result", t)
            }
        }
    }

    private fun persist(exerciseId: String, change: (TimingOverride) -> TimingOverride) {
        val current = repository.data.value?.user?.overrides?.get(exerciseId) ?: TimingOverride()
        val updated = change(current).let {
            it.copy(repSeconds = repOverride[exerciseId] ?: it.repSeconds, restSeconds = restOverride[exerciseId] ?: it.restSeconds)
        }
        viewModelScope.launch {
            runCatching { withContext(NonCancellable) { repository.saveOverride(exerciseId, updated) } }
                .onFailure { Log.e(TAG, "Could not save timing", it) }
        }
    }

    private fun repSecondsFor(item: PlanItem) = repOverride[item.exercise.id] ?: item.repSeconds
    private fun restSecondsFor(item: PlanItem) = restOverride[item.exercise.id] ?: item.restSeconds

    private fun publish() {
        val e = engine ?: return
        val s = e.state
        _engineState.value = s
        if (s.phase == Phase.DONE && summary == null) {
            summary = SessionText.summary(ExerciseLogs.mergeSides(e.logs()), s.sessionElapsedMs, ExerciseLogs.exerciseCount(plan))
        }
        val item = s.item
        val repSeconds = item?.let(::repSecondsFor) ?: 0.0
        val fraction = if (s.phase == Phase.WORK && item?.exercise?.kind == ExerciseKind.REPS && repSeconds > 0) {
            if (s.currentRep >= s.targetReps) 1f
            else ((s.phaseElapsedMs - lastRepAtPhaseMs) / (repSeconds * 1000)).toFloat().coerceIn(0f, 1f)
        } else 0f
        val pace = SessionText.paceTarget(s)
        _ui.value = RunnerUi(
            title = session?.title.orEmpty(),
            engine = s,
            repFraction = fraction,
            repSeconds = pace?.item?.let(::repSecondsFor) ?: 0.0,
            pace = pace,
            restSeconds = item?.let(::restSecondsFor) ?: 0,
            muted = voice.muted,
            summary = summary,
        )
    }

    private companion object { const val TAG = "SessionViewModel" }
}
