package com.elasticninja.trainer.ui.home

import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.AppContainer
import com.elasticninja.trainer.data.CatalogSource
import com.elasticninja.trainer.data.ImportResult
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.ProgrammeStore
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.SafetyCopy
import com.elasticninja.trainer.domain.safety.SafetyCopySource
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.ExerciseText
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import com.elasticninja.trainer.model.v2.how
import com.elasticninja.trainer.domain.progress.TestScores
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.TimerHub
import com.elasticninja.trainer.timer.TimerState
import com.elasticninja.trainer.ui.components.TimerItemRef
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A progress load: the progress; [Unreadable] when the file exists but can't be read (it is kept, saves are refused);
 * or [SetAside] when the store gave up on it, moved it aside and started a new record.
 */
sealed interface LoadResult {
    data class Ok(val progress: ProgrammeProgress) : LoadResult
    data object Unreadable : LoadResult
    data class SetAside(val progress: ProgrammeProgress) : LoadResult
}

/** What the home screen reads and writes; [ContainerHomeSource] in the app, a fake in tests and the debug preview. */
interface HomeSource : SettingsSource {
    /** The selected programme when it is the v2 designer programme, else null (the v1 plan is selected). */
    suspend fun selectedDesigner(): LoadedProgramme?
    suspend fun load(programme: Programme): LoadResult
    /** True once durably saved. */
    suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean
    /** Pain advice copy and the safety panel (the generic fallback when the generated copy is missing). */
    suspend fun safetyCopy(): SafetyCopy
    /** "Clear all" (D11): every programme's progress and the v1 results. The UI has already confirmed. */
    suspend fun clearAll(): Boolean
    val writeError: StateFlow<WriteError?>
    /** Saved rep pace and rest choices (keyed programme:exercise), for rep timers. */
    suspend fun timingOverrides(): Map<String, TimingOverride> = emptyMap()
    /** Whether the lock-screen timer notice was already offered (kept in user.json). */
    suspend fun timerNoticeAsked(): Boolean = true
    suspend fun markTimerNoticeAsked(): Boolean = true
    /** False for the debug preview: its timer runs and pace/rest edits must not reach real storage. */
    val recordsTimerRuns: Boolean get() = true
}

/** Production source: the catalog's selection, [com.elasticninja.trainer.data.ProgrammeStore] and the copy asset. */
class ContainerHomeSource(private val container: AppContainer, context: Context) : HomeSource {
    private val app = context.applicationContext

    override suspend fun selectedDesigner(): LoadedProgramme? {
        val entry = container.catalog().entry(container.selectedProgrammeId())
        return (entry?.source as? CatalogSource.Designer)?.loaded
    }
    override suspend fun load(programme: Programme): LoadResult {
        val out = container.programmeStore.loadOutcome(programme)
        return when (out.status) {
            ProgrammeStore.LoadStatus.OK -> LoadResult.Ok(out.progress)
            ProgrammeStore.LoadStatus.UNREADABLE -> LoadResult.Unreadable
            ProgrammeStore.LoadStatus.SET_ASIDE -> LoadResult.SetAside(out.progress)
        }
    }
    override suspend fun clearAll() = container.clearAllProgress(confirm = true)
    override suspend fun save(programme: Programme, progress: ProgrammeProgress) = container.programmeStore.save(programme, progress)
    override suspend fun safetyCopy(): SafetyCopy = withContext(Dispatchers.IO) {
        SafetyCopySource(SafetyCopySource.assetReader(app.assets), SafetyPanel.fallback(app.resources)).load()
    }
    override val writeError: StateFlow<WriteError?> get() = container.programmeStore.writeError
    override suspend fun timingOverrides(): Map<String, TimingOverride> =
        container.repository.data.filterNotNull().first().user.overrides
    override suspend fun timerNoticeAsked(): Boolean = container.repository.data.filterNotNull().first().user.timerNoticeAsked
    override suspend fun markTimerNoticeAsked(): Boolean = container.repository.markTimerNoticeAsked()

