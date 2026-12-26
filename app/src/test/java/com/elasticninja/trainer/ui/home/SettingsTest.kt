package com.elasticninja.trainer.ui.home

import com.elasticninja.trainer.data.CatalogEntry
import com.elasticninja.trainer.data.CatalogSource
import com.elasticninja.trainer.data.ImportResult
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** ET-44: caution-gated programme choice, preferences and "Clear all" through the view model. Invented fixtures. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsTest {
    private val programme = Programme(
        id = "fx", title = "Fixture plan",
        weeks = listOf(Week("W", days = (0 until 7).map { Day(it, "D$it", 10, it == 6, listOf(Item("aa", "4 min"), Item("bb", "3 × 10"))) })),
        exercises = mapOf("aa" to Exercise("aa", "k", "A", "how"), "bb" to Exercise("bb", "k", "B", "how")),
    )
    private val panel = SafetyPanel("t", emptyList(), SafetyRule("u", "u"), "n", "l", isFallback = true)
    private val plain = ProgrammeChoice("fx", 1, "Fixture plan", caution = false, cautionRes = null, selected = true)
    private val careful = ProgrammeChoice("jump", 2, "Jumping plan", caution = true, cautionRes = 3, selected = false)

    private inner class Fake(var stored: ProgrammeProgress) : HomeSource {
        var selection = "fx"
        val events = mutableListOf<String>()
        val names = mutableListOf<String>()
        val prefs = MutableStateFlow(UserSettings())
        var saveGate: CompletableDeferred<Unit>? = null
        var saveOk = true
        override suspend fun selectedDesigner(): LoadedProgramme? = if (selection == "fx") LoadedProgramme(programme, null) else null
        override suspend fun load(programme: Programme) = LoadResult.Ok(stored).also { events += "load" }
        override suspend fun save(programme: Programme, progress: ProgrammeProgress): Boolean {
            saveGate?.await()
            events += "save"
            if (saveOk) stored = progress
            return saveOk
        }
        override suspend fun safetyCopy() = SafetyCopy(null, panel)
        override suspend fun clearAll(): Boolean { events += "clear"; stored = ProgrammeProgress(ProgressState("fx")); return true }
        override val writeError = MutableStateFlow<WriteError?>(null)
        override val settings get() = prefs
        override suspend fun setName(name: String): Boolean { names += name; prefs.value = prefs.value.copy(name = name); return true }
        override suspend fun setKeepScreenOn(on: Boolean): Boolean { prefs.value = prefs.value.copy(keepScreenOn = on); return true }
        override suspend fun programmes() = listOf(
            ProgrammeChoice("fx", 1, "Fixture plan", false, null, selection == "fx"),
            ProgrammeChoice("jump", 2, "Jumping plan", true, 3, selection == "jump"),
        )
        override suspend fun selectProgramme(id: String, cautionConfirmed: Boolean): Boolean { events += "select:$id:$cautionConfirmed"; selection = id; return true }
        override suspend fun importBundle(json: String) = ImportResult.Ok(1, 1)
    }

    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun fake(state: ProgressState = ProgressState("fx")) = Fake(ProgrammeProgress(state))
    private fun TestScope.vm(src: Fake) =
        HomeViewModel(src, today = { LocalDate.of(2030, 3, 10) }, io = dispatcher).also { advanceUntilIdle() }
    private fun HomeViewModel.ui(): HomeUi = (state.value as HomeState.Ready).ui
    private fun test(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }

    @Test fun pickingACautionPlanAsksFirst() {
        assertEquals(ProgrammeSwitch.Step.Confirm(careful), ProgrammeSwitch.onPick(careful))
        assertEquals(ProgrammeSwitch.Step.Apply(plain.copy(selected = false)), ProgrammeSwitch.onPick(plain.copy(selected = false)))
        assertEquals(ProgrammeSwitch.Step.None, ProgrammeSwitch.onPick(plain))
        assertEquals(ProgrammeSwitch.Step.None, ProgrammeSwitch.onPick(careful.copy(selected = true)))
    }

    @Test fun onlyAConfirmedCautionIsAllowed() {
        assertFalse(ProgrammeSwitch.allowed(careful, cautionConfirmed = false))
        assertTrue(ProgrammeSwitch.allowed(careful, cautionConfirmed = true))
        assertTrue(ProgrammeSwitch.allowed(plain.copy(selected = false), cautionConfirmed = false))
        assertFalse(ProgrammeSwitch.allowed(plain, cautionConfirmed = true))
    }

    @Test fun theWritePathRechecksTheCatalogEntry() {
        val bundle = CatalogSource.Bundled(com.elasticninja.trainer.data.TestFixtures.bundle())
        val risky = CatalogEntry("jump", 2, caution = true, cautionRes = 3, source = bundle)
        val safe = CatalogEntry("fx", 1, caution = false, cautionRes = null, source = bundle)
        assertFalse(ProgrammeSwitch.canSave(risky, cautionConfirmed = false))
        assertTrue(ProgrammeSwitch.canSave(risky, cautionConfirmed = true))
        assertTrue(ProgrammeSwitch.canSave(safe, cautionConfirmed = false))
        assertFalse(ProgrammeSwitch.canSave(null, cautionConfirmed = true))
    }

    @Test fun theViewModelRefusesAnUnconfirmedCautionPlan() = test {
        val src = fake()
        val vm = vm(src)
        var result: Boolean? = null
        vm.selectProgramme(careful, cautionConfirmed = false) { result = it }
        advanceUntilIdle()
        assertEquals(false, result)
        assertEquals("fx", src.selection)
        assertFalse(src.events.any { it.startsWith("select") })
    }

    @Test fun aConfirmedSwitchSavesTheQueuedTickFirstThenSelectsAndLoads() = test {
        val src = fake()
        val vm = vm(src)
        assertEquals(listOf("fx"), vm.programmes.value.filter { it.selected }.map { it.id })
        src.events.clear()
        src.saveGate = CompletableDeferred()
        vm.setTick(0, true)
        runCurrent()
        var result: Boolean? = null
        vm.selectProgramme(careful, cautionConfirmed = true) { result = it }
        runCurrent()
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(true, result)
        assertEquals(listOf("save", "select:jump:true"), src.events.filter { it != "load" })
        assertTrue(0 in src.stored.state.ticks[0].orEmpty())
        // The fake shows a non-designer selection as the v1 plan, so the app re-routes.
        assertEquals(HomeState.NotDesigner, vm.state.value)
        assertEquals(listOf("jump"), vm.programmes.value.filter { it.selected }.map { it.id })
    }

    @Test fun aSwitchIsRefusedWhenTheQueuedChangeCannotBeSaved() = test {
        val src = fake()
        val vm = vm(src)
        src.saveOk = false
        vm.setTick(0, true)
        var result: Boolean? = null
        vm.selectProgramme(careful, cautionConfirmed = true) { result = it }
        advanceUntilIdle()
        assertEquals(false, result)
        assertEquals("fx", src.selection)
    }

    @Test fun clearAllFlushesThenClearsThenLoads() = test {
        val src = fake(ProgressState("fx", done = setOf(0)).withStart(LocalDate.of(2030, 3, 1)))
        val vm = vm(src)
        src.events.clear()
        src.saveGate = CompletableDeferred()
        vm.setTick(1, true)
        runCurrent()
        var result: Boolean? = null
        vm.clearAll { result = it }
        runCurrent()
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(true, result)
        assertEquals(listOf("save", "clear", "load"), src.events)
        assertEquals(0, DayProgress.completedCount(programme, vm.ui().state))
        assertEquals(null, vm.ui().state.start)
    }

    @Test fun busyIsHeldByTheViewModelAndAlwaysEnds() = test {
        val src = fake()
        val vm = vm(src)
        assertFalse(vm.busy.value)
        src.saveGate = CompletableDeferred()
        vm.setTick(0, true)
        runCurrent()
        vm.selectProgramme(careful, cautionConfirmed = true)
        runCurrent()
        assertTrue(vm.busy.value)
        src.saveGate!!.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.busy.value)
        vm.clearAll()
        runCurrent()
        advanceUntilIdle()
        assertFalse(vm.busy.value)
    }

    @Test fun clearAllBumpsTheGenerationSoAnOlderUndoIsStale() = test {
        val vm = vm(fake())
        val before = vm.clearGeneration
        vm.clearAll()
        assertTrue(vm.clearGeneration != before)
        advanceUntilIdle()
    }

    @Test fun startDateIsOptionalAndGoesThroughEdit() = test {
        val src = fake()
        val vm = vm(src)
        vm.edit { it.withStart(LocalDate.of(2030, 3, 1)) }
        advanceUntilIdle()
        assertEquals(LocalDate.of(2030, 3, 8), vm.ui().readyToRideFrom) // start + the fixture's 7 days
        vm.edit { it.withStart(null) }
        advanceUntilIdle()
        assertEquals(null, vm.ui().readyToRideFrom)
        assertEquals("", src.stored.state.startDate)
    }

    @Test fun keepScreenOnDefaultsOnAndFollowsTheToggle() = test {
        val src = fake()
        val vm = vm(src)
        assertTrue(vm.keepScreenOn.value)
        vm.setKeepScreenOn(false)
        advanceUntilIdle()
        assertFalse(vm.keepScreenOn.value)
        assertFalse(vm.settings.value.keepScreenOn)
    }

    @Test fun quickTypingWritesTheNewestNameLast() = test {
        val src = fake()
        val vm = vm(src)
        listOf("D", "De", "Dem", "Demo").forEach(vm::setName)
        advanceUntilIdle()
        assertEquals("Demo", src.names.last())
        assertEquals("Demo", vm.settings.value.name)
    }
}
