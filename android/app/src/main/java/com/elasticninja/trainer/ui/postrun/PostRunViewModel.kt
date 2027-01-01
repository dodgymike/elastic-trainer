package com.elasticninja.trainer.ui.postrun

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.data.routine.LoadedRoutine
import com.elasticninja.trainer.data.routine.RoutineLog
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerState
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a Start hands TimerService: always with record off, so the run never files under a programme (D40). */
data class PostRunTimer(val title: String, val core: TimerCore, val tag: String)

enum class SaveStatus { IDLE, SAVING, SAVED, FAILED }

/**
 * One post-run session on screen (D40): item statuses, the open timer this screen started, and saving the session to
 * [log]. Each change is saved as it happens under the session's id (the log replaces by id), so process death keeps
 * an "ended early" record; [state] keeps the id and statuses, so a restored screen carries on with the same record.
 * Finishing a timer marks its item done; nothing here touches programme progress. [nowMs] is wall time. [onFinal]
 * gets the record's id once it is final: saved with every item done (finished), or left with a saved record
 * ([reset]); at most once per visit, never for a partial save as it goes (D44).
 */
class PostRunViewModel(
    val loaded: LoadedRoutine,
    val sessionKey: String,
    private val log: RoutineLog,
    private val nowMs: () -> Long,
    timerStates: StateFlow<TimerState?>,
    private val state: SavedStateHandle = SavedStateHandle(),
    id: String = UUID.randomUUID().toString(),
    private val onFinal: (String) -> Unit = {},
    /** The record's first save in this visit (its upload eligibility is fixed then, D44). */
    private val onFirstSave: (String) -> Unit = {},
) : ViewModel() {
    val routine = loaded.routine
    val items: List<PostRunItem> = PostRunPlan.items(routine, sessionKey)

    private val _progress = MutableStateFlow(restore() ?: PostRunProgress(id, sessionKey, emptyMap()).also(::remember))
    val progress: StateFlow<PostRunProgress> = _progress.asStateFlow()
    private val _save = MutableStateFlow(SaveStatus.IDLE)
    val save: StateFlow<SaveStatus> = _save.asStateFlow()
    /** Saves run one at a time, in order, so an older state never lands after a newer one. */
    private val saving = Mutex()

    /**
     * This screen's open timer. [seen] turns true once TimerHub has published [tag]: until then a state of the timer
     * it replaced (or a null from its closing) is ignored. [carriedMs] keeps time run before a Restart or Again.
     */
    private class Active(val tag: String, val core: TimerCore, val positions: List<Int>, val single: Boolean) {
        var seen = false
        var elapsedMs = 0L
        var carriedMs = 0L
        val totalMs get() = carriedMs + elapsedMs
    }
    private var active: Active? = null

    private val _activeTag = MutableStateFlow<String?>(null)
    /** The tag of the open timer this screen started, or null. */
    val activeTag: StateFlow<String?> = _activeTag.asStateFlow()
    /** Positions per open run tag, for the panel's figure and the pager. */
    fun runPositions(tag: String): List<Int>? = active?.takeIf { it.tag == tag }?.positions
    fun isSingle(tag: String): Boolean = active?.takeIf { it.tag == tag }?.single == true

    init {
        viewModelScope.launch { timerStates.collect(::onTimer) }
    }

    /** A card's Start timer / Count reps. */
    fun startItem(position: Int): PostRunTimer? {
        val p = items.firstOrNull { it.position == position } ?: return null
        return begin(PostRunPlan.core(routine, p), listOf(position), single = true, title = p.name)
    }

    /** "Run the whole routine": every item not done or skipped, in order. Null when none is left. */
    fun startAll(): PostRunTimer? {
        val left = items.filter { _progress.value.statusOf(it.position) == ItemStatus.TODO }
        if (left.isEmpty()) return null
        return begin(PostRunPlan.chain(routine, left), left.map { it.position }, single = false, title = routine.title)
    }

    private fun begin(core: TimerCore, positions: List<Int>, single: Boolean, title: String): PostRunTimer {
        foldActive()
        val tag = UUID.randomUUID().toString()
        active = Active(tag, core, positions, single)
        _activeTag.value = tag
        update { it.started(nowMs()) }
        return PostRunTimer(title, core, tag)
    }

    /** The tick box: done or not done by hand. */
    fun setDone(position: Int, done: Boolean) = change(position, if (done) ItemStatus.DONE else ItemStatus.TODO)

    /** An optional item (the walk) skipped, or brought back. */
    fun setSkipped(position: Int, skipped: Boolean) {
        if (items.firstOrNull { it.position == position }?.item?.optional != true) return
        change(position, if (skipped) ItemStatus.SKIPPED else ItemStatus.TODO)
    }

    private fun change(position: Int, s: ItemStatus) {
        if (_progress.value.statusOf(position) == s) return
        update { it.set(position, s, nowMs()) }
        saveInBackground()
    }

    /** Follows this screen's timer: a finished single run or whole-run exercise marks its item done. */
    internal fun onTimer(t: TimerState?) {
        val a = active ?: return
        if (t == null || t.tag != a.tag) {
            // Closed (or replaced by another screen's timer), but only once ours was seen: before that this is the
            // timer it replaced, still closing.
            if (a.seen) foldActive()
            return
        }
        a.seen = true
        val s = t.snapshot
        val elapsed = (s.chain?.elapsedMs ?: s.elapsedMs).coerceAtLeast(0)
        // Restart (or Again after the end) starts the clock from zero: keep what ran before.
        if (elapsed < a.elapsedMs) a.carriedMs += a.elapsedMs
        a.elapsedMs = elapsed
        drainResults(a)
        val done = when {
            s.chain != null -> s.chain.finishedPositions
            s.finished && !s.countUp -> a.positions
            else -> emptyList()
        }
        done.filter { _progress.value.statusOf(it) != ItemStatus.DONE }.forEach { change(it, ItemStatus.DONE) }
    }

    /** Rep timers hand over their logs once finished; keyed by the item's group id. */
    private fun drainResults(a: Active) {
        while (true) {
            val r = a.core.takeResult() ?: break
            val position = items.firstOrNull { it.groupId == r.groupId }?.position ?: continue
            val log = r.exercises.singleOrNull() ?: continue
            _progress.update { it.copy(runLogs = it.runLogs + (position to log)) }
        }
    }

    private fun foldActive() {
        val a = active ?: return
        drainResults(a)
        active = null
        _activeTag.value = null
        if (a.totalMs > 0) {
            update { it.copy(activeMs = it.activeMs + a.totalMs) }
            saveInBackground()
        }
    }

    /** After leaving: a saved record is final ([onFinal]); the next visit starts a fresh session with a new id. */
    fun reset() {
        if (state.get<Boolean>(KEY_SAVED) == true && state.get<Boolean>(KEY_FINAL) != true) onFinal(_progress.value.id)
        state[KEY_FINAL] = false
        state[KEY_STARTED_SENT] = false
        active = null
        _activeTag.value = null
        update { PostRunProgress(UUID.randomUUID().toString(), sessionKey, emptyMap()) }
        state[KEY_SAVED] = false
        _save.value = SaveStatus.IDLE
    }

    /** Saves the session now (Finish, or leaving). [onDone] gets true once the log has it (or there is nothing to keep). */
    fun saveNow(onDone: (Boolean) -> Unit = {}) {
        _save.value = SaveStatus.SAVING
        viewModelScope.launch {
            val ok = persist()
            _save.value = if (ok) SaveStatus.SAVED else SaveStatus.FAILED
            onDone(ok)
        }
    }

    /** Returns once every save started so far has finished (tests). */
    internal suspend fun awaitSaves() = saving.withLock { }

    private fun saveInBackground() {
        viewModelScope.launch { persist() }
    }

    /**
     * Writes the session as it is now under its id. With nothing done it keeps nothing: an earlier save of this
     * session (everything unticked since) is removed. True once the log matches.
     */
    private suspend fun persist(): Boolean = saving.withLock {
        val p = _progress.value
        val saved = state.get<Boolean>(KEY_SAVED) == true
        try {
            when {
                p.anyDone -> log.record(p.result(routine, items, nowMs(), runningMs = active?.totalMs ?: 0))
                    .also {
                        if (it) {
                            if (state.get<Boolean>(KEY_STARTED_SENT) != true) { state[KEY_STARTED_SENT] = true; onFirstSave(p.id) }
                            state[KEY_SAVED] = true
                            if (p.completed(items)) finalOnce(p.id)
                        }
                    }
                saved -> log.remove(p.id).also { if (it) state[KEY_SAVED] = false }
                else -> true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /** Finished: the record is final now, so it can upload without waiting for the user to leave. */
    private fun finalOnce(id: String) {
        if (state.get<Boolean>(KEY_FINAL) == true) return
        state[KEY_FINAL] = true
        onFinal(id)
    }

    private fun update(f: (PostRunProgress) -> PostRunProgress) {
        _progress.update(f)
        remember(_progress.value)
    }

    /** Keeps what a restored screen needs to continue the same record. */
    private fun remember(p: PostRunProgress) {
        state[KEY_ID] = p.id
        state[KEY_STATUS] = items.map { p.statusOf(it.position).ordinal }.toIntArray()
        state[KEY_STARTED] = p.startedAtMs ?: -1L
        state[KEY_ACTIVE] = p.activeMs
    }

    private fun restore(): PostRunProgress? {
        val id = state.get<String>(KEY_ID) ?: return null
        val codes = state.get<IntArray>(KEY_STATUS) ?: IntArray(0)
        val status = items.mapIndexedNotNull { i, item ->
            codes.getOrNull(i)?.let { ItemStatus.entries.getOrNull(it) }?.takeIf { it != ItemStatus.TODO }?.let { item.position to it }
        }.toMap()
        return PostRunProgress(
            id, sessionKey, status, startedAtMs = state.get<Long>(KEY_STARTED)?.takeIf { it >= 0 },
            activeMs = state.get<Long>(KEY_ACTIVE) ?: 0L,
        )
    }

    companion object {
        const val KEY_ID = "postrun.id"
        const val KEY_STATUS = "postrun.status"
        const val KEY_STARTED = "postrun.started"
        const val KEY_ACTIVE = "postrun.activeMs"
        const val KEY_SAVED = "postrun.saved"
        const val KEY_FINAL = "postrun.final"
        const val KEY_STARTED_SENT = "postrun.firstSaved"
    }
}