    override val settings: Flow<UserSettings> get() =
        container.repository.data.filterNotNull().map { UserSettings(it.user.name, it.user.keepScreenOn) }.distinctUntilChanged()
    override suspend fun setName(name: String) = container.repository.setName(name)
    override suspend fun setKeepScreenOn(on: Boolean) = container.repository.setKeepScreenOn(on)
    override suspend fun programmes(): List<ProgrammeChoice> = ProgrammeChoice.from(container.catalog(), container.selectedProgrammeId())
    override suspend fun selectProgramme(id: String, cautionConfirmed: Boolean): Boolean {
        return ProgrammeSwitch.canSave(container.catalog().entry(id), cautionConfirmed) && container.programmeStore.select(id)
    }
    override suspend fun importBundle(json: String): ImportResult = container.repository.importBundle(json)
}

sealed interface HomeState {
    data object Loading : HomeState
    /** The selected programme is the v1 plan; the app shows the old progress screen instead. */
    data object NotDesigner : HomeState
    /** A designer programme with no days (a broken asset); nothing to show. */
    data object Empty : HomeState
    /** The progress file can't be read right now. It is kept; editing is off until Try again reads it. */
    data object Unreadable : HomeState
    data class Ready(val ui: HomeUi) : HomeState
}

data class WeekTab(val index: Int, val number: Int, val name: String, val selected: Boolean, val done: Boolean)

/** [number] is 1-based within the week; [date] is null without a start date. */
data class DayTab(val day: Day, val number: Int, val selected: Boolean, val done: Boolean, val date: LocalDate?, val isToday: Boolean)

data class ItemRow(val position: Int, val item: Item, val exercise: Exercise?, val text: ExerciseText?, val ticked: Boolean, val timed: Boolean)

/**
 * Immutable home screen state, derived once per instance from the programme, progress and selected day.
 * [unsaved] is set while the latest change has not been saved (a write failed).
 */
data class HomeUi(
    val loaded: LoadedProgramme,
    val progress: ProgrammeProgress,
    val selectedDay: Day,
    val today: LocalDate,
    val safety: SafetyCopy,
    val unsaved: Boolean = false,
    /** Bumped on each failed save, so the same failure twice shows twice. */
    val failures: Int = 0,
    /** Bumped when a reload dropped a change made on progress that turned out to differ from the file. */
    val dropped: Int = 0,
    /** The saved file couldn't be read and was set aside; this is a new record. Shown until the next load. */
    val setAside: Boolean = false,
) {
    val programme: Programme get() = loaded.programme
    val state: ProgressState get() = progress.state
    val mode: Mode get() = progress.mode
    val weekIndex: Int = programme.weeks.indexOfFirst { w -> w.days.any { it.index == selectedDay.index } }.coerceAtLeast(0)
    val week: Week = programme.weeks[weekIndex]
    val dayNumber: Int = week.days.indexOfFirst { it.index == selectedDay.index } + 1
    val completed: Int = DayProgress.completedCount(programme, state)
    val total: Int = DayProgress.totalDays(programme)
    val readyToRideFrom: LocalDate? = DayProgress.readyToRideFrom(programme, state)
    val selectedDate: LocalDate? = DayProgress.dateOf(state, selectedDay)
    val selectedIsToday: Boolean = selectedDate == today
    val dayDone: Boolean = DayProgress.isDayDone(state, selectedDay)
    val weeks: List<WeekTab> = programme.weeks.mapIndexed { i, w ->
        WeekTab(i, i + 1, w.name, i == weekIndex, DayProgress.weekDone(w, state))
    }
    val days: List<DayTab> = week.days.mapIndexed { i, d ->
        val date = DayProgress.dateOf(state, d)
        DayTab(d, i + 1, d.index == selectedDay.index, DayProgress.isDayDone(state, d), date, date == today)
    }
    val items: List<ItemRow> = selectedDay.items.mapIndexed { i, item ->
        val ex = programme.exercises[item.exerciseKey]
        ItemRow(i, item, ex, ex?.how(mode), DayProgress.isTicked(state, selectedDay, i), item.timerPlan() != null)
    }
}

