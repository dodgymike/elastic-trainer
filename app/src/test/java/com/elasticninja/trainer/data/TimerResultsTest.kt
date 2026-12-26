package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.CompletedRun
import com.elasticninja.trainer.timer.OverrideTarget
import com.elasticninja.trainer.timer.RunResult
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Timer runs and rest choices are stored under the selected programme, then acknowledged. */
@OptIn(ExperimentalCoroutinesApi::class)
class TimerResultsTest {
    private val dir: File = createTempDirectory("timer").toFile()
    private val repo = FileTrainerRepository(dir, { TestFixtures.seedText }, { 20000L })
    private val run = CompletedRun(
        "run-1", RunResult("g1", "squat", 95, true, listOf(ExerciseLog("squat", 2, 20, 60, false))), 1000L, 2000L,
    )

    @Test fun runIsSavedOnceUnderTheSelectedProgramme() = runTest {
        val sink = TimerResults(repo) { "d28" }
        assertTrue(sink.persist(run))
        assertTrue(sink.persist(run)) // a retry replaces, never duplicates
        val saved = repo.data.value!!.user.results.single()
        assertEquals("run-1", saved.id)
        assertEquals("d28", saved.programmeId)
        assertEquals("g1", saved.sessionId)
        assertEquals(95, saved.activeSeconds)
    }

    @Test fun aRunIsFiledUnderTheProgrammeItStartedIn() = runTest {
        var selected = "A"
        val sink = TimerResults(repo, knownProgramme = { it in setOf("A", "B") }) { selected }
        val started = run.copy(programmeId = "A")
        selected = "B" // switched between the run finishing and its save
        assertTrue(sink.persist(started))
        assertEquals("A", repo.data.value!!.user.results.single().programmeId)
    }

    @Test fun anUnknownProgrammeFallsBackToTheSelectionAndLogsNoData() = runTest {
        val logs = mutableListOf<String>()
        val sink = TimerResults(repo, { logs += it }, knownProgramme = { false }) { "B" }
        assertTrue(sink.persist(run.copy(programmeId = "gone-programme")))
        assertEquals("B", repo.data.value!!.user.results.single().programmeId)
        assertEquals(1, logs.size)
        assertFalse(logs.single().contains("gone-programme"))
    }

    @Test fun collectorAcknowledgesOnlyAfterASave() = runTest {
        val sink = TimerResults(repo) { "d28" }
        val runs = MutableStateFlow(listOf(run))
        val rests = MutableStateFlow(mapOf(OverrideTarget("", "squat") to 40))
        val acked = mutableListOf<String>()
        val ackedRest = mutableListOf<Pair<OverrideTarget, Int>>()
        val scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        sink.collect(scope, runs, { acked += it; runs.value = emptyList() }, rests, { id, s -> ackedRest += id to s; rests.value = emptyMap() })
        // Real time: the repository writes on Dispatchers.IO.
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeout(10_000) {
                while (acked.isEmpty() || ackedRest.isEmpty()) kotlinx.coroutines.delay(5)
            }
        }
        assertEquals(listOf("run-1"), acked)
        assertEquals(listOf(OverrideTarget("", "squat") to 40), ackedRest)
        assertEquals(TimingOverride(null, 40), repo.data.value!!.user.overrides["d28:squat"])
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test fun paceChoiceIsSavedKeepingTheSavedRestAndAcknowledged() = runTest {
        val sink = TimerResults(repo) { "d28" }
        assertTrue(sink.persistRest("squat", 40))
        val paces = MutableStateFlow(mapOf(OverrideTarget("", "squat") to 2.5))
        val acked = mutableListOf<Pair<OverrideTarget, Double>>()
        val scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        sink.collect(scope, MutableStateFlow(emptyList()), {}, MutableStateFlow(emptyMap()), { _, _ -> },
            paces, { id, s -> acked += id to s; paces.value = emptyMap() })
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            kotlinx.coroutines.withTimeout(10_000) { while (acked.isEmpty()) kotlinx.coroutines.delay(5) }
        }
        assertEquals(listOf(OverrideTarget("", "squat") to 2.5), acked)
        assertEquals(TimingOverride(2.5, 40), repo.data.value!!.user.overrides["d28:squat"])
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test fun choicesAreSavedUnderTheRunsProgrammeElseTheSelection() = runTest {
        val sink = TimerResults(repo, knownProgramme = { it == "A" }) { "B" }
        assertTrue(sink.persistRest("squat", 40, programmeId = "A"))
        assertTrue(sink.persistPace("squat", 2.5, programmeId = "gone"))
        val o = repo.data.value!!.user.overrides
        assertEquals(40, o["A:squat"]?.restSeconds)
        assertEquals(2.5, o["B:squat"]?.repSeconds)
    }

