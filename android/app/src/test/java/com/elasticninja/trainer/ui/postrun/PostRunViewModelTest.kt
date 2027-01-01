package com.elasticninja.trainer.ui.postrun

import com.elasticninja.trainer.data.StorageLayout
import com.elasticninja.trainer.data.routine.RoutineLoader
import com.elasticninja.trainer.data.routine.RoutineLog
import com.elasticninja.trainer.timer.TimerCore
import com.elasticninja.trainer.timer.TimerState
import androidx.lifecycle.SavedStateHandle
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A post-run visit: timers mark items done, the session is saved on its own with per-item logs (D40). */
@OptIn(ExperimentalCoroutinesApi::class)
class PostRunViewModelTest {
    private fun asset(path: String) = File("src/main/assets/$path").readText()
    private val loaded = requireNotNull(
        RoutineLoader.load(asset(RoutineLoader.POST_RUN_ASSET), asset(RoutineLoader.POST_RUN_POSES_ASSET), asset("diagrams/first-chair-poses.json")),
    )
    private val files: File = Files.createTempDirectory("post-run-vm").toFile()
    private val log = RoutineLog(File(files, StorageLayout.PROGRAMMES_DIR), root = files)
    private val timers = MutableStateFlow<TimerState?>(null)
    private var now = 1_000_000L

