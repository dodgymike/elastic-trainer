package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Invented fixtures only (D9): two weeks of seven days, three items a day. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val ex = mapOf(
        "aa" to Exercise("aa", "k", "Home A", "how A", gymName = "Gym A"),
        "bb" to Exercise("bb", "k", "Home B", "how B"),
        "cc" to Exercise("cc", "k", "Home C", "how C"),
    )
    private val programme = Programme(
        id = "fx", title = "Fixture plan",
        weeks = (0 until 2).map { w ->
            Week("W$w", days = (0 until 7).map { d ->
                Day(w * 7 + d, "D$d", 10, d == 6, listOf(Item("aa", "4 min"), Item("bb", "3 × 10"), Item("cc", "1")))
            })
        },
        exercises = ex,
    )

    private class FakeSource(var loaded: LoadedProgramme?, var stored: ProgrammeProgress) : HomeSource {
        val saves = mutableListOf<ProgrammeProgress>()
        override suspend fun selectedDesigner() = loaded
        override suspend fun load(programme: Programme) = stored
        override suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean { saves += progress; stored = progress; return true }
        override val writeError = MutableStateFlow<WriteError?>(null)
    }

    private val dispatcher = UnconfinedTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private val today = LocalDate.of(2030, 3, 10)
    private fun source(state: ProgressState = ProgressState("fx"), mode: Mode = Mode.HOME) =
        FakeSource(LoadedProgramme(programme, null), ProgrammeProgress(state, mode))
    private fun vm(src: FakeSource) = HomeViewModel(src, today = { today }, io = dispatcher)
    private fun HomeViewModel.ui(): HomeUi = (state.value as HomeState.Ready).ui

    @Test fun v1SelectionIsNotDesigner() {
        val src = source().apply { loaded = null }
        assertEquals(HomeState.NotDesigner, vm(src).state.value)
    }

    @Test fun opensOnFirstOpenDayWithoutStartDate() {
        val ui = vm(source(ProgressState("fx", done = setOf(0, 1)))).ui()
        assertEquals(2, ui.selectedDay.index)
        assertEquals(0, ui.weekIndex)
        assertEquals(3, ui.dayNumber)
        assertEquals(2, ui.completed)
        assertEquals(14, ui.total)
        assertNull(ui.readyToRideFrom)
    }

    @Test fun opensOnTodayFromStartDate() {
        val ui = vm(source(ProgressState("fx").withStart(today.minusDays(9)))).ui()
        assertEquals(9, ui.selectedDay.index)
        assertEquals(1, ui.weekIndex)
        assertEquals(today.minusDays(9).plusDays(14), ui.readyToRideFrom)
        assertEquals(today, ui.selectedDate)
        assertTrue(ui.weeks[1].selected)
        assertEquals(7, ui.days.size)
        assertTrue(ui.days[2].selected)
    }

    @Test fun selectDayAndWeekTapDoNotSave() {
        val src = source(ProgressState("fx", done = setOf(7, 8)))
        val vm = vm(src)
        vm.selectDay(5)
        assertEquals(5, vm.ui().selectedDay.index)
        vm.weekTap(1)
        assertEquals(9, vm.ui().selectedDay.index)
        vm.selectDay(99)
        assertEquals(9, vm.ui().selectedDay.index)
        assertTrue(src.saves.isEmpty())
    }

    @Test fun weekTapOnFinishedWeekOpensItsFirstDay() {
        val vm = vm(source(ProgressState("fx", done = (7..13).toSet())))
        vm.weekTap(1)
        assertEquals(7, vm.ui().selectedDay.index)
    }

    @Test fun toggleModeSwitchesTextAndSaves() {
        val src = source()
        val vm = vm(src)
        assertEquals("Home A", vm.ui().items[0].text?.name)
        vm.toggleMode()
        assertEquals(Mode.GYM, vm.ui().mode)
        assertEquals("Gym A", vm.ui().items[0].text?.name)
        assertEquals("Home B", vm.ui().items[1].text?.name)
        assertEquals(Mode.GYM, src.saves.last().mode)
    }

    @Test fun tickingEveryItemMarksDayDoneAndSavesEachChange() {
        val src = source()
        val vm = vm(src)
        (0..2).forEach { vm.setTick(it, true) }
        assertTrue(vm.ui().dayDone)
        assertTrue(vm.ui().days[0].done)
        assertEquals(1, vm.ui().completed)
        assertEquals(3, src.saves.size)
        assertEquals(setOf(0, 1, 2), src.saves.last().state.ticks[0])
        vm.setTick(1, false)
        assertFalse(vm.ui().dayDone)
        assertFalse(vm.ui().items[1].ticked)
        assertEquals(4, src.saves.size)
    }

    @Test fun toggleDayDoneLeavesTicks() {
        val src = source()
        val vm = vm(src)
        vm.setTick(0, true)
        vm.toggleDayDone()
        assertTrue(vm.ui().dayDone)
        assertTrue(vm.ui().items[0].ticked)
        vm.toggleDayDone()
        assertFalse(src.saves.last().state.done.contains(0))
    }

    @Test fun unchangedEditDoesNotSave() {
        val src = source()
        val vm = vm(src)
        vm.edit { it }
        vm.setTick(42, true)
        assertTrue(src.saves.isEmpty())
    }

    @Test fun editSavesOtherProgress() {
        val src = source()
        val vm = vm(src)
        val day = programme.days[0]
        vm.edit { DayProgress.logWeight(it, day, Mode.HOME, "aa", "5") }
        assertEquals("5", src.saves.last().state.weights[0]?.get("home:aa"))
    }

    @Test fun timedFlagFollowsTheDosePlanner() {
        val items = vm(source()).ui().items
        assertTrue(items[0].timed)
        items.forEach { assertEquals(it.item.timerPlan() != null, it.timed) }
        val rest = HomeUi(LoadedProgramme(programme, null), ProgrammeProgress(ProgressState("fx")),
            Day(0, "R", 0, true, listOf(Item("rest", "5 min"))), today)
        assertFalse(rest.items[0].timed)
        assertNull(rest.items[0].exercise)
    }

    @Test fun reloadPicksUpAChangedSelection() {
        val src = source()
        val vm = vm(src)
        src.loaded = null
        vm.reload()
        assertEquals(HomeState.NotDesigner, vm.state.value)
    }

    @Test fun homeTextLines() {
        assertEquals("3 of 28 days done", HomeText.countLine(3, 28, null))
        assertEquals("3 of 28 days done. Ready to ride from Sat 1 Jan", HomeText.countLine(3, 28, "Sat 1 Jan"))
        assertEquals("All 28 days done. Go ride.", HomeText.countLine(28, 28, "x"))
        assertEquals("Week 2, day 3, Sat 1 Jan. About 20 minutes", HomeText.dayLine(2, 3, "Sat 1 Jan", 20))
        assertEquals("Week 1, day 7", HomeText.dayLine(1, 7, null, 0))
        assertEquals("Day 2: Rest, done", HomeText.dayTabLabel(2, "Rest", true))
        assertEquals("Mark day as done", HomeText.doneButton(false))
        assertEquals("Mark as not done", HomeText.doneButton(true))
    }
}