    @Test fun failedSaveIsNotAcknowledged() = runTest {
        repo.load()
        File(dir, "user.json").delete()
        File(dir, "user.json").mkdir()
        File(dir, "user.json/keep").writeText("x")
        val sink = TimerResults(repo) { "d28" }
        assertFalse(sink.persist(run))
        assertFalse(sink.persistRest("squat", 40))
    }

    /** In memory, no IO, so the backoff runs on virtual time. */
    private class FlakyRepo : TrainerRepository {
        var ok = false
        var throwing = false
        val attempts = mutableListOf<String>()
        override val data = MutableStateFlow<com.elasticninja.trainer.model.AppData?>(null)
        override val writeError = MutableStateFlow<WriteError?>(null)
        override suspend fun load() = Unit
        override suspend fun importBundle(json: String) = ImportResult.Ok(0, 0)
        override suspend fun setEventDate(epochDay: Long) = Unit
        override suspend fun saveOverride(programmeId: String, exerciseId: String, override: TimingOverride): Boolean {
            attempts += "rest:$exerciseId"; return ok
        }
        override suspend fun recordResult(result: com.elasticninja.trainer.model.SessionResult): Boolean {
            attempts += "run:${result.id}"
            if (throwing) throw IllegalStateException("private detail ${result.id}")
            return ok
        }
    }

    @Test fun failedSavesRetryWithBackoffAndAcknowledgeOnlyOnceSaved() = runTest {
        val repo = FlakyRepo()
        val runs = MutableStateFlow(listOf(run))
        val rests = MutableStateFlow(mapOf(OverrideTarget("", "squat") to 40))
        val acked = mutableListOf<String>()
        val ackedRest = mutableListOf<String>()
        TimerResults(repo) { "d28" }.collect(
            backgroundScope, runs, { acked += it; runs.value = runs.value.filterNot { r -> r.runId == it } },
            rests, { t, _ -> ackedRest += t.exerciseId; rests.value = rests.value - t },
        )
        testScheduler.runCurrent()
        assertEquals(listOf("run:run-1", "rest:squat"), repo.attempts.sorted().reversed())
        assertTrue(acked.isEmpty() && ackedRest.isEmpty())
        testScheduler.advanceTimeBy(4_999); testScheduler.runCurrent()
        assertEquals(2, repo.attempts.size) // nothing before 5 s
        testScheduler.advanceTimeBy(1); testScheduler.runCurrent()
        assertEquals(4, repo.attempts.size) // retry at 5 s
        testScheduler.advanceTimeBy(9_999); testScheduler.runCurrent()
        assertEquals(4, repo.attempts.size) // next wait is 10 s
        assertTrue(acked.isEmpty())
        repo.ok = true
        testScheduler.advanceTimeBy(1); testScheduler.runCurrent()
        assertEquals(listOf("run-1"), acked)
        assertEquals(listOf("squat"), ackedRest)
        testScheduler.advanceTimeBy(120_000); testScheduler.runCurrent()
        assertEquals(6, repo.attempts.size) // done: no more passes
    }

