package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.ui.components.TimerItemRef
import androidx.lifecycle.SavedStateHandle
import com.elasticninja.trainer.data.ProgrammeProgress
import com.elasticninja.trainer.data.WriteError
import com.elasticninja.trainer.data.handover.LoadedProgramme
import com.elasticninja.trainer.domain.progress.DayProgress
import com.elasticninja.trainer.domain.progress.ProgressState
import com.elasticninja.trainer.domain.safety.SafetyCopy
import com.elasticninja.trainer.domain.safety.SafetyPanel
import com.elasticninja.trainer.domain.safety.SafetyRule
import com.elasticninja.trainer.model.v2.Day
import com.elasticninja.trainer.model.v2.Exercise
import com.elasticninja.trainer.model.v2.Item
import com.elasticninja.trainer.model.v2.Mode
import com.elasticninja.trainer.model.v2.Programme
import com.elasticninja.trainer.model.v2.Week
import java.time.LocalDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Invented fixtures only (D9): two weeks of seven days, three items a day. Virtual time throughout. */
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
    private val panel = SafetyPanel("t", emptyList(), SafetyRule("u", "u"), "n", "l", isFallback = true)

    /**
     * Models ProgrammeStore: saves and loads suspend on [saveGate] / [loadGate] while set; [ok] is what save()
     * returns. While [readFails], load() reports Unreadable and saves are refused until a load reads the file;
     * at [SET_ASIDE_AFTER] failed reads in a row the file is set aside and a fresh record returned (ProgrammeStore).
     */
    private class FakeSource(var loaded: LoadedProgramme?, var stored: ProgrammeProgress, private val safety: SafetyCopy) : HomeSource {
        val saves = mutableListOf<ProgrammeProgress>()
        var ok = true
        var readFails = false
        var throwOnSelect = false
        private var unreadable = false
        var clears = 0
        var clearThrows = false
        private var failedReads = 0
        var saveGate: CompletableDeferred<Unit>? = null
        var loadGate: CompletableDeferred<Unit>? = null
        override suspend fun selectedDesigner(): LoadedProgramme? { if (throwOnSelect) throw IllegalStateException("boom"); return loaded }
        override suspend fun load(programme: Programme): LoadResult {
            loadGate?.await()
            if (!readFails) { failedReads = 0; unreadable = false; return LoadResult.Ok(stored) }
            failedReads++
            if (failedReads >= SET_ASIDE_AFTER) {
                failedReads = 0; unreadable = false; readFails = false
                stored = ProgrammeProgress(ProgressState("fx"))
                return LoadResult.SetAside(stored)
            }
            unreadable = true
            return LoadResult.Unreadable
        }
        override suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean {
            saveGate?.await()
            if (unreadable) return false
            saves += progress
            if (ok) stored = progress
            return ok
        }
        override suspend fun clearAll(): Boolean { if (clearThrows) throw java.io.IOException("x"); clears++; stored = ProgrammeProgress(ProgressState("fx")); return true }
        override suspend fun safetyCopy() = safety
        override val writeError = MutableStateFlow<WriteError?>(null)
        var overrides: Map<String, com.elasticninja.trainer.model.TimingOverride> = emptyMap()
        override suspend fun timingOverrides() = overrides
        var noticeAsked = true
        var records = true
        override suspend fun timerNoticeAsked() = noticeAsked
        override suspend fun markTimerNoticeAsked(): Boolean { noticeAsked = true; return true }
        override val recordsTimerRuns: Boolean get() = records
        companion object { const val SET_ASIDE_AFTER = 3 }
    }

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private val today = LocalDate.of(2030, 3, 10)
    private fun source(state: ProgressState = ProgressState("fx"), mode: Mode = Mode.HOME) =
        FakeSource(LoadedProgramme(programme, null), ProgrammeProgress(state, mode), SafetyCopy(null, panel))
    private val timers = MutableStateFlow<com.elasticninja.trainer.timer.TimerState?>(null)
    private fun TestScope.vm(src: FakeSource, saved: SavedStateHandle = SavedStateHandle()) =
        HomeViewModel(src, saved, today = { today }, io = dispatcher, timerStates = timers).also { advanceUntilIdle() }
    private fun HomeViewModel.ui(): HomeUi = (state.value as HomeState.Ready).ui
    private fun test(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }

    @Test fun v1SelectionIsNotDesigner() = test {
        val src = source().apply { loaded = null }
        assertEquals(HomeState.NotDesigner, vm(src).state.value)
    }

    @Test fun programmeWithoutDaysIsEmpty() = test {
        val src = source().apply { loaded = LoadedProgramme(programme.copy(weeks = emptyList()), null) }
        assertEquals(HomeState.Empty, vm(src).state.value)
    }

    @Test fun opensOnFirstOpenDayWithoutStartDate() = test {
        val ui = vm(source(ProgressState("fx", done = setOf(0, 1)))).ui()
        assertEquals(2, ui.selectedDay.index)
        assertEquals(0, ui.weekIndex)
        assertEquals(3, ui.dayNumber)
        assertEquals(2, ui.completed)
        assertEquals(14, ui.total)
        assertNull(ui.readyToRideFrom)
        assertFalse(ui.selectedIsToday)
        assertTrue(ui.days.none { it.isToday })
        assertEquals(panel, ui.safety.panel)
    }

    @Test fun opensOnTodayFromStartDate() = test {
        val ui = vm(source(ProgressState("fx").withStart(today.minusDays(9)))).ui()
        assertEquals(9, ui.selectedDay.index)
        assertEquals(1, ui.weekIndex)
        assertEquals(today.minusDays(9).plusDays(14), ui.readyToRideFrom)
        assertEquals(today, ui.selectedDate)
        assertTrue(ui.selectedIsToday)
        assertTrue(ui.weeks[1].selected)
        assertEquals(listOf(false, false, true, false, false, false, false), ui.days.map { it.isToday })
        assertTrue(ui.days[2].selected)
    }

    @Test fun selectedDayIsRestoredFromSavedState() = test {
        val saved = SavedStateHandle()
        val first = vm(source(), saved)
        first.selectDay(11)
        assertEquals(11, saved.get<Int>("home.dayIndex"))
        assertEquals(11, vm(source(), saved).ui().selectedDay.index)
    }

    @Test fun selectDayAndWeekTapDoNotSave() = test {
        val src = source(ProgressState("fx", done = setOf(7, 8)))
        val vm = vm(src)
        vm.selectDay(5)
        assertEquals(5, vm.ui().selectedDay.index)
        vm.weekTap(1)
        assertEquals(9, vm.ui().selectedDay.index)
        vm.selectDay(99)
        assertEquals(9, vm.ui().selectedDay.index)
        advanceUntilIdle()
        assertTrue(src.saves.isEmpty())
    }

    @Test fun aTrailMapTapSelectsThatDayForTodayWithoutSaving() = test {
        val src = source()
        val vm = vm(src)
        assertEquals(HomeTab.EXERCISES, HomeNav.trailTap(11, vm::selectDay).tab)
        assertEquals(11, vm.ui().selectedDay.index)
        advanceUntilIdle()
        assertTrue(src.saves.isEmpty())
    }

    @Test fun weekTapOnFinishedWeekOpensItsFirstDay() = test {
        val vm = vm(source(ProgressState("fx", done = (7..13).toSet())))
        vm.weekTap(1)
        assertEquals(7, vm.ui().selectedDay.index)
        assertTrue(vm.ui().weeks[1].done)
    }

    @Test fun toggleModeSwitchesTextAndSaves() = test {
        val src = source()
        val vm = vm(src)
        assertEquals("Home A", vm.ui().items[0].text?.name)
        vm.toggleMode()
        assertEquals(Mode.GYM, vm.ui().mode)
        assertEquals("Gym A", vm.ui().items[0].text?.name)
        assertEquals("Home B", vm.ui().items[1].text?.name)
        advanceUntilIdle()
        assertEquals(Mode.GYM, src.stored.mode)
    }

    @Test fun tickingEveryItemMarksDayDone() = test {
        val src = source()
        val vm = vm(src)
        (0..2).forEach { vm.setTick(it, true) }
        assertTrue(vm.ui().dayDone)
        assertTrue(vm.ui().days[0].done)
        assertEquals(1, vm.ui().completed)
        advanceUntilIdle()
        assertEquals(setOf(0, 1, 2), src.stored.state.ticks[0])
        vm.setTick(1, false)
        assertFalse(vm.ui().dayDone)
        assertFalse(vm.ui().items[1].ticked)
        advanceUntilIdle()
        assertFalse(0 in src.stored.state.done)
    }

    @Test fun toggleDayDoneLeavesTicks() = test {
        val src = source()
        val vm = vm(src)
        vm.setTick(0, true)
        vm.toggleDayDone()
        assertTrue(vm.ui().dayDone)
        assertTrue(vm.ui().items[0].ticked)
        vm.toggleDayDone()
        advanceUntilIdle()
        assertFalse(0 in src.stored.state.done)
        assertEquals(setOf(0), src.stored.state.ticks[0])
    }

    @Test fun unchangedEditDoesNotSave() = test {
        val src = source()
        val vm = vm(src)
        vm.edit { it }
        vm.setTick(42, true)
        advanceUntilIdle()
        assertTrue(src.saves.isEmpty())
    }

    @Test fun editSavesOtherProgress() = test {
        val src = source()
        val vm = vm(src)
        vm.edit { DayProgress.logWeight(it, programme.days[0], Mode.HOME, "aa", "5") }
        advanceUntilIdle()
        assertEquals("5", src.stored.state.weights[0]?.get("home:aa"))
    }

    @Test fun timedFlagFollowsTheDosePlanner() = test {
        val items = vm(source()).ui().items
        assertTrue(items[0].timed)
        items.forEach { assertEquals(it.item.timerPlan() != null, it.timed) }
        val rest = HomeUi(LoadedProgramme(programme, null), ProgrammeProgress(ProgressState("fx")),
            Day(0, "R", 0, true, listOf(Item("rest", "5 min"))), today, SafetyCopy(null, panel))
        assertFalse(rest.items[0].timed)
        assertNull(rest.items[0].exercise)
    }

    // Save ordering

    @Test fun latestWinsWhileASaveIsInFlight() = test {
        val src = source()
        val vm = vm(src)
        src.saveGate = CompletableDeferred()
        vm.setTick(0, true)
        runCurrent() // the first save is now blocked
        vm.setTick(1, true)
        vm.toggleMode()
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(vm.ui().progress, src.stored)
        assertEquals(setOf(0, 1), src.stored.state.ticks[0])
        assertEquals(Mode.GYM, src.stored.mode)
        assertTrue("queued changes are conflated", src.saves.size <= 2)
    }

    @Test fun failedSaveMarksUnsavedAndRetrySavesTheLatest() = test {
        val src = source()
        val vm = vm(src)
        src.ok = false
        vm.setTick(0, true)
        advanceUntilIdle()
        assertTrue(vm.ui().unsaved)
        assertEquals(1, vm.ui().failures)
        assertTrue(vm.ui().items[0].ticked)
        assertEquals(ProgressState("fx"), src.stored.state)
        vm.setTick(1, true)
        advanceUntilIdle()
        assertEquals(2, vm.ui().failures)
        src.ok = true
        vm.retrySave()
        advanceUntilIdle()
        assertFalse(vm.ui().unsaved)
        assertEquals(setOf(0, 1), src.stored.state.ticks[0])
    }

    @Test fun resumeAfterAFailedSaveRetriesBeforeReloading() = test {
        val src = source()
        val vm = vm(src)
        src.ok = false
        vm.setTick(2, true)
        advanceUntilIdle()
        src.ok = true
        vm.onResume()
        advanceUntilIdle()
        assertFalse(vm.ui().unsaved)
        assertEquals(setOf(2), src.stored.state.ticks[0])
        assertTrue(vm.ui().items[2].ticked)
    }

    @Test fun tickThenImmediateReloadKeepsTheTick() = test {
        val src = source()
        val vm = vm(src)
        vm.setTick(0, true)
        vm.reload() // before the save coroutine ran
        advanceUntilIdle()
        assertTrue(vm.ui().items[0].ticked)
        assertEquals(setOf(0), src.stored.state.ticks[0])
    }

    @Test fun reloadDuringASaveSeesTheSavedState() = test {
        val src = source()
        val vm = vm(src)
        src.saveGate = CompletableDeferred()
        vm.setTick(0, true)
        runCurrent()
        vm.reload()
        runCurrent()
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.ui().items[0].ticked)
        assertEquals(setOf(0), src.stored.state.ticks[0])
    }

    @Test fun changeWhileReloadIsLoadingIsKeptAndSaved() = test {
        val src = source()
        val vm = vm(src)
        src.loadGate = CompletableDeferred()
        vm.reload()
        runCurrent() // reload is waiting on load()
        vm.setTick(1, true)
        src.loadGate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.ui().items[1].ticked)
        assertEquals(setOf(1), src.stored.state.ticks[0])
    }

    // Read errors and clearing

    @Test fun unreadableProgressBlocksEditsUntilTryAgainReadsIt() = test {
        val src = source(ProgressState("fx", done = setOf(0)))
        src.readFails = true
        val vm = vm(src)
        assertEquals(HomeState.Unreadable, vm.state.value)
        vm.setTick(0, true)
        vm.toggleMode()
        vm.retrySave()
        advanceUntilIdle()
        assertTrue(src.saves.isEmpty())
        vm.tryAgain()
        advanceUntilIdle()
        assertEquals(HomeState.Unreadable, vm.state.value)
        src.readFails = false
        vm.tryAgain()
        advanceUntilIdle()
        assertEquals(setOf(0), vm.ui().state.done)
        assertTrue(src.saves.isEmpty())
    }

    @Test fun readFailureDuringReloadDropsTheQueueAndResumeRereadsWithoutWriting() = test {
        val src = source()
        val vm = vm(src)
        src.readFails = true
        vm.reload()
        advanceUntilIdle()
        assertEquals(HomeState.Unreadable, vm.state.value)
        src.readFails = false
        vm.onResume()
        advanceUntilIdle()
        assertTrue(vm.state.value is HomeState.Ready)
        assertTrue(src.saves.isEmpty())
    }

    @Test fun selectionErrorShowsTheReadErrorState() = test {
        val src = source().apply { throwOnSelect = true }
        val vm = vm(src)
        assertEquals(HomeState.Unreadable, vm.state.value)
        src.throwOnSelect = false
        vm.tryAgain()
        advanceUntilIdle()
        assertTrue(vm.state.value is HomeState.Ready)
    }

    @Test fun changeDuringReloadOverADifferentFileIsDroppedNotWritten() = test {
        val src = source()
        val vm = vm(src)
        src.stored = ProgrammeProgress(ProgressState("fx", done = setOf(5)))
        src.loadGate = CompletableDeferred()
        vm.reload()
        runCurrent() // reload is waiting on load()
        vm.setTick(0, true)
        src.loadGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf(5), vm.ui().state.done)
        assertFalse(vm.ui().items[0].ticked)
        assertEquals(1, vm.ui().dropped)
        assertTrue(src.saves.isEmpty())
        assertEquals(setOf(5), src.stored.state.done)
    }

    @Test fun clearAllFlushesFirstSoAQueuedSaveCannotRestoreClearedProgress() = test {
        val src = source()
        val vm = vm(src)
        src.saveGate = CompletableDeferred()
        vm.setTick(0, true)
        runCurrent() // the save is in flight
        vm.setTick(1, true) // queued behind it
        var result: Boolean? = null
        vm.clearAll { result = it }
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(true, result)
        assertEquals(1, src.clears)
        assertEquals(ProgressState("fx"), src.stored.state)
        assertEquals(ProgressState("fx"), vm.ui().state)
        val savesAfter = src.saves.size
        advanceUntilIdle()
        assertEquals(savesAfter, src.saves.size)
    }

    @Test fun tickDuringReloadsOwnFlushIsKept() = test {
        // Regression (review probe): the reload's flush is saving when the second tick arrives.
        val src = source()
        val vm = vm(src)
        src.ok = false
        vm.setTick(0, true)
        advanceUntilIdle()
        src.ok = true
        src.saveGate = CompletableDeferred()
        vm.onResume()
        runCurrent()
        vm.setTick(1, true)
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf(0, 1), vm.ui().state.ticks[0])
        assertEquals(setOf(0, 1), src.stored.state.ticks[0])
        assertEquals(0, vm.ui().dropped)
    }

    @Test fun setAsideAfterRepeatedFailedReadsShowsANotice() = test {
        val src = source(ProgressState("fx", done = setOf(0, 1)))
        src.readFails = true
        val vm = vm(src)
        repeat(FakeSource.SET_ASIDE_AFTER - 1) {
            assertEquals(HomeState.Unreadable, vm.state.value)
            vm.tryAgain()
            advanceUntilIdle()
        }
        val ui = vm.ui()
        assertTrue(ui.setAside)
        assertEquals(ProgressState("fx"), ui.state)
        vm.setTick(0, true)
        advanceUntilIdle()
        assertTrue(vm.ui().setAside)
        assertEquals(setOf(0), src.stored.state.ticks[0])
        vm.reload()
        advanceUntilIdle()
        assertFalse(vm.ui().setAside)
    }

    @Test fun keptChangeDuringReloadTakesTheNewSetAsideState() = test {
        val src = source()
        src.readFails = true
        val vm = vm(src)
        repeat(FakeSource.SET_ASIDE_AFTER - 1) { vm.tryAgain(); advanceUntilIdle() }
        assertTrue(vm.ui().setAside)
        src.loadGate = CompletableDeferred()
        vm.reload()
        runCurrent() // reading the (now fresh) file, which equals the base
        vm.setTick(0, true)
        src.loadGate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(vm.ui().items[0].ticked)
        assertFalse(vm.ui().setAside)
        assertEquals(setOf(0), src.stored.state.ticks[0])
    }

    @Test fun tryAgainOnlyActsWhenUnreadable() = test {
        val src = source()
        val vm = vm(src)
        src.stored = ProgrammeProgress(ProgressState("fx", done = setOf(3)))
        vm.tryAgain()
        advanceUntilIdle()
        assertTrue(vm.ui().state.done.isEmpty())
    }

    @Test fun clearAllReportsAFailureFromTheSource() = test {
        val src = source(ProgressState("fx", done = setOf(2))).apply { clearThrows = true }
        val vm = vm(src)
        var result: Boolean? = null
        vm.clearAll { result = it }
        advanceUntilIdle()
        assertEquals(false, result)
        assertEquals(setOf(2), vm.ui().state.done)
    }

    @Test fun reloadPicksUpAChangedSelection() = test {
        val src = source()
        val vm = vm(src)
        src.loaded = null
        vm.reload()
        advanceUntilIdle()
        assertEquals(HomeState.NotDesigner, vm.state.value)
    }

    // --- timer path (ET-42) ---

    private fun finished(core: com.elasticninja.trainer.timer.TimerCore, tag: String = ""): com.elasticninja.trainer.timer.TimerState {
        core.start(0)
        repeat(20) { core.skip(10L + it) }
        core.tick(10_000_000)
        return com.elasticninja.trainer.timer.TimerState("T", core.snapshot(10_000_000), tag)
    }

    @Test fun startTimerBuildsTheRequestWithTheProgrammeIdAndSavedPace() = test {
        val src = source().apply { overrides = mapOf("fx:bb" to com.elasticninja.trainer.model.TimingOverride(2.0, 15)) }
        val vm = vm(src)
        val started = mutableListOf<TimerStartRequest>()
        vm.startTimer(1) { started += it }
        advanceUntilIdle()
        val r = started.single()
        assertEquals("fx", r.programmeId)
        assertEquals(vm.ui().selectedDay.index, r.dayIndex)
        assertEquals(1, r.position)
        assertEquals(2.0, r.core().snapshot(0).repSeconds, 0.0)
        assertEquals(15, r.core().snapshot(0).restSeconds)
    }

    @Test fun startTimerIgnoresItemsWithoutATimer() = test {
        val vm = vm(source())
        val started = mutableListOf<TimerStartRequest>()
        vm.startTimer(2, started::add) // "1" has no timer
        vm.startTimer(7, started::add)
        advanceUntilIdle()
        assertTrue(started.isEmpty())
    }

    @Test fun finishingTheStartedTimerTicksItsItem() = test {
        val src = source()
        val vm = vm(src)
        var request: TimerStartRequest? = null
        vm.startTimer(1) { request = it }
        advanceUntilIdle()
        val day = vm.ui().selectedDay
        val tag = request!!.tag
        timers.value = com.elasticninja.trainer.timer.TimerState("T", request!!.core().also { it.start(0) }.snapshot(100), tag)
        advanceUntilIdle()
        assertFalse(DayProgress.isTicked(vm.ui().state, day, 1))
        timers.value = finished(request!!.core(), tag = "another-run")
        advanceUntilIdle()
        assertFalse(DayProgress.isTicked(vm.ui().state, day, 1)) // a different run's finish
        assertNull(vm.tickedTimerTag.value)
        timers.value = finished(request!!.core(), tag)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, day, 1))
        assertEquals(tag, vm.tickedTimerTag.value)
        assertTrue(src.saves.isNotEmpty())
    }

    @Test fun aFinishedTimerNobodyStartedHereTicksNothing() = test {
        val vm = vm(source())
        val core = TimerStarts.build(programme, vm.ui().selectedDay, 0, Mode.HOME, emptyMap())!!.core()
        timers.value = finished(core)
        advanceUntilIdle()
        assertTrue(vm.ui().state.ticks.isEmpty())
    }

    @Test fun closingTheTimerForgetsTheItem() = test {
        val vm = vm(source())
        var request: TimerStartRequest? = null
        vm.startTimer(0) { request = it }
        advanceUntilIdle()
        timers.value = com.elasticninja.trainer.timer.TimerState("T", request!!.core().snapshot(0), request!!.tag)
        advanceUntilIdle()
        timers.value = null
        advanceUntilIdle()
        timers.value = finished(request!!.core(), request!!.tag)
        advanceUntilIdle()
        assertTrue(vm.ui().state.ticks.isEmpty())
    }

    @Test fun savingACountUpTicksTheTimedItemAndIgnoresOtherTimers() = test {
        val days = programme.weeks.map { w -> w.copy(days = w.days.map { d -> d.copy(items = d.items + Item("tw", "Up to 2 min", resultKey = "wall")) }) }
        val src = source().apply { loaded = LoadedProgramme(programme.copy(weeks = days), null) }
        val vm = vm(src)
        val results = mutableListOf<Boolean>()
        vm.saveTimerTest(30, results::add) // nothing started here
        advanceUntilIdle()
        assertTrue(vm.ui().state.ticks.isEmpty())
        var request: TimerStartRequest? = null
        vm.startTimer(3) { request = it }
        advanceUntilIdle()
        assertEquals("wall", request!!.resultKey)
        vm.saveTimerTest(30, results::add)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, vm.ui().selectedDay, 3))
        assertEquals(listOf(false, true), results)
        assertEquals(30, vm.testSave.value.savedSeconds) // the screen closes the timer and confirms it
        assertEquals(request!!.tag, vm.testSave.value.tag)
        vm.consumeTestSaved()
        assertEquals(null, vm.testSave.value.savedSeconds)
    }

    @Test fun aSecondSaveWhileOneIsInFlightIsIgnored() = test {
        val days = programme.weeks.map { w -> w.copy(days = w.days.map { d -> d.copy(items = d.items + Item("tw", "Up to 2 min", resultKey = "wall")) }) }
        val src = source().apply { loaded = LoadedProgramme(programme.copy(weeks = days), null) }
        val vm = vm(src)
        var request: TimerStartRequest? = null
        vm.startTimer(3) { request = it }
        advanceUntilIdle()
        val results = mutableListOf<Boolean>()
        vm.saveTimerTest(30, results::add)
        assertTrue(vm.testSave.value.savingFor(request!!.tag))
        vm.saveTimerTest(30, results::add)
        advanceUntilIdle()
        assertEquals(listOf(true), results)
        assertFalse(vm.testSave.value.savingFor(request!!.tag))
    }

    @Test fun aFailedTestSaveReportsFalseSoThePanelStays() = test {
        val days = programme.weeks.map { w -> w.copy(days = w.days.map { d -> d.copy(items = d.items + Item("tw", "Up to 2 min", resultKey = "wall")) }) }
        val src = source().apply { loaded = LoadedProgramme(programme.copy(weeks = days), null); ok = false }
        val vm = vm(src)
        vm.startTimer(3) { }
        advanceUntilIdle()
        var result: Boolean? = null
        vm.saveTimerTest(30) { result = it }
        advanceUntilIdle()
        assertEquals(false, result)
        assertTrue(vm.testSave.value.failed) // held in the view model, so it survives a rotation
        assertEquals(null, vm.testSave.value.savedSeconds)
    }

    @Test fun aRunFromAnotherProgrammeTicksNothing() = test {
        val src = source()
        val vm = vm(src)
        var request: TimerStartRequest? = null
        vm.startTimer(1) { request = it }
        advanceUntilIdle()
        src.loaded = LoadedProgramme(programme.copy(id = "other"), null) // the selection changed meanwhile
        vm.reload()
        advanceUntilIdle()
        timers.value = finished(request!!.core(), request!!.tag)
        advanceUntilIdle()
        assertTrue(vm.ui().state.ticks.isEmpty())
        assertNull(vm.tickedTimerTag.value)
    }

    @Test fun theNoticeFlagLoadsAndIsRemembered() = test {
        val src = source().apply { noticeAsked = false }
        val vm = vm(src)
        assertFalse(vm.timerNoticeAsked.value)
        vm.markTimerNoticeAsked()
        advanceUntilIdle()
        assertTrue(vm.timerNoticeAsked.value)
        assertTrue(src.noticeAsked)
    }

    @Test fun recordFollowsTheSource() = test {
        val src = source().apply { records = false }
        val vm = vm(src)
        var request: TimerStartRequest? = null
        vm.startTimer(0) { request = it }
        advanceUntilIdle()
        assertFalse(request!!.record)
    }

    // --- ET-48: Run whole day ---

    @Test fun dayRunTakesTheTimedAndRepItemsInOrderAndFollowsTheRecordFlag() = test {
        val src = source().apply { records = false }
        val vm = vm(src)
        var request: DayRunRequest? = null
        vm.startDayRun { request = it }
        advanceUntilIdle()
        assertEquals(listOf(0, 1), request!!.positions) // "1" has no timer and is left out
        assertEquals("fx", request!!.programmeId)
        assertFalse(request!!.record)
        assertTrue(request!!.items.none { it.record })
    }

    @Test fun aDoneDayHasNoDayRun() = test {
        val vm = vm(source(ProgressState("fx", done = setOf(0))))
        vm.selectDay(0)
        advanceUntilIdle()
        val started = mutableListOf<DayRunRequest>()
        vm.startDayRun(started::add)
        advanceUntilIdle()
        assertTrue(started.isEmpty())
    }

    @Test fun aDayRunTicksOnlyTheExercisesThatFinished() = test {
        val vm = vm(source())
        var request: DayRunRequest? = null
        vm.startDayRun { request = it }
        advanceUntilIdle()
        val day = vm.ui().selectedDay
        val r = request!!
        val core = r.core()
        core.start(0)
        core.tick(10_000) // the first get-ready ends
        core.tick(250_000) // "4 min" is done: the rep item's get-ready begins
        timers.value = com.elasticninja.trainer.timer.TimerState(r.title, core.snapshot(250_000), "another-run")
        advanceUntilIdle()
        assertFalse(DayProgress.isTicked(vm.ui().state, day, 0)) // another run's state ticks nothing
        timers.value = com.elasticninja.trainer.timer.TimerState(r.title, core.snapshot(250_000), r.tag)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, day, 0))
        assertNull(vm.tickedTimerTag.value) // the run is not over yet
        core.skip(250_100) // the rep item is skipped: the run ends
        timers.value = com.elasticninja.trainer.timer.TimerState(r.title, core.snapshot(250_100), r.tag)
        advanceUntilIdle()
        assertTrue(core.isFinished)
        assertFalse(DayProgress.isTicked(vm.ui().state, day, 1))
        assertEquals(r.tag, vm.tickedTimerTag.value)
    }

    @Test fun aSingleCardStartedAfterADayRunIsTrackedOnItsOwn() = test {
        val vm = vm(source())
        var run: DayRunRequest? = null
        vm.startDayRun { run = it }
        advanceUntilIdle()
        var card: TimerStartRequest? = null
        vm.startTimer(1) { card = it }
        advanceUntilIdle()
        val core = run!!.core()
        core.start(0); core.tick(10_000); core.tick(250_000)
        timers.value = com.elasticninja.trainer.timer.TimerState("T", core.snapshot(250_000), run!!.tag)
        advanceUntilIdle()
        assertTrue(vm.ui().state.ticks.isEmpty()) // the day run was replaced
        timers.value = finished(card!!.core(), card!!.tag)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, vm.ui().selectedDay, 1))
    }

    @Test fun aDayRunIsRefusedWhileTodaysAdviceSaysStop() = test {
        val src = source(ProgressState("fx", pain = mapOf(0 to com.elasticninja.trainer.domain.progress.PainEntry(area1 = 8))))
        val vm = vm(src)
        assertEquals(0, vm.ui().selectedDay.index)
        val started = mutableListOf<DayRunRequest>()
        vm.startDayRun(started::add)
        advanceUntilIdle()
        assertTrue(started.isEmpty())
    }

    @Test fun restartDayTicksAgainWhatFinishesAgain() = test {
        val vm = vm(source())
        var request: DayRunRequest? = null
        vm.startDayRun { request = it }
        advanceUntilIdle()
        val r = request!!
        val day = vm.ui().selectedDay
        val core = r.core()
        fun publish(now: Long) { timers.value = com.elasticninja.trainer.timer.TimerState(r.title, core.snapshot(now), r.tag) }
        core.start(0); core.tick(10_000); core.tick(250_000)
        publish(250_000)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, day, 0))
        vm.setTick(0, false) // the user unticks it
        core.reset() // Restart day
        publish(0)
        advanceUntilIdle()
        core.start(300_000); core.tick(310_000); core.tick(550_000)
        publish(550_000)
        advanceUntilIdle()
        assertTrue(DayProgress.isTicked(vm.ui().state, day, 0))
    }

    // --- ET-54: which day and item a run belongs to, for the pager ---

    @Test fun timerItemNamesTheCardRunByItsOwnTagOnly() = test {
        val vm = vm(source())
        var request: TimerStartRequest? = null
        vm.startTimer(1) { request = it }
        advanceUntilIdle()
        val r = request!!
        assertEquals(TimerItemRef(vm.ui().programme.id, vm.ui().selectedDay.index, 1), vm.timerItem(r.tag))
        assertNull(vm.timerItem("another-run"))
        assertNotNull(vm.timerItem(r.tag)!!.position) // a card run is not a day run
    }

    @Test fun timerItemNamesTheDayRunWithoutAPositionAndClearsTheCardRun() = test {
        val vm = vm(source())
        var card: TimerStartRequest? = null
        vm.startTimer(1) { card = it }
        advanceUntilIdle()
        var run: DayRunRequest? = null
        vm.startDayRun { run = it }
        advanceUntilIdle()
        // A day run: the programme and day it was started on, and no position (the chain says which item).
        assertEquals(TimerItemRef(vm.ui().programme.id, vm.ui().selectedDay.index, null), vm.timerItem(run!!.tag))
        assertEquals(run!!.programmeId, vm.timerItem(run!!.tag)!!.programmeId)
        assertNull(vm.timerItem("another-run"))
        assertNull(vm.timerItem(card!!.tag)) // starting the day run replaced the card run
    }

    @Test fun bothForgetTheRunOnceTheTimerCloses() = test {
        val vm = vm(source())
        var card: TimerStartRequest? = null
        vm.startTimer(1) { card = it }
        advanceUntilIdle()
        timers.value = com.elasticninja.trainer.timer.TimerState("T", card!!.core().snapshot(0), card!!.tag)
        advanceUntilIdle()
        timers.value = null
        advanceUntilIdle()
        assertNull(vm.timerItem(card!!.tag))
        var run: DayRunRequest? = null
        vm.startDayRun { run = it }
        advanceUntilIdle()
        timers.value = com.elasticninja.trainer.timer.TimerState("Day", run!!.core().snapshot(0), run!!.tag)
        advanceUntilIdle()
        assertEquals(vm.ui().selectedDay.index, vm.timerItem(run!!.tag)!!.dayIndex)
        timers.value = null
        advanceUntilIdle()
        assertNull(vm.timerItem(run!!.tag))
    }
}
