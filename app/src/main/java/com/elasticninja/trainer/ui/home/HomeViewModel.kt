package com.elasticninja.trainer.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.elasticninja.trainer.AppContainer
import com.elasticninja.trainer.data.CatalogSource
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the home screen reads and writes; [AppContainer] in the app, a fake in tests. */
interface HomeSource {
    /** The selected programme when it is the v2 designer programme, else null (the v1 plan is selected). */
    suspend fun selectedDesigner(): LoadedProgramme?
    suspend fun load(programme: Programme): ProgrammeProgress
    /** True once durably saved. */
    suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean
    val writeError: StateFlow<WriteError?>
}

/** Production source: the catalog's selection and [com.elasticninja.trainer.data.ProgrammeStore]. */
class ContainerHomeSource(private val container: AppContainer) : HomeSource {
    override suspend fun selectedDesigner(): LoadedProgramme? {
        val entry = container.catalog().entry(container.selectedProgrammeId())
        return (entry?.source as? CatalogSource.Designer)?.loaded
    }
    override suspend fun load(programme: Programme) = container.programmeStore.load(programme)
    override suspend fun save(programme: Programme, progress: ProgrammeProgress) = container.programmeStore.save(programme, progress)
    override val writeError: StateFlow<WriteError?> get() = container.programmeStore.writeError
}

sealed interface HomeState {
    data object Loading : HomeState
    /** The selected programme is the v1 plan; the app shows the old progress screen instead. */
    data object NotDesigner : HomeState
    data class Ready(val ui: HomeUi) : HomeState
}

data class WeekTab(val index: Int, val number: Int, val name: String, val selected: Boolean, val done: Boolean)

/** [number] is 1-based within the week; [date] is null without a start date. */
data class DayTab(val day: Day, val number: Int, val selected: Boolean, val done: Boolean, val date: LocalDate?)

data class ItemRow(val position: Int, val item: Item, val exercise: Exercise?, val text: ExerciseText?, val ticked: Boolean, val timed: Boolean)

/** Immutable home screen state, derived from the programme, progress and the selected day. */
data class HomeUi(
    val loaded: LoadedProgramme,
    val progress: ProgrammeProgress,
    val selectedDay: Day,
    val today: LocalDate,
) {
    val programme: Programme get() = loaded.programme
    val state: ProgressState get() = progress.state
    val mode: Mode get() = progress.mode
    val weekIndex: Int = programme.weeks.indexOfFirst { w -> w.days.any { it.index == selectedDay.index } }.coerceAtLeast(0)
    val week: Week get() = programme.weeks[weekIndex]
    val dayNumber: Int get() = week.days.indexOfFirst { it.index == selectedDay.index } + 1
    val completed: Int get() = DayProgress.completedCount(programme, state)
    val total: Int get() = DayProgress.totalDays(programme)
    val readyToRideFrom: LocalDate? get() = DayProgress.readyToRideFrom(programme, state)
    val selectedDate: LocalDate? get() = DayProgress.dateOf(state, selectedDay)
    val dayDone: Boolean get() = DayProgress.isDayDone(state, selectedDay)
    val weeks: List<WeekTab> get() = programme.weeks.mapIndexed { i, w ->
        WeekTab(i, i + 1, w.name, i == weekIndex, DayProgress.weekDone(w, state))
    }
    val days: List<DayTab> get() = week.days.mapIndexed { i, d ->
        DayTab(d, i + 1, d.index == selectedDay.index, DayProgress.isDayDone(state, d), DayProgress.dateOf(state, d))
    }
    val items: List<ItemRow> get() = selectedDay.items.mapIndexed { i, item ->
        val ex = programme.exercises[item.exerciseKey]
        ItemRow(i, item, ex, ex?.how(mode), DayProgress.isTicked(state, selectedDay, i), item.timerPlan() != null)
    }
}

/**
 * Home of the v2 designer programme (ET-37). Each change updates [state] at once and saves the latest
 * progress through [HomeSource] on [io]; saves are serialised, so the last write always holds the newest state.
 */
class HomeViewModel(
    private val source: HomeSource,
    private val today: () -> LocalDate = { LocalDate.now(ZoneId.systemDefault()) },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    private val _state = MutableStateFlow<HomeState>(HomeState.Loading)
    val state: StateFlow<HomeState> = _state.asStateFlow()
    val writeError: StateFlow<WriteError?> get() = source.writeError
    private val saveLock = Mutex()

    init { reload() }

    /** Loads the selection again, e.g. after the programme was changed in settings. */
    fun reload() {
        viewModelScope.launch {
            val loaded = withContext(io) { source.selectedDesigner() }
            if (loaded == null) { _state.value = HomeState.NotDesigner; return@launch }
            val progress = withContext(io) { source.load(loaded.programme) }
            val now = today()
            val day = DayProgress.openStart(loaded.programme, progress.state, now)
            _state.value = if (day == null) HomeState.NotDesigner else HomeState.Ready(HomeUi(loaded, progress, day, now))
        }
    }

    private val ui: HomeUi? get() = (_state.value as? HomeState.Ready)?.ui

    fun selectDay(dayIndex: Int) {
        val u = ui ?: return
        val day = u.programme.days.firstOrNull { it.index == dayIndex } ?: return
        _state.value = HomeState.Ready(u.copy(selectedDay = day))
    }

    fun weekTap(weekIndex: Int) {
        val u = ui ?: return
        val week = u.programme.weeks.getOrNull(weekIndex) ?: return
        val day = DayProgress.weekTap(week, u.state) ?: return
        _state.value = HomeState.Ready(u.copy(selectedDay = day))
    }

    fun toggleMode() = change { it.copy(mode = if (it.mode == Mode.HOME) Mode.GYM else Mode.HOME) }

    fun setTick(position: Int, ticked: Boolean) {
        val day = ui?.selectedDay ?: return
        edit { DayProgress.setTick(it, day, position, ticked) }
    }

    fun toggleDayDone() {
        val day = ui?.selectedDay ?: return
        edit { DayProgress.toggleDayDone(it, day) }
    }

    /** Any other progress change (weights, scores, achievements, start date), for the slot components. */
    fun edit(transform: (ProgressState) -> ProgressState) = change { it.copy(state = transform(it.state)) }

    private fun change(transform: (ProgrammeProgress) -> ProgrammeProgress) {
        val u = ui ?: return
        val next = transform(u.progress)
        if (next == u.progress) return
        _state.value = HomeState.Ready(u.copy(progress = next))
        viewModelScope.launch(io) {
            saveLock.withLock {
                val latest = ui ?: return@withLock
                source.save(latest.programme, latest.progress)
            }
        }
    }
}