    @Before fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())
    private val made = mutableListOf<PostRunViewModel>()

    @After fun tearDown() {
        // Background saves resume on Main: let them finish before Main is reset.
        runBlocking { made.forEach { it.awaitSaves() } }
        Dispatchers.resetMain()
    }

    private fun vm(key: String = "short", state: SavedStateHandle = SavedStateHandle()) =
        PostRunViewModel(loaded, key, log, { now }, timers, state, id = "visit-1").also { made += it }

    /** Waits for background saves (they run on the IO dispatcher) until [check] holds. */
    private fun awaitLog(check: (List<com.elasticninja.trainer.model.SessionResult>) -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (!check(RoutineLog(File(files, StorageLayout.PROGRAMMES_DIR), root = files).load())) kotlinx.coroutines.delay(20)
        }
    }

    /** Runs [core] to its end on injected time and publishes each state, as TimerService would. */
    private fun runToEnd(core: TimerCore, tag: String) {
        core.start(0)
        var t = 0L
        while (!core.isFinished && t < 3_600_000) {
            t += 500
            core.tick(t)
            timers.value = TimerState("x", core.snapshot(t), tag)
        }
    }

    private fun save(v: PostRunViewModel): Boolean = runBlocking {
        val done = CompletableDeferred<Boolean>()
        v.saveNow { done.complete(it) }
        withTimeout(5_000) { done.await() }
    }

    @Test fun aFinishedCardTimerMarksItsItemDoneWithTheRepLog() {
        val v = vm()
        val bridge = v.items.first { it.exercise.key == "pr-bridge" }
        val r = v.startItem(bridge.position)!!
        runToEnd(r.core, r.tag)
        assertEquals(ItemStatus.DONE, v.progress.value.statusOf(bridge.position))
        val log = v.progress.value.runLogs.getValue(bridge.position)
        assertEquals("pr-bridge", log.exerciseId)
        assertEquals(10, log.repsCompleted)
        // Another screen's timer is ignored.
        timers.value = TimerState("other", r.core.snapshot(0), "someone-else")
        assertEquals(1, v.progress.value.status.count { it.value == ItemStatus.DONE })
    }

    @Test fun theWholeRunTicksEachExerciseAndSavesACompleteSession() {
        val v = vm()
        val r = v.startAll()!!
        runToEnd(r.core, r.tag)
        assertTrue(v.items.all { v.progress.value.statusOf(it.position) == ItemStatus.DONE })
        timers.value = null
        assertTrue(save(v))
        val saved = runBlocking { RoutineLog(File(files, StorageLayout.PROGRAMMES_DIR), root = files).load() }.single()
        assertEquals("visit-1", saved.id)
        assertEquals(RoutineLoader.POST_RUN_ID, saved.programmeId)
        assertEquals("short", saved.sessionId)
        assertTrue(saved.completed)
        assertEquals(v.items.map { it.exercise.key }, saved.exercises.map { it.exerciseId })
        assertTrue(saved.exercises.none { it.skipped })
        assertTrue(saved.activeSeconds in 380..400)
        // Nothing left to run.
        assertNull(v.startAll())
    }

    @Test fun endingEarlySavesWhatWasDoneAndMarksTheRestSkipped() {
        val v = vm("full")
        val walk = v.items.first { it.item.optional }
        v.setSkipped(walk.position, true)
        v.setDone(v.items[1].position, true)
        assertTrue(save(v))
        val saved = runBlocking { log.load() }.single()
        assertEquals("full", saved.sessionId)
        assertFalse(saved.completed)
        assertTrue(saved.exercises[0].skipped)
        assertFalse(saved.exercises[1].skipped)
        assertTrue(saved.exercises.drop(2).all { it.skipped && it.setsCompleted == 0 })
        // Only optional items can be skipped.
        v.setSkipped(v.items[2].position, true)
        assertEquals(ItemStatus.TODO, v.progress.value.statusOf(v.items[2].position))
    }

    @Test fun skippingTheWalkLeavesItOutOfTheWholeRun() {
        val v = vm("full")
        v.setSkipped(v.items.first { it.item.optional }.position, true)
        val r = v.startAll()!!
        assertEquals(PostRunPlan.runSeconds(v.routine, "full", skipOptional = true) * 1000, r.core.snapshot(0).chain!!.leftMs / 1000 * 1000)
        assertTrue(v.progress.value.completed(v.items).not())
    }

    @Test fun nothingDoneSavesNothingAndResetStartsAFreshVisit() {
        val v = vm()
        assertTrue(save(v))
        assertTrue(runBlocking { log.load() }.isEmpty())
        v.setDone(0, true)
        assertTrue(save(v))
        v.reset()
        assertTrue(v.progress.value.status.isEmpty())
        assertFalse(v.progress.value.id == "visit-1")
        v.setDone(0, true)
        assertTrue(save(v))
        assertEquals(2, runBlocking { log.load() }.size)
    }

    @Test fun anOldTimersLastStateBeforeOursIsPublishedIsIgnored() {
        val v = vm()
        val first = v.startItem(0)!!
        timers.value = TimerState("x", first.core.snapshot(0), first.tag)
        // A new card's timer replaces it: the old one's state (and its closing null) can still arrive first.
        val bridge = v.items.first { it.exercise.key == "pr-bridge" }
        val second = v.startItem(bridge.position)!!
        timers.value = TimerState("x", first.core.snapshot(1_000), first.tag)
        timers.value = null
        assertEquals(second.tag, v.activeTag.value)
        runToEnd(second.core, second.tag)
        assertEquals(ItemStatus.DONE, v.progress.value.statusOf(bridge.position))
        assertEquals(10, v.progress.value.runLogs.getValue(bridge.position).repsCompleted)
        // Once ours was seen, a null closes it.
        timers.value = null
        assertNull(v.activeTag.value)
    }

    @Test fun timeRunBeforeARestartStillCounts() {
        val v = vm()
        val r = v.startItem(0)!!
        r.core.start(0)
        timers.value = TimerState("x", r.core.snapshot(10_000).copy(elapsedMs = 10_000), r.tag)
        // Restart: the clock goes back to zero, then runs 5 s.
        timers.value = TimerState("x", r.core.snapshot(0).copy(elapsedMs = 0), r.tag)
        timers.value = TimerState("x", r.core.snapshot(5_000).copy(elapsedMs = 5_000), r.tag)
        timers.value = null
        assertEquals(15_000L, v.progress.value.activeMs)
    }

    @Test fun eachChangeIsSavedAsItHappensUnderOneId() {
        val v = vm("full")
        v.setDone(v.items[1].position, true)
        awaitLog { it.singleOrNull()?.exercises?.get(1)?.skipped == false }
        v.setDone(v.items[2].position, true)
        awaitLog { it.singleOrNull()?.exercises?.get(2)?.skipped == false }
        val saved = runBlocking { log.load() }.single()
        assertEquals("visit-1", saved.id)
        assertFalse(saved.completed)
        // Unticking everything again leaves nothing kept.
        v.setDone(v.items[1].position, false)
        v.setDone(v.items[2].position, false)
        awaitLog { it.isEmpty() }
    }

    @Test fun aRestoredScreenContinuesTheSameRecord() {
        val state = SavedStateHandle()
        val first = vm("full", state)
        first.setDone(first.items[1].position, true)
        first.setSkipped(first.items[0].position, true)
        awaitLog { it.size == 1 }
        // Process death: a new view model from the saved state, with another default id.
        val restored = PostRunViewModel(loaded, "full", log, { now }, timers, state, id = "other").also { made += it }
        assertEquals("visit-1", restored.progress.value.id)
        assertEquals(ItemStatus.DONE, restored.progress.value.statusOf(restored.items[1].position))
        assertEquals(ItemStatus.SKIPPED, restored.progress.value.statusOf(restored.items[0].position))
        restored.setDone(restored.items[2].position, true)
        awaitLog { it.singleOrNull()?.exercises?.get(2)?.skipped == false }
        assertEquals(listOf("visit-1"), runBlocking { log.load() }.map { it.id })
    }

    @Test fun onlyLeavingWithASavedRecordMakesItFinalOnce() {
        val finals = mutableListOf<String>()
        val v = PostRunViewModel(loaded, "short", log, { now }, timers, SavedStateHandle(), id = "visit-1", onFinal = { finals += it })
            .also { made += it }
        val first = v.items.first().position
        v.setDone(first, true) // saved as it goes: not final
        runBlocking { v.awaitSaves() }
        assertTrue(save(v))
        assertEquals(emptyList<String>(), finals)
        v.reset() // left
        assertEquals(listOf("visit-1"), finals)
        v.reset() // a fresh visit with nothing saved: nothing more
        assertEquals(listOf("visit-1"), finals)
        assertFalse(v.progress.value.id == "visit-1")
    }

    @Test fun leavingWithNothingDoneIsNeverFinal() {
        val finals = mutableListOf<String>()
        val v = PostRunViewModel(loaded, "short", log, { now }, timers, SavedStateHandle(), id = "visit-1", onFinal = { finals += it })
            .also { made += it }
        val first = v.items.first().position
        v.setDone(first, true)
        v.setDone(first, false) // unticked again: the record is removed
        runBlocking { v.awaitSaves() }
        assertTrue(save(v))
        v.reset()
        assertEquals(emptyList<String>(), finals)
    }

    @Test fun finishingEveryItemMakesTheRecordFinalWithoutLeavingAndOnlyOnce() {
        val finals = mutableListOf<String>()
        val v = PostRunViewModel(loaded, "short", log, { now }, timers, SavedStateHandle(), id = "visit-1", onFinal = { finals += it })
            .also { made += it }
        val (last, rest) = v.items.last() to v.items.dropLast(1)
        rest.forEach { v.setDone(it.position, true) }
        runBlocking { v.awaitSaves() }
        assertEquals(emptyList<String>(), finals) // partly done: saved as it goes, not final
        v.setDone(last.position, true)
        runBlocking { v.awaitSaves() }
        assertEquals(listOf("visit-1"), finals)
        v.setDone(last.position, false); v.setDone(last.position, true) // edits after finishing
        runBlocking { v.awaitSaves() }
        assertTrue(save(v))
        v.reset() // leaving afterwards adds nothing
        assertEquals(listOf("visit-1"), finals)
    }

    @Test fun theFirstSaveIsReportedOncePerVisit() {
        val firsts = mutableListOf<String>()
        val v = PostRunViewModel(loaded, "short", log, { now }, timers, SavedStateHandle(), id = "visit-1", onFirstSave = { firsts += it })
            .also { made += it }
        v.setDone(v.items[0].position, true)
        v.setDone(v.items[1].position, true)
        runBlocking { v.awaitSaves() }
        assertEquals(listOf("visit-1"), firsts)
        v.reset()
        v.setDone(v.items[0].position, true)
        runBlocking { v.awaitSaves() }
        assertEquals(2, firsts.size)
        assertFalse(firsts[1] == "visit-1")
    }
}
