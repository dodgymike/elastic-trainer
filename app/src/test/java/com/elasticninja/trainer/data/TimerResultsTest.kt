package com.elasticninja.trainer.data

import com.elasticninja.trainer.model.ExerciseLog
import com.elasticninja.trainer.model.TimingOverride
import com.elasticninja.trainer.timer.CompletedRun
import com.elasticninja.trainer.timer.RunResult
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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

    @Test fun collectorAcknowledgesOnlyAfterASave() = runTest {
        val sink = TimerResults(repo) { "d28" }
        val runs = MutableStateFlow(listOf(run))
        val rests = MutableStateFlow(mapOf("squat" to 40))
        val acked = mutableListOf<String>()
        val ackedRest = mutableListOf<Pair<String, Int>>()
        val scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        sink.collect(scope, runs, { acked += it; runs.value = emptyList() }, rests, { id, s -> ackedRest += id to s; rests.value = emptyMap() })
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            while (acked.isEmpty() || ackedRest.isEmpty()) Thread.sleep(5)
        }
        assertEquals(listOf("run-1"), acked)
        assertEquals(listOf("squat" to 40), ackedRest)
        assertEquals(TimingOverride(null, 40), repo.data.value!!.user.overrides["d28:squat"])
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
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
}
