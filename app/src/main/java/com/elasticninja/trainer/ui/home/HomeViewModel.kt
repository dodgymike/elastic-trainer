package com.elasticninja.trainer.ui.home

import android.content.Context
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.AppContainer
import com.elasticninja.trainer.data.CatalogSource
import com.elasticninja.trainer.data.ProgrammeProgress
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
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the home screen reads and writes; [ContainerHomeSource] in the app, a fake in tests and the debug preview. */
interface HomeSource {
    /** The selected programme when it is the v2 designer programme, else null (the v1 plan is selected). */
    suspend fun selectedDesigner(): LoadedProgramme?
    suspend fun load(programme: Programme): ProgrammeProgress
    /** True once durably saved. */
    suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean
    /** Pain advice copy and the safety panel (the generic fallback when the generated copy is missing). */
    suspend fun safetyCopy(): SafetyCopy
    val writeError: StateFlow<WriteError?>
}

/** Production source: the catalog's selection, [com.elasticninja.trainer.data.ProgrammeStore] and the copy asset. */
class ContainerHomeSource(private val container: AppContainer, context: Context) : HomeSource {
    private val app = context.applicationContext

    override suspend fun selectedDesigner(): LoadedProgramme? {
        val entry = container.catalog().entry(container.selectedProgrammeId())
        return (entry?.source as? CatalogSource.Designer)?.loaded
    }
    override suspend fun load(programme: Programme) = container.programmeStore.load(programme)
    override suspend fun save(programme: Programme, progress: ProgrammeProgress) = container.programmeStore.save(programme, progress)
    override suspend fun safetyCopy(): SafetyCopy = withContext(Dispatchers.IO) {
        SafetyCopySource(SafetyCopySource.assetReader(app.assets), SafetyPanel.fallback(app.resources)).load()
    }
    override val writeError: StateFlow<WriteError?> get() = container.programmeStore.writeError
}

sealed interface HomeState {
    data object Loading : HomeState
    /** The selected programme is the v1 plan; the app shows the old progress screen instead. */
    data object NotDesigner : HomeState
    /** A designer programme with no days (a broken asset); nothing to show. */
    data object Empty : HomeState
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
 * progress for saving on [io]. Saves and reloads share one lock: a reload first flushes the queued change,
 * so a tick made just before it is never lost, and the last write always holds the newest state.
 */
class HomeViewModel(
    private val source: HomeSource,
    private val savedState: SavedStateHandle = SavedStateHandle(),
    private val today: () -> LocalDate = { LocalDate.now(ZoneId.systemDefault()) },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow<HomeState>(HomeState.Loading)
    val state: StateFlow<HomeState> = _state.asStateFlow()
    private val lock = Mutex()
    /** The newest unsaved (programme, progress), or null when everything is saved. */
    private val pending = AtomicReference<Pair<Programme, ProgrammeProgress>?>(null)

    init { reload() }

    /** Loads the selection again (e.g. after the programme changed), after saving any queued change. */
    fun reload() {
        viewModelScope.launch {
            lock.withLock {
                if (!flush()) return@withLock
                val loaded = withContext(io) { source.selectedDesigner() }
                if (loaded == null) { _state.value = HomeState.NotDesigner; return@withLock }
                val progress = withContext(io) { source.load(loaded.programme) }
                val safety = withContext(io) { source.safetyCopy() }
                val now = today()
                val restored = savedState.get<Int>(KEY_DAY)?.let { i -> loaded.programme.days.firstOrNull { it.index == i } }
                val day = restored ?: DayProgress.openStart(loaded.programme, progress.state, now)
                _state.update { cur ->
                    val keep = cur is HomeState.Ready && pending.get() != null && cur.ui.programme.id == loaded.programme.id
                    when {
                        keep -> cur // a change arrived while loading: it is newer than the file
                        day == null -> HomeState.Empty
                        else -> HomeState.Ready(HomeUi(loaded, progress, day, now, safety))
                    }
                }
            }
        }
    }

    /** On resume: a failed save is retried by reloading (which flushes it first). */
    fun onResume() { if (ui?.unsaved == true) reload() }

    /** The snackbar's Retry: saves the newest state again. */
    fun retrySave() {
        val u = ui ?: return
        pending.compareAndSet(null, u.programme to u.progress)
        launchSave()
    }

    private val ui: HomeUi? get() = (_state.value as? HomeState.Ready)?.ui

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

    private fun change(transform: (ProgrammeProgress) -> ProgrammeProgress) {
        var snapshot: Pair<Programme, ProgrammeProgress>? = null
        _state.update { cur ->
            val u = (cur as? HomeState.Ready)?.ui ?: return@update cur
            val next = transform(u.progress)
            if (next == u.progress) return@update cur
            snapshot = u.programme to next
            HomeState.Ready(u.copy(progress = next))
        }
        val snap = snapshot ?: return
        pending.set(snap)
        launchSave()
    }

    private fun launchSave() {
        viewModelScope.launch { lock.withLock { flush() } }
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
        // The store's message is generic (no user data); details stay in Logcat.
        Log.w(TAG, "save failed: ${source.writeError.value?.message}")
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