    @Test fun backoffIsCappedAtSixtySeconds() = runTest {
        val repo = FlakyRepo()
        TimerResults(repo) { "d28" }.collect(backgroundScope, MutableStateFlow(listOf(run)), {}, MutableStateFlow(emptyMap()), { _, _ -> })
        testScheduler.runCurrent()
        // Attempts at 0, 5, 15, 35, 75, 135, 195 s.
        testScheduler.advanceTimeBy(195_000); testScheduler.runCurrent()
        assertEquals(7, repo.attempts.size)
    }

    @Test fun aThrowingPassIsLoggedByTypeOnlyAndRetriedWithBackoff() = runTest {
        val repo = FlakyRepo().apply { throwing = true; ok = true }
        val logs = mutableListOf<String>()
        val runs = MutableStateFlow(listOf(run))
        val acked = mutableListOf<String>()
        TimerResults(repo, { logs += it }) { "d28" }.collect(
            backgroundScope, runs, { acked += it; runs.value = emptyList() }, MutableStateFlow(emptyMap()), { _, _ -> },
        )
        testScheduler.runCurrent()
        assertEquals(listOf("Timer save pass failed: IllegalStateException"), logs)
        assertFalse(logs.single().contains("private"))
        testScheduler.advanceTimeBy(5_000); testScheduler.runCurrent()
        assertEquals("the collector survives and retries at 5 s", 2, repo.attempts.size)
        repo.throwing = false
        testScheduler.advanceTimeBy(9_999); testScheduler.runCurrent()
        assertTrue(acked.isEmpty())
        testScheduler.advanceTimeBy(1); testScheduler.runCurrent()
        assertEquals(listOf("run-1"), acked)
    }

    @Test fun runsFinishedBeforeAClearAreAcknowledgedWithoutSaving() = runTest {
        val repo = FlakyRepo().apply { ok = true }
        val sink = TimerResults(repo) { "d28" }
        val before = run.copy(runId = "before", finishedAtEpochMs = 1_000L)
        val after = run.copy(runId = "after", finishedAtEpochMs = 3_000L)
        var cleared = false
        assertTrue(sink.clearing(2_000L) { cleared = true; true })
        assertTrue(cleared)
        val runs = MutableStateFlow(listOf(before, after))
        val acked = mutableListOf<String>()
        sink.collect(backgroundScope, runs, { id -> acked += id; runs.value = runs.value.filterNot { it.runId == id } }, MutableStateFlow(emptyMap()), { _, _ -> })
        testScheduler.runCurrent()
        assertEquals(listOf("before", "after"), acked)
        assertEquals("only the later run is saved", listOf("run:after"), repo.attempts)
    }

    @Test fun aClearDoesNotWaitForAProgrammeIdThatNeverComes() = runTest {
        val sink = TimerResults(FlakyRepo().apply { ok = true }) { kotlinx.coroutines.awaitCancellation() }
        backgroundScope.launch { sink.persist(run) }
        testScheduler.runCurrent()
        assertTrue(sink.clearing(5_000L) { true })
    }

    @Test fun aClearWaitsForASaveInProgressAndThenClearsIt() = runTest {
        repo.load()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gated = object : TrainerRepository by repo {
            override suspend fun recordResult(result: com.elasticninja.trainer.model.SessionResult): Boolean {
                entered.complete(Unit)
                gate.await()
                return repo.recordResult(result)
            }
        }
        val sink = TimerResults(gated) { "d28" }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val saving = async { sink.persist(run) }
            entered.await()
            val clearing = async { sink.clearing(run.finishedAtEpochMs + 1) { repo.clearProgress(confirm = true) } }
            kotlinx.coroutines.delay(200)
            assertFalse("the clear waits for the save", clearing.isCompleted)
            gate.complete(Unit)
            assertTrue(saving.await())
            assertTrue(clearing.await())
        }
        assertTrue("the save landed before the clear, so it is cleared", repo.data.value!!.user.results.isEmpty())
    }
}