/**
 * Home of the v2 designer programme (ET-37). Each change updates [state] at once and queues the newest
 * progress for saving on [io]. Saves, reloads and [clearAll] share one lock: a reload first flushes the queued
 * change, so a tick made just before it is never lost, and the last write always holds the newest state.
 * Anything else that rewrites this programme's progress (ET-44's "Clear all") must go through [clearAll],
 * so a queued save can't write cleared progress back.
 */
class HomeViewModel(
    private val source: HomeSource,
    private val savedState: SavedStateHandle = SavedStateHandle(),
    private val today: () -> LocalDate = { LocalDate.now(ZoneId.systemDefault()) },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val timerStates: StateFlow<TimerState?> = TimerHub.state,
) : ViewModel() {
    private val _state = MutableStateFlow<HomeState>(HomeState.Loading)
    val state: StateFlow<HomeState> = _state.asStateFlow()
    private val lock = Mutex()
    /** The newest unsaved (programme, progress), or null when everything is saved. */
    private val pending = AtomicReference<Pair<Programme, ProgrammeProgress>?>(null)

    /** Settings (ET-44): the user.json preferences, live. */
    val settings: StateFlow<UserSettings> = source.settings.stateIn(viewModelScope, SharingStarted.Eagerly, UserSettings())
    /** For the timer panel (ET-42): keep the screen on while a timer runs. Default on. */
    val keepScreenOn: StateFlow<Boolean> = settings.map { it.keepScreenOn }.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    private val _programmes = MutableStateFlow<List<ProgrammeChoice>>(emptyList())
    /** The catalog with the selection marked; empty until read. */
    val programmes: StateFlow<List<ProgrammeChoice>> = _programmes.asStateFlow()
    /** Preference writes run one at a time and always write the newest value, so typing can't save out of order. */
    private val prefWrites = Mutex()
    private val latestName = AtomicReference<String?>(null)
    private val inFlight = java.util.concurrent.atomic.AtomicInteger()
    private val _busy = MutableStateFlow(false)
    /** True while a programme switch or "Clear all" runs; held here so rotation can't leave the settings stuck. */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val clears = java.util.concurrent.atomic.AtomicInteger()
    /** Bumped when "Clear all" starts, so an Undo offered before it can tell it is stale. */
    val clearGeneration: Int get() = clears.get()

    /** The item the open timer was started for; finishing ticks it, as on the page. Main thread only. */
    private var activeTimer: TimerStartRequest? = null
    /** The open whole-day run (D22) and the positions its finishes already ticked. Main thread only. */
    private var activeRun: DayRunRequest? = null
    private val runTicked = mutableSetOf<Int>()
    private val _overrides = MutableStateFlow<Map<String, TimingOverride>>(emptyMap())
    /** The saved pace and rest choices as last read, for the day run's time estimate; refreshed when a timer closes. */
    val timingOverrides: StateFlow<Map<String, TimingOverride>> = _overrides.asStateFlow()


    private val _tickedTag = MutableStateFlow<String?>(null)
    /** The tag of the timer run whose finish ticked its item, for "Done. Ticked off."; null otherwise. */
    val tickedTimerTag: StateFlow<String?> = _tickedTag.asStateFlow()

    private val _noticeAsked = MutableStateFlow(true)
    /** False until the lock-screen timer notice has been offered once; true while unknown, so it never nags. */
    val timerNoticeAsked: StateFlow<Boolean> = _noticeAsked.asStateFlow()

    init {
        reload()
        refreshProgrammes()
        viewModelScope.launch { timerStates.collect(::onTimerState) }
        viewModelScope.launch {
            _noticeAsked.value = try {
                withContext(io) { source.timerNoticeAsked() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                true
            }
        }
    }

    /** The notice was answered (or dismissed): remember it, also after process death. */
    fun markTimerNoticeAsked() {
        _noticeAsked.value = true
        viewModelScope.launch {
            try {
                if (!withContext(io) { source.markTimerNoticeAsked() }) Log.w(TAG, "notice flag not saved")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "notice flag not saved: ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Start timer on the selected day's item at [position]: builds the request (rep doses with the saved pace and
     * rest) and hands it to [launch], which starts TimerService. Nothing happens for an item without a timer.
     */
    fun startTimer(position: Int, launch: (TimerStartRequest) -> Unit) {
        val u = ui ?: return
        if (u.selectedDay.items.getOrNull(position)?.timerPlan() == null) return
        viewModelScope.launch {
            val overrides = overrides()
            val request = TimerStarts.build(u.programme, u.selectedDay, position, u.mode, overrides)
                ?.copy(record = source.recordsTimerRuns) ?: return@launch
            activeTimer = request
            activeRun = null
            launch(request)
        }
    }

    /** "Run whole day" (D22): every timed and rep item of the selected day in order, handed to [launch] as one run. */
    fun startDayRun(launch: (DayRunRequest) -> Unit) {
        val u = ui ?: return
        if (!DayRun.shows(u.selectedDay, u.dayDone)) return
        // Off while today's advice says stop, whatever the screen shows.
        if (DayRun.stopAdvice(u.state, u.selectedDay, u.safety.copy)) return
        viewModelScope.launch {
            val request = DayRun.build(u.programme, u.selectedDay, u.mode, overrides())
                ?.let { r -> r.copy(record = source.recordsTimerRuns, items = r.items.map { it.copy(record = source.recordsTimerRuns) }) }
                ?: return@launch
            activeTimer = null
            activeRun = request
            runTicked.clear()
            launch(request)
        }
    }

    /** The day index and position of the single-card run [tag], or null (another run, or none); for the pager (D25). */
    fun timerItem(tag: String): Pair<Int, Int>? = activeTimer?.takeIf { it.tag == tag }?.let { it.dayIndex to it.position }

    /** The day index of the whole-day run [tag], or null; the pager follows it only on that day (D25). */
    fun runDay(tag: String): Int? = activeRun?.takeIf { it.tag == tag }?.dayIndex

    private val _testSave = MutableStateFlow(TimerSaveState())
    /** The latest test save, so the panel shows saving/failed and the screen closes the timer once it is saved. */
    val testSave: StateFlow<TimerSaveState> = _testSave.asStateFlow()

    private suspend fun overrides(): Map<String, TimingOverride> = try {
        withContext(io) { source.timingOverrides() }.also { _overrides.value = it }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "overrides unavailable: ${e.javaClass.simpleName}")
        emptyMap()
    }

    /**
     * "Save N seconds" on a stopped count-up: the week's score and a tick on the timed item. Succeeds (in [testSave] and
     * [onDone]) only once that is durably saved, so the panel closes only then. Ignored while a save is in flight.
     */
    fun saveTimerTest(seconds: Int, onDone: (Boolean) -> Unit = {}) {
        val a = activeTimer
        val key = a?.resultKey
        val u = ui
        val day = u?.programme?.days?.firstOrNull { it.index == a?.dayIndex }
        if (a == null || key == null || u == null || u.programme.id != a.programmeId || day == null) {
            _testSave.value = TimerSaveState(a?.tag.orEmpty(), failed = true)
            onDone(false)
            return
        }
        if (_testSave.value.savingFor(a.tag)) return
        _testSave.value = TimerSaveState(a.tag, saving = true)
        edit { TestScores.recordTestScore(it, u.programme, day, key, seconds.toDouble(), a.position) }
        viewModelScope.launch {
            val ok = lock.withLock { flushAll() } && ui?.unsaved != true
            _testSave.value = TimerSaveState(a.tag, failed = !ok, savedSeconds = seconds.takeIf { ok })
            onDone(ok)
        }
    }

    /** The screen showed "Saved" and closed the timer. */
    fun consumeTestSaved() = _testSave.update { it.copy(savedSeconds = null) }

    /**
     * The day item [t] runs (a day run's current or next one), for the panel's figure (D26); null for a run this
     * view model did not start (e.g. after a process restart).
     */
    fun timerItem(t: TimerState): TimerItemRef? {
        activeRun?.takeIf { it.tag == t.tag }?.let { r ->
            val position = t.snapshot.chain?.position?.takeIf { it >= 0 } ?: return null
            return TimerItemRef(r.programmeId, r.dayIndex, position)
        }
        return activeTimer?.takeIf { it.tag == t.tag }?.let { TimerItemRef(it.programmeId, it.dayIndex, it.position) }
    }

    /** Ticks the started item when its own run (same tag) finishes, as on the page. */
    private fun onTimerState(t: TimerState?) {
        if (t == null) {
            activeTimer = null; activeRun = null
            viewModelScope.launch { overrides() }
            return
        }
        activeRun?.let { r -> if (t.tag == r.tag) { onDayRunState(r, t); return } }
        val a = activeTimer ?: return
        if (t.tag != a.tag || !t.snapshot.finished || t.snapshot.countUp) return
        val u = ui ?: return
        if (u.programme.id != a.programmeId) return
        val day = u.programme.days.firstOrNull { it.index == a.dayIndex } ?: return
        edit { DayProgress.setTick(it, day, a.position, true) }
        _tickedTag.value = a.tag
    }

    /** Ticks each exercise of the day run once it finishes; skipped ones never appear in finishedPositions. */
    private fun onDayRunState(r: DayRunRequest, t: TimerState) {
        val chain = t.snapshot.chain ?: return
        // Restart day (reset) starts the run again, so its finishes tick again.
        if (chain.elapsedMs == 0L && chain.finishedPositions.isEmpty()) runTicked.clear()
        val fresh = chain.finishedPositions.filter { it in r.positions && it !in runTicked }
        val u = ui ?: return
        if (u.programme.id != r.programmeId) return
        val day = u.programme.days.firstOrNull { it.index == r.dayIndex } ?: return
        if (fresh.isNotEmpty()) {
            runTicked += fresh
            edit { s -> fresh.fold(s) { acc, p -> DayProgress.setTick(acc, day, p, true) } }
        }
        if (t.snapshot.finished && runTicked.isNotEmpty()) _tickedTag.value = r.tag
    }

    /** Loads the selection again (e.g. after the programme changed), after saving any queued change. */
    fun reload() {
        viewModelScope.launch { lock.withLock { if (flushAll()) loadLocked() } }
    }

    /** "Try again" on the read-error screen: reads again without writing anything first. Only when unreadable. */
    fun tryAgain() {
        viewModelScope.launch {
            lock.withLock { if (_state.value == HomeState.Unreadable) loadLocked() }
        }
    }

    /** On resume: re-read after a read failure; retry a failed save by reloading (which flushes it first). */
    fun onResume() {
        when {
            _state.value == HomeState.Unreadable -> tryAgain()
            ui?.unsaved == true -> reload()
        }
    }

    /** The snackbar's Retry: saves the newest state again. */
    fun retrySave() {
        val u = ui ?: return
        pending.compareAndSet(null, u.programme to u.progress)
        launchSave()
    }

    /**
     * Clears all progress (already confirmed) under the lock: flush, clear, then load. [onDone] gets the result.
     * The caller clears focus first: a focused score cell ignores the stored value (see ScoreTable).
     */
    fun clearAll(onDone: (Boolean) -> Unit = {}) {
        clears.incrementAndGet()
        viewModelScope.launch {
            val ok = tracked { lock.withLock {
                flushAll()
                pending.set(null)
                val cleared = try {
                    withContext(io) { source.clearAll() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "clear failed: ${e.javaClass.simpleName}")
                    false
                }
                loadLocked()
                cleared
            } }
            onDone(ok)
        }
    }

    private val ui: HomeUi? get() = (_state.value as? HomeState.Ready)?.ui

    fun refreshProgrammes() {
        viewModelScope.launch {
            _programmes.value = try {
                withContext(io) { source.programmes() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "catalog failed: ${e.javaClass.simpleName}")
                _programmes.value
            }
        }
    }

    /** Saves the title name; quick typing coalesces into writes of the newest text. */
    fun setName(name: String) {
        latestName.set(name)
        viewModelScope.launch {
            prefWrites.withLock {
                val n = latestName.getAndSet(null) ?: return@withLock
                safely("name") { source.setName(n) }
            }
        }
    }

    fun setKeepScreenOn(on: Boolean) {
        viewModelScope.launch { prefWrites.withLock { safely("screen") { source.setKeepScreenOn(on) } } }
    }

    /**
     * Switches programme under the lock: saves any queued change to the current one first (and refuses if that
     * fails), saves the selection, then loads. A caution plan is refused unless [cautionConfirmed] (D21).
     */
    fun selectProgramme(choice: ProgrammeChoice, cautionConfirmed: Boolean, onDone: (Boolean) -> Unit = {}) {
        if (!ProgrammeSwitch.allowed(choice, cautionConfirmed)) { onDone(false); return }
        viewModelScope.launch {
            val ok = tracked { lock.withLock {
                if (!flushAll()) return@withLock false
                val saved = safely("select") { source.selectProgramme(choice.id, cautionConfirmed) }
                if (saved) loadLocked()
                saved
            } }
            refreshProgrammes()
            onDone(ok)
        }
    }

    /** Imports a programme file; [onDone] gets the result. The list of programmes is read again afterwards. */
    fun importBundle(json: String, onDone: (ImportResult) -> Unit) {
        viewModelScope.launch {
            val r = try {
                withContext(io) { source.importBundle(json) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "import failed: ${e.javaClass.simpleName}")
                ImportResult.Invalid(emptyList())
            }
            refreshProgrammes()
            onDone(r)
        }
    }

    private suspend fun <T> tracked(block: suspend () -> T): T {
        _busy.value = inFlight.incrementAndGet() > 0
        try { return block() } finally { _busy.value = inFlight.decrementAndGet() > 0 }
    }

    private suspend fun safely(what: String, block: suspend () -> Boolean): Boolean = try {
        withContext(io) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed: ${e.javaClass.simpleName}")
        false
    }

    fun selectDay(dayIndex: Int) = select { p, _ -> p.days.firstOrNull { it.index == dayIndex } }

    fun weekTap(weekIndex: Int) = select { p, s -> p.weeks.getOrNull(weekIndex)?.let { DayProgress.weekTap(it, s) } }

    fun toggleMode() = change { it.copy(mode = if (it.mode == Mode.HOME) Mode.GYM else Mode.HOME) }

    fun setTick(position: Int, ticked: Boolean) {
        val day = ui?.selectedDay ?: return
        edit { DayProgress.setTick(it, day, position, ticked) }
    }

    fun toggleDayDone() {
        val day = ui?.selectedDay ?: return
        edit { DayProgress.toggleDayDone(it, day) }
    }

    /** Any other progress change (weights, scores, achievements, pain, start date), for the slot components. */
    fun edit(transform: (ProgressState) -> ProgressState) = change { it.copy(state = transform(it.state)) }

    private fun select(pick: (Programme, ProgressState) -> Day?) {
        var chosen: Int? = null
        _state.update { cur ->
            val u = (cur as? HomeState.Ready)?.ui ?: return@update cur
            val day = pick(u.programme, u.state) ?: return@update cur
            chosen = day.index
            HomeState.Ready(u.copy(selectedDay = day))
        }
        chosen?.let { savedState[KEY_DAY] = it }
    }

    /** Only in the Ready state: while loading or unreadable nothing is queued. */
    private fun change(transform: (ProgrammeProgress) -> ProgrammeProgress) {
        var changed = false
        _state.update { cur ->
            changed = false
            val u = (cur as? HomeState.Ready)?.ui ?: return@update cur
            val next = transform(u.progress)
            if (next == u.progress) return@update cur
            changed = true
            // Queued in the same update, so the queue never holds an older state than the screen.
            pending.set(u.programme to next)
            HomeState.Ready(u.copy(progress = next))
        }
        if (changed) launchSave()
    }

    private fun launchSave() {
        viewModelScope.launch { lock.withLock { flush() } }
    }

    /**
     * Reads the selection and its progress. Call under [lock], after any flush. A change made while this runs
     * is kept only if it was built on exactly the progress just read; otherwise it is dropped and reported.
     */
    private suspend fun loadLocked() {
        val base = ui?.progress
        val loaded: LoadedProgramme?
        val result: LoadResult
        val safety: SafetyCopy
        try {
            loaded = withContext(io) { source.selectedDesigner() }
            if (loaded == null) { _state.value = HomeState.NotDesigner; return }
            result = withContext(io) { source.load(loaded.programme) }
            safety = withContext(io) { source.safetyCopy() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "load failed: ${e.javaClass.simpleName}")
            pending.set(null)
            _state.value = HomeState.Unreadable
            return
        }
        val progress = when (result) {
            is LoadResult.Ok -> result.progress
            is LoadResult.SetAside -> result.progress
            LoadResult.Unreadable -> {
                pending.set(null) // the store refuses saves over the kept file anyway
                _state.value = HomeState.Unreadable
                return
            }
        }
        val setAside = result is LoadResult.SetAside
        val now = today()
        val restored = savedState.get<Int>(KEY_DAY)?.let { i -> loaded.programme.days.firstOrNull { it.index == i } }
        val day = restored ?: DayProgress.openStart(loaded.programme, progress.state, now)
        _state.update { cur ->
            val curUi = (cur as? HomeState.Ready)?.ui
            val changedMeanwhile = curUi != null && pending.get() != null && curUi.programme.id == loaded.programme.id
            when {
                // Built on what was just read: keep it (the queued save writes it), with the new set-aside state.
                changedMeanwhile && base == progress -> HomeState.Ready(curUi!!.copy(setAside = setAside))
                day == null -> { pending.set(null); HomeState.Empty }
                changedMeanwhile -> {
                    pending.set(null)
                    HomeState.Ready(HomeUi(loaded, progress, day, now, safety, dropped = curUi!!.dropped + 1, setAside = setAside))
                }
                else -> HomeState.Ready(HomeUi(loaded, progress, day, now, safety, dropped = curUi?.dropped ?: 0, setAside = setAside))
            }
        }
    }

    /**
     * Saves until the queue is empty, so a change made while a save was in flight is written too before a load.
     * Call under [lock]. False when a write failed (that change stays queued).
     */
    private suspend fun flushAll(): Boolean {
        while (pending.get() != null) if (!flush()) return false
        return true
    }

    /** Saves the queued change, if any. Call under [lock]. False when the write failed (it stays queued). */
    private suspend fun flush(): Boolean {
        val snap = pending.getAndSet(null) ?: return true
        val ok = withContext(io) { source.save(snap.first, snap.second) }
        if (ok) {
            if (pending.get() == null) _state.update { cur -> (cur as? HomeState.Ready)?.let { HomeState.Ready(it.ui.copy(unsaved = false)) } ?: cur }
            return true
        }
        pending.compareAndSet(null, snap)
        Log.w(TAG, "save failed")
        _state.update { cur ->
            (cur as? HomeState.Ready)?.let { HomeState.Ready(it.ui.copy(unsaved = true, failures = it.ui.failures + 1)) } ?: cur
        }
        return false
    }

    private companion object {
        const val KEY_DAY = "home.dayIndex"
        const val TAG = "Home"
    }
}
