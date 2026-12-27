package com.elasticninja.trainer.ui.session

import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.audio.SpeechCues
import com.elasticninja.trainer.audio.Voice
import com.elasticninja.trainer.data.TrainerRepository
import com.elasticninja.trainer.data.WriteError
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
    /** "Exercise 2 of 5": a left/right pair counts once; during REST before it, the next one. */
    val exerciseCounter: String,
    /** 0..1 through the current rep interval (REPS work only). */
    val repFraction: Float,
    /** Pace the engine actually uses for [pace]'s item (the upcoming one during REST before it). */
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
    private val programmeId = data?.bundle?.programme?.id.orEmpty()
    private val session = data?.bundle?.programme?.sessions?.firstOrNull { it.id == sessionId }
    private val plan: List<PlanItem> =
        if (data != null && session != null) SessionPlanner.plan(session, data.exercisesById, data.user.overrides, programmeId)
        else emptyList()

    /** Null if the session is missing or empty. */
    private val engine: SessionEngine? = if (plan.isNotEmpty()) SessionEngine(plan) else null

    private val _engineState = MutableStateFlow(engine?.state)
    val engineState: StateFlow<EngineState?> = _engineState.asStateFlow()

    /** Last persistence failure from the repository, shown as a snackbar. */
    val writeError: StateFlow<WriteError?> = repository.writeError

    private val _ui = MutableStateFlow<RunnerUi?>(null)
    val ui: StateFlow<RunnerUi?> = _ui.asStateFlow()

    private val startedAtEpochMs = wallClock()
    private val cues = SpeechCues()
    // Keyed like the saved overrides (SessionPlanner.overrideKey); only used to merge both fields into one save.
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
        // The engine's own PlanItem, so a repeated exercise shows the value this index really uses.
        val next = SessionText.stepRep(item.repSeconds, delta)
        repOverride[SessionPlanner.overrideKey(programmeId, item.exercise.id)] = next
        e.setRepSeconds(next)
        persist(item.exercise.id) { it.copy(repSeconds = next) }
        publish()
    }

    fun changeRestSeconds(delta: Int) {
        val e = engine ?: return
        val item = e.state.item ?: return
        val next = SessionText.stepRest(item.restSeconds, delta)
        restOverride[SessionPlanner.overrideKey(programmeId, item.exercise.id)] = next
        e.setRestSeconds(next)
        persist(item.exercise.id) { it.copy(restSeconds = next) }
        publish()
    }

    /** True while ending would throw away an active session (used for the confirm dialog). */
    val isRunning: Boolean get() = engine?.state?.phase?.let { it != Phase.DONE } ?: false

    /** Called from "Done": true once the result is written, so the screen may navigate away. */
    suspend fun finish(): Boolean {
        val e = engine ?: return true
        if (e.state.phase != Phase.DONE) return true
        // A fully skipped session is not a result: nothing to save, like ending early.
        if (!SessionText.worthRecordingEarly(e.logs())) return true
        return save(completed = SessionText.completed(merged(e)))
    }

    /** Ending early: record a partial result only if at least one set was done. False if that save failed. */
    suspend fun endEarly(): Boolean {
        val e = engine ?: return true
        if (e.state.phase == Phase.DONE) return finish()
        return if (SessionText.worthRecordingEarly(e.logs())) save(completed = false) else true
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
        for (u in cues.utterances(events, e.state)) voice.speak(u.text, u.flush)
        // The closing line comes from the summary, so it matches the screen.
        if (EngineEvent.Finished in events) summary?.let { voice.speak(it.spoken, flush = false) }
    }

    private fun onFinished(e: SessionEngine) {
        summary = SessionText.summary(merged(e), e.state.sessionElapsedMs, ExerciseLogs.exerciseCount(plan))
        // Save as soon as the session ends, so the result survives even if "Done" is never tapped.
        viewModelScope.launch { finish() }
    }

    private fun merged(e: SessionEngine) = ExerciseLogs.mergeSides(plan, e.logs())

    /** True once the result is durably saved (now or earlier). */
    private suspend fun save(completed: Boolean): Boolean {
        val e = engine ?: return false
        if (data == null) return false
        return saveLock.withLock {
            if (saved) return@withLock true
            val result = SessionResult(
                id = UUID.randomUUID().toString(),
                programmeId = programmeId,
                sessionId = sessionId,
                startedAtEpochMs = startedAtEpochMs,
                finishedAtEpochMs = wallClock(),
                activeSeconds = (e.state.sessionElapsedMs / 1000).toInt(),
                completed = completed,
                exercises = merged(e),
            )
            try {
                // Only a durable write counts: on failure "Done" retries (writeError shows why).
                saved = withContext(NonCancellable) { repository.recordResult(result) }
            } catch (t: Exception) {
                Log.e(TAG, "Could not save the session result", t)
            }
            saved
        }
    }

    private fun persist(exerciseId: String, change: (TimingOverride) -> TimingOverride) {
        val overrides = repository.data.value?.user?.overrides.orEmpty()
        val current = SessionPlanner.override(overrides, programmeId, exerciseId) ?: TimingOverride()
        val key = SessionPlanner.overrideKey(programmeId, exerciseId)
        val updated = change(current).let {
            it.copy(repSeconds = repOverride[key] ?: it.repSeconds, restSeconds = restOverride[key] ?: it.restSeconds)
        }
        viewModelScope.launch {
            runCatching { withContext(NonCancellable) { repository.saveOverride(programmeId, exerciseId, updated) } }
                .onFailure { Log.e(TAG, "Could not save timing", it) }
        }
    }

    private fun publish() {
        val e = engine ?: return
        val s = e.state
        _engineState.value = s
        if (s.phase == Phase.DONE && summary == null) {
            summary = SessionText.summary(merged(e), s.sessionElapsedMs, ExerciseLogs.exerciseCount(plan))
        }
        val item = s.item
        val repSeconds = item?.repSeconds ?: 0.0
        val fraction = if (s.phase == Phase.WORK && item?.exercise?.kind == ExerciseKind.REPS && repSeconds > 0) {
            if (s.currentRep >= s.targetReps) 1f
            else ((s.phaseElapsedMs - lastRepAtPhaseMs) / (repSeconds * 1000)).toFloat().coerceIn(0f, 1f)
        } else 0f
        val pace = SessionText.paceTarget(s)
        _ui.value = RunnerUi(
            title = session?.title.orEmpty(),
            engine = s,
            exerciseCounter = SessionText.exerciseCounter(plan, s),
            repFraction = fraction,
            repSeconds = pace?.item?.repSeconds ?: 0.0,
            pace = pace,
            restSeconds = item?.restSeconds ?: 0,
            muted = voice.muted,
            summary = summary,
        )
    }

    private companion object { const val TAG = "SessionViewModel" }
}
